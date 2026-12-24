/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
@file:Suppress("TooGenericExceptionCaught")

package org.meshtastic.wear

import android.content.Context
import android.net.Uri
import android.util.Base64
import co.touchlab.kermit.Logger
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.koin.android.ext.android.inject
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.common.util.nowMillis
import org.meshtastic.core.common.wear.NewMessageDetector
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.model.WatchSyncRevocation
import org.meshtastic.core.model.WearableChannel
import org.meshtastic.core.model.WearableMessage
import org.meshtastic.core.model.WearableNode
import org.meshtastic.core.model.WearableRadioStatus
import org.meshtastic.core.repository.WatchPrefs
import org.meshtastic.core.repository.WearOperatingMode
import org.meshtastic.wear.data.WearCompanionSyncStateHolder
import org.meshtastic.wear.di.WearStartupState
import org.meshtastic.wear.di.WearStartupStatus
import org.meshtastic.wear.notifications.WatchNotificationManager
import org.meshtastic.wear.presentation.model.WearableChannelRepository
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
import org.meshtastic.wear.presentation.model.WearableRadioStatusRepository
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

/** Listener that receives data updates from the phone via the Wearable Data Layer and Message API. */
@Suppress("TooManyFunctions") // Each synchronized category has its own decoder and clear handler.
class DataLayerListenerService : WearableListenerService() {

    private val nodeRepository: WearableNodeRepository by inject()
    private val messageRepository: WearableMessageRepository by inject()
    private val channelRepository: WearableChannelRepository by inject()
    private val quickReplyRepository: WearableQuickReplyRepository by inject()
    private val radioStatusRepository: WearableRadioStatusRepository by inject()
    private val syncStateHolder: WearCompanionSyncStateHolder by inject()
    private val watchPrefs: WatchPrefs by inject()
    private val startupState: WearStartupState by inject()
    private val dispatchers: CoroutineDispatchers by inject()

    /** Ids already offered to the notification, so a snapshot only announces what is genuinely new. */
    private val seenMessageIds = mutableSetOf<Long>()

    /** The first snapshot of a run is history, not news: it fills [seenMessageIds] without announcing anything. */
    private var messagesPrimed = false
    private val json = Json { ignoreUnknownKeys = true }
    private val revocations by lazy { getSharedPreferences("watch_sync_revocations", Context.MODE_PRIVATE) }
    private val privacy by lazy { WatchPrivacyState(getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)) }
    internal var clearSynchronizedCategory: (WatchSyncCategory) -> Unit = ::clearCategory
    internal var readRevocations: suspend () -> List<Triple<WatchSyncCategory, Long, String>> = ::queryRevocations
    internal var readSnapshots: suspend () -> List<RetainedSnapshot> = ::querySnapshots
    internal var sendAcknowledgment: suspend (String, ByteArray) -> Unit = { source, bytes ->
        Wearable.getMessageClient(this).sendMessage(source, WatchSyncPaths.VERSIONED_ACK, bytes).await()
    }
    private val appliedSnapshots = mutableMapOf<WatchSyncCategory, Long>()
    private val applicationScope: ApplicationCoroutineScope by inject()
    private val serviceJob by lazy { SupervisorJob(applicationScope.coroutineContext[Job]) }
    private val scope by lazy { applicationScope + serviceJob + dispatchers.default }
    private val companionUpdates by lazy {
        // Apply snapshots and their deletions in callback order, including while startup is pending.
        Channel<suspend () -> Unit>(Channel.UNLIMITED).also { updates ->
            scope.launch {
                val status = startupState.status.first { it !is WearStartupStatus.Loading }
                val isCompanion = status is WearStartupStatus.Ready && status.mode == WearOperatingMode.COMPANION
                for (update in updates) {
                    if (isCompanion) {
                        try {
                            processingMutex.withLock { update() }
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            Logger.w { "Watch synchronization update failed" }
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Logger.d { "DataLayerListenerService created" }
        dispatchWhenCompanion { retryPendingCleanup() }
        scope.launch {
            val snapshots =
                withTimeoutOrNull(5.seconds) {
                    try {
                        readSnapshots()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                } ?: return@launch
            if (snapshots.isNotEmpty()) dispatchWhenCompanion { recoverRetainedSnapshots(snapshots) }
        }
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val revocationUpdates = mutableListOf<suspend () -> Unit>()
        val snapshotUpdates = mutableListOf<suspend () -> Unit>()
        try {
            for (event in dataEvents) copyDataEvent(event, revocationUpdates, snapshotUpdates)
        } finally {
            dataEvents.release()
        }
        if (revocationUpdates.isNotEmpty() || snapshotUpdates.isNotEmpty()) {
            dispatchWhenCompanion {
                revocationUpdates.forEach { it() }
                snapshotUpdates.forEach { it() }
            }
        }
    }

    @Suppress("ReturnCount") // Invalid or mismatched paths must be rejected before dispatch.
    private fun copyDataEvent(
        event: DataEvent,
        revocationUpdates: MutableList<suspend () -> Unit>,
        snapshotUpdates: MutableList<suspend () -> Unit>,
    ) {
        val type = event.type
        val path = event.dataItem.uri.path ?: return
        val source = event.dataItem.uri.host
        val versioned =
            WatchSyncCategory.entries.firstOrNull {
                path.startsWith(it.snapshotPrefix) || path.startsWith(it.versionedRevocationPath(0).dropLast(1))
            }
        if (versioned != null) {
            if (type != DataEvent.TYPE_CHANGED || source == null) return
            val isSnapshot = path.startsWith(versioned.snapshotPrefix)
            val prefix = if (isSnapshot) versioned.snapshotPrefix else versioned.versionedRevocationPath(0).dropLast(1)
            val version = path.removePrefix(prefix).toLongOrNull() ?: return
            if (version < 0 || path != prefix + version) return
            val map = DataMapItem.fromDataItem(event.dataItem).dataMap
            if (
                !map.containsKey(WatchSyncPaths.PRIVACY_VERSION_KEY) ||
                map.getLong(WatchSyncPaths.PRIVACY_VERSION_KEY) != version
            ) {
                return
            }
            if (isSnapshot) {
                val payload = map.getString(versioned.payloadKey) ?: return
                val sequence =
                    map.getLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY).takeIf {
                        map.containsKey(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY)
                    }
                snapshotUpdates.add {
                    if (reconcileRevocations()) applyVersioned(versioned, version, payload, sequence)
                }
            } else {
                revocationUpdates.add { applyRevocation(versioned, version, source) }
            }
            return
        }
        val category =
            WatchSyncCategory.entries.firstOrNull { path == it.dataPath || path == it.revocationPath } ?: return
        val isSnapshot = path == category.dataPath
        when {
            type == DataEvent.TYPE_DELETED && isSnapshot ->
                snapshotUpdates.add { revokeCategory(category, appliedSnapshots[category] ?: 0L) }

            type == DataEvent.TYPE_CHANGED -> {
                val dataMap = DataMapItem.fromDataItem(event.dataItem).dataMap
                val timestamp = dataMap.getLong(WatchSyncPaths.TIMESTAMP_KEY)
                if (isSnapshot) {
                    val payload = dataMap.getString(category.payloadKey) ?: return
                    snapshotUpdates.add { applySnapshot(category, timestamp, payload) }
                } else {
                    revocationUpdates.add { revokeCategory(category, timestamp) }
                }
            }
        }
    }

    private fun applySnapshot(category: WatchSyncCategory, timestamp: Long, payload: String) {
        if (privacy.watermark(category) >= 0 || privacy.accepted(category) >= 0) return
        val revokedAt = revocations.getLong(category.dataPath, Long.MIN_VALUE)
        if (timestamp <= revokedAt || timestamp < (appliedSnapshots[category] ?: Long.MIN_VALUE)) return
        appliedSnapshots[category] = timestamp
        when (category) {
            WatchSyncCategory.Nodes ->
                handleNodesJson(
                    payload,
                    includeRadioStatus =
                    timestamp > revocations.getLong(WatchSyncCategory.RadioStatus.dataPath, Long.MIN_VALUE),
                )

            WatchSyncCategory.Channels -> handleChannelsJson(payload)

            WatchSyncCategory.RecentMessages -> handleMessagesJson(payload)

            WatchSyncCategory.QuickReplies -> handleQuickRepliesJson(payload)

            WatchSyncCategory.RadioStatus -> handleRadioStatusJson(payload)
        }
    }

    private fun revokeCategory(category: WatchSyncCategory, timestamp: Long) {
        if (privacy.watermark(category) >= 0 || privacy.accepted(category) >= 0) return
        if (timestamp > revocations.getLong(category.dataPath, Long.MIN_VALUE)) {
            revocations.edit().putLong(category.dataPath, timestamp).apply()
        }
        if (timestamp >= (appliedSnapshots[category] ?: Long.MIN_VALUE)) {
            appliedSnapshots.remove(category)
            clearCategory(category)
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        // Raw payload messages carry no timestamp and may arrive after a Data Layer revocation.
        when (messageEvent.path) {
            WatchSyncPaths.VERSIONED_CLEAR -> {
                val command =
                    try {
                        json.decodeFromString<WatchSyncRevocation>(String(messageEvent.data))
                    } catch (_: Exception) {
                        return
                    }
                val source = messageEvent.sourceNodeId
                dispatchWhenCompanion { applyRevocation(command.category, command.version, source) }
            }

            WatchSyncPaths.VERSIONED_PAYLOAD -> {
                val payload =
                    try {
                        json.decodeFromString<WatchSyncPayload>(String(messageEvent.data))
                    } catch (_: Exception) {
                        return
                    }
                dispatchWhenCompanion {
                    if (reconcileRevocations()) {
                        applyVersioned(payload.category, payload.version, payload.payload, payload.sequence)
                    }
                }
            }

            WatchSyncPaths.CLEAR_CATEGORY -> {
                val categoryJson = String(messageEvent.data)
                dispatchWhenCompanion { handleClearCategoryJson(categoryJson) }
            }

            WatchSyncPaths.SYNC_STARTED ->
                dispatchWhenCompanion {
                    syncStateHolder.statusStarted(messageEvent.data.decodeToString().ifEmpty { null })
                }

            WatchSyncPaths.SYNC_COMPLETED ->
                dispatchWhenCompanion {
                    if (syncStateHolder.statusCompleted(messageEvent.data.decodeToString().ifEmpty { null })) {
                        scope.launch { watchPrefs.setLastSuccessfulSyncMillis(nowMillis) }
                    }
                }

            WatchSyncPaths.SYNC_FAILED ->
                dispatchWhenCompanion {
                    syncStateHolder.statusFailed(messageEvent.data.decodeToString().ifEmpty { null })
                }
        }
    }

    private fun dispatchWhenCompanion(block: suspend () -> Unit) {
        companionUpdates.trySend(block)
    }

    private suspend fun recoverRetainedSnapshots(snapshots: List<RetainedSnapshot>) {
        if (!reconcileRevocations()) return
        for (snapshot in snapshots) {
            if (!reconcileRevocations()) return
            applyVersioned(snapshot.category, snapshot.version, snapshot.payload, snapshot.sequence)
        }
    }

    @Suppress("LoopWithTooManyJumpStatements") // Ignore malformed retained items independently.
    private suspend fun querySnapshots(): List<RetainedSnapshot> {
        val uri = Uri.Builder().scheme("wear").authority("*").path(WatchSyncPaths.SNAPSHOT_PREFIX).build()
        val items = Wearable.getDataClient(this).getDataItems(uri, DataClient.FILTER_PREFIX).await()
        val snapshots = mutableListOf<RetainedSnapshot>()
        try {
            for (item in items) {
                val path = item.uri.path ?: continue
                if (item.uri.host == null) continue
                val category = WatchSyncCategory.entries.firstOrNull { path.startsWith(it.snapshotPrefix) } ?: continue
                val version = path.removePrefix(category.snapshotPrefix).toLongOrNull() ?: continue
                val map = DataMapItem.fromDataItem(item).dataMap
                if (version < 0 || path != category.snapshotPath(version)) continue
                if (!map.containsKey(WatchSyncPaths.PRIVACY_VERSION_KEY)) continue
                if (map.getLong(WatchSyncPaths.PRIVACY_VERSION_KEY) != version) continue
                val payload = map.getString(category.payloadKey) ?: continue
                val sequence =
                    map.getLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY).takeIf {
                        map.containsKey(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY)
                    }
                snapshots.add(RetainedSnapshot(category, version, payload, sequence))
            }
        } finally {
            items.release()
        }
        return snapshots
    }

    /** Query on each private update, including after reconnect; a failed query rejects that update. */
    @Suppress("ReturnCount") // Each failed reconciliation step fails closed.
    private suspend fun reconcileRevocations(): Boolean {
        if (!retryPendingCleanup()) return false
        val found =
            try {
                readRevocations()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                return false
            }
        for ((category, version, source) in found.sortedBy { it.second }) {
            if (!applyRevocation(category, version, source)) return false
        }
        return WatchSyncCategory.entries.none(privacy::cleanupPending)
    }

    @Suppress("LoopWithTooManyJumpStatements") // Skip malformed DataItems independently.
    private suspend fun queryRevocations(): List<Triple<WatchSyncCategory, Long, String>> {
        val uri = Uri.Builder().scheme("wear").authority("*").path(WatchSyncPaths.VERSIONED_REVOCATION_PREFIX).build()
        val items = Wearable.getDataClient(this).getDataItems(uri, DataClient.FILTER_PREFIX).await()
        val found = mutableListOf<Triple<WatchSyncCategory, Long, String>>()
        try {
            for (item in items) {
                val path = item.uri.path ?: continue
                val source = item.uri.host ?: continue
                val category =
                    WatchSyncCategory.entries.firstOrNull {
                        path.startsWith(it.versionedRevocationPath(0).dropLast(1))
                    } ?: continue
                val prefix = category.versionedRevocationPath(0).dropLast(1)
                val version = path.removePrefix(prefix).toLongOrNull() ?: continue
                val map = DataMapItem.fromDataItem(item).dataMap
                if (
                    version >= 0 &&
                    path == prefix + version &&
                    map.containsKey(WatchSyncPaths.PRIVACY_VERSION_KEY) &&
                    map.getLong(WatchSyncPaths.PRIVACY_VERSION_KEY) == version
                ) {
                    found.add(Triple(category, version, source))
                }
            }
        } finally {
            items.release()
        }
        return found
    }

    @Suppress("ReturnCount") // Any failed cleanup blocks private updates.
    private fun retryPendingCleanup(): Boolean {
        for (category in WatchSyncCategory.entries) {
            if (privacy.cleanupPending(category)) {
                try {
                    cleanupRevokedCategory(category)
                } catch (_: Exception) {
                    return false
                }
                if (!privacy.finishCleanup(category)) return false
            }
        }
        return true
    }

    @Suppress("ReturnCount") // Do not acknowledge any incomplete step.
    private suspend fun applyRevocation(category: WatchSyncCategory, version: Long, source: String): Boolean {
        if (!privacy.beginRevocation(category, version)) return false
        if (privacy.cleanupPending(category)) {
            try {
                cleanupRevokedCategory(category)
            } catch (_: Exception) {
                return false
            }
            if (!privacy.finishCleanup(category)) return false
        }
        val ack = json.encodeToString(WatchSyncRevocation(category, version)).encodeToByteArray()
        scope.launch {
            try {
                sendAcknowledgment(source, ack)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Retained tombstones cause another acknowledgment attempt on the next reconciliation.
            }
        }
        return true
    }

    private fun applyVersioned(category: WatchSyncCategory, version: Long, payload: String, sequence: Long?) {
        if (!privacy.allows(category, version) || !validPayload(category, payload)) return
        val fingerprint = sequence?.let {
            val digest = MessageDigest.getInstance("SHA-256").digest(payload.encodeToByteArray())
            Base64.encodeToString(digest, Base64.NO_WRAP)
        }
        if (!privacy.acceptSnapshot(category, version, sequence, fingerprint)) return
        val applied =
            when (category) {
                WatchSyncCategory.Nodes ->
                    handleNodesJson(
                        payload,
                        // Node and radio generations are independent. A radio revocation cannot be compared to a node
                        // version.
                        includeRadioStatus = privacy.watermark(WatchSyncCategory.RadioStatus) < 0,
                    )

                WatchSyncCategory.Channels -> handleChannelsJson(payload)

                WatchSyncCategory.RecentMessages -> handleMessagesJson(payload)

                WatchSyncCategory.QuickReplies -> handleQuickRepliesJson(payload)

                WatchSyncCategory.RadioStatus -> handleRadioStatusJson(payload)
            }
        if (!applied) syncStateHolder.syncFailed()
    }

    private fun validPayload(category: WatchSyncCategory, payload: String): Boolean = try {
        when (category) {
            WatchSyncCategory.Nodes -> json.decodeFromString<List<WearableNode>>(payload)
            WatchSyncCategory.Channels -> json.decodeFromString<List<WearableChannel>>(payload)
            WatchSyncCategory.RecentMessages -> json.decodeFromString<List<WearableMessage>>(payload)
            WatchSyncCategory.QuickReplies -> json.decodeFromString<List<String>>(payload)
            WatchSyncCategory.RadioStatus -> json.decodeFromString<WearableRadioStatus>(payload)
        }.let { true }
    } catch (_: Exception) {
        syncStateHolder.syncFailed()
        false
    }

    private fun cleanupRevokedCategory(category: WatchSyncCategory) {
        if (privacy.watermark(category) >= privacy.accepted(category)) {
            clearSynchronizedCategory(category)
        } else {
            // Newer repository data survives, but older notification previews can outlive that update.
            when (category) {
                WatchSyncCategory.RecentMessages -> WatchNotificationManager(this).cancelSyncedMessages()

                WatchSyncCategory.QuickReplies ->
                    WatchNotificationManager(this).cancelSyncedMessages(withQuickRepliesOnly = true)

                WatchSyncCategory.RadioStatus ->
                    nodeRepository.updateNodes(nodeRepository.syncedNodes.value.map(WearableNode::withoutRadioStatus))

                else -> Unit
            }
        }
    }

    private fun handleNodesJson(jsonStr: String, includeRadioStatus: Boolean): Boolean {
        try {
            val nodes = json.decodeFromString<List<WearableNode>>(jsonStr)
            nodeRepository.updateNodes(if (includeRadioStatus) nodes else nodes.map(WearableNode::withoutRadioStatus))
            return true
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized nodes" }
            return false
        }
    }

    private fun handleMessagesJson(jsonStr: String): Boolean {
        try {
            val messages = json.decodeFromString<List<WearableMessage>>(jsonStr)
            messageRepository.updateMessages(messages)

            // Direct messages only — `address != null`, the rule the message list already uses — one notification per
            // chat. The first snapshot after a start primes the seen set instead of announcing the whole history.
            val refs = messages.map { NewMessageDetector.MessageRef(it.uuid, it.contactKey, it.isMe) }
            val fresh = NewMessageDetector.newIncoming(seenMessageIds, refs).map { it.uuid }.toSet()
            seenMessageIds.addAll(refs.map { it.uuid })
            if (!messagesPrimed) {
                messagesPrimed = true
            } else {
                val notifications = WatchNotificationManager(this)
                messages
                    .filter { it.uuid in fresh && it.address != null }
                    .groupBy { it.contactKey }
                    .forEach { (contactKey, group) ->
                        val last = group.last()
                        notifications.post(
                            contactKey = contactKey,
                            senderName = last.senderName,
                            text = group.joinToString("\n") { message -> message.text },
                            timestamp = last.timestamp,
                            quickReplies = quickReplyRepository.replies.value.orEmpty(),
                        )
                    }
            }
            return true
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized messages" }
            return false
        }
    }

    private fun handleChannelsJson(jsonStr: String): Boolean {
        try {
            val channels = json.decodeFromString<List<WearableChannel>>(jsonStr)
            channelRepository.updateChannels(channels)
            return true
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized channels" }
            return false
        }
    }

    private fun handleQuickRepliesJson(jsonStr: String): Boolean {
        try {
            quickReplyRepository.updateReplies(json.decodeFromString<List<String>>(jsonStr))
            return true
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized quick replies" }
            return false
        }
    }

    private fun handleRadioStatusJson(jsonStr: String): Boolean {
        try {
            radioStatusRepository.updateStatus(json.decodeFromString<WearableRadioStatus>(jsonStr))
            return true
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized radio status" }
            return false
        }
    }

    private fun handleClearCategoryJson(jsonStr: String) {
        try {
            val category = json.decodeFromString<WatchSyncCategory>(jsonStr)
            revokeCategory(category, appliedSnapshots[category] ?: 0L)
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized category clear command" }
        }
    }

    private fun clearCategory(category: WatchSyncCategory) {
        when (category) {
            WatchSyncCategory.Nodes -> nodeRepository.updateNodes(emptyList())

            WatchSyncCategory.Channels -> channelRepository.updateChannels(emptyList())

            WatchSyncCategory.RecentMessages -> {
                messageRepository.updateMessages(emptyList())
                seenMessageIds.clear()
                messagesPrimed = false
                WatchNotificationManager(this).cancelSyncedMessages()
            }

            WatchSyncCategory.QuickReplies -> {
                quickReplyRepository.clear()
                WatchNotificationManager(this).cancelSyncedMessages(withQuickRepliesOnly = true)
            }

            WatchSyncCategory.RadioStatus -> {
                radioStatusRepository.updateStatus(null)
                nodeRepository.updateNodes(nodeRepository.syncedNodes.value.map(WearableNode::withoutRadioStatus))
            }
        }
    }

    override fun onDestroy() {
        serviceJob.cancel()
        super.onDestroy()
    }

    private companion object {
        // A replacement service can start while the previous instance is still finishing synchronous work.
        val processingMutex = Mutex()
    }
}

internal data class RetainedSnapshot(
    val category: WatchSyncCategory,
    val version: Long,
    val payload: String,
    val sequence: Long?,
)

private val WatchSyncCategory.payloadKey: String
    get() =
        when (this) {
            WatchSyncCategory.Nodes -> "nodes_json"
            WatchSyncCategory.Channels -> "channels_json"
            WatchSyncCategory.RecentMessages -> "messages_json"
            WatchSyncCategory.QuickReplies -> "quick_replies_json"
            WatchSyncCategory.RadioStatus -> "radio_status_json"
        }

private fun WearableNode.withoutRadioStatus() = copy(online = false, battery = null, snr = null, lastSeen = 0L)
