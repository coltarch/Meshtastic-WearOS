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
import kotlinx.coroutines.CompletableDeferred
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
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncCompletion
import org.meshtastic.core.model.WatchSyncConfirmation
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
import org.meshtastic.wear.notifications.WatchMessageDelivery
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

    private val json = Json { ignoreUnknownKeys = true }
    private val privacy by lazy { watchPrivacyState(this) }
    internal var clearSynchronizedCategory: (WatchSyncCategory) -> Unit = ::clearCategory
    internal var readRevocations: suspend () -> List<Pair<String, WatchSyncRevocation>> = ::queryRevocations
    internal var postNotification: suspend (suspend () -> Boolean) -> Boolean = { it() }
    internal var confirmPermissions: suspend (String) -> WatchSyncConfirmation? = { source ->
        WearRecoveryClient.confirm(this, source)
    }
    internal var sendAcknowledgment: suspend (String, ByteArray) -> Unit = { source, bytes ->
        Wearable.getMessageClient(this).sendMessage(source, WatchSyncPaths.VERSIONED_ACK, bytes).await()
    }
    private val applicationScope: ApplicationCoroutineScope by inject()
    private val serviceJob by lazy { SupervisorJob(applicationScope.coroutineContext[Job]) }
    private val scope by lazy { applicationScope + serviceJob + dispatchers.default }
    private val companionUpdates by lazy { companionQueue() }
    private val companionRevocations by lazy { companionQueue() }

    // While one snapshot waits for a phone response, an already delivered clear can persist its watermark.
    private fun companionQueue() = Channel<suspend () -> Unit>(Channel.UNLIMITED).also { updates ->
        scope.launch {
            val status = startupState.status.first { it !is WearStartupStatus.Loading }
            val isCompanion = status is WearStartupStatus.Ready && status.mode == WearOperatingMode.COMPANION
            for (update in updates) {
                if (isCompanion) {
                    try {
                        update()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        Logger.w { "Watch synchronization update failed" }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Logger.d { "DataLayerListenerService created" }
        dispatchWhenCompanion { retryPendingCleanup() }
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val revocationUpdates = mutableListOf<suspend () -> Unit>()
        val snapshotUpdates = mutableListOf<suspend () -> Unit>()
        try {
            for (event in dataEvents) copyDataEvent(event, revocationUpdates, snapshotUpdates)
        } finally {
            dataEvents.release()
        }
        val revocationsApplied = CompletableDeferred<Unit>()
        if (revocationUpdates.isNotEmpty()) {
            dispatchRevocation {
                try {
                    revocationUpdates.forEach { it() }
                } finally {
                    revocationsApplied.complete(Unit)
                }
            }
        } else {
            revocationsApplied.complete(Unit)
        }
        if (snapshotUpdates.isNotEmpty()) {
            companionUpdates.trySend {
                revocationsApplied.await()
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
                val epoch = map.getString(WatchSyncPaths.PHONE_EPOCH_KEY)
                val messageRowNamespace = map.getString(WatchSyncPaths.MESSAGE_ROW_NAMESPACE_KEY)
                val radioVersion =
                    map.getLong(WatchSyncPaths.RADIO_VERSION_KEY).takeIf {
                        map.containsKey(WatchSyncPaths.RADIO_VERSION_KEY)
                    }
                snapshotUpdates.add {
                    acceptConfirmedSnapshot(
                        source,
                        WatchSyncPayload(
                            versioned,
                            version,
                            payload,
                            sequence,
                            epoch,
                            radioVersion,
                            messageRowNamespace,
                        ),
                    )
                }
            } else {
                val epoch = map.getString(WatchSyncPaths.PHONE_EPOCH_KEY)
                revocationUpdates.add {
                    handleDeliveredRevocation(source, WatchSyncRevocation(versioned, version, epoch))
                }
            }
            return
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
                dispatchRevocation { handleDeliveredRevocation(source, command) }
            }

            WatchSyncPaths.VERSIONED_PAYLOAD -> {
                val payload =
                    try {
                        json.decodeFromString<WatchSyncPayload>(String(messageEvent.data))
                    } catch (_: Exception) {
                        return
                    }
                val source = messageEvent.sourceNodeId
                companionUpdates.trySend { acceptConfirmedSnapshot(source, payload) }
            }

            WatchSyncPaths.VERSIONED_COMPLETION -> enqueueCompletion(messageEvent)

            WatchSyncPaths.SYNC_COMPLETED,
            WatchSyncPaths.SYNC_FAILED,
            -> {
                val source = messageEvent.sourceNodeId
                val id = messageEvent.data.decodeToString()
                val failed = messageEvent.path == WatchSyncPaths.SYNC_FAILED
                dispatchWhenCompanion {
                    if (failed) {
                        syncStateHolder.syncFailed(id, source)
                    } else {
                        syncStateHolder.legacyCompleted(source, id)
                    }
                }
            }
        }
    }

    private fun enqueueCompletion(event: MessageEvent) {
        val completion =
            try {
                json.decodeFromString<WatchSyncCompletion>(event.data.decodeToString(throwOnInvalidSequence = true))
            } catch (_: IllegalArgumentException) {
                return
            }
        val source = event.sourceNodeId
        companionUpdates.trySend {
            if (syncStateHolder.recordCompletion(source, completion)) verifyPendingCompletion(source)
        }
    }

    private fun dispatchWhenCompanion(block: () -> Unit) {
        companionUpdates.trySend { processingMutex.withLock { block() } }
    }

    private fun dispatchRevocation(block: suspend () -> Unit) {
        companionRevocations.trySend(block)
    }

    private suspend fun handleDeliveredRevocation(source: String, revocation: WatchSyncRevocation) {
        val unversionedPeer =
            revocation.phoneEpoch == null && processingMutex.withLock { privacy.phoneSource() == source }
        if (unversionedPeer) {
            val confirmation = confirmPermissions(source)
            processingMutex.withLock {
                // A downgraded phone can still hide data. Its counters cannot change our current epoch's watermarks.
                if (privacy.phoneSource() == source && !privacy.matchesPhone(source, confirmation?.phoneEpoch)) {
                    clearSynchronizedCategory(revocation.category)
                    WearRecoveryClient.cleared(revocation.category)
                }
            }
        } else {
            processingMutex.withLock { applyRevocation(source, revocation) }
            if (syncStateHolder.pendingCompletion(source) != null) {
                companionUpdates.trySend { verifyPendingCompletion(source) }
            }
        }
    }

    /** Confirm this delivery with its source. No permission grant is carried over to another delivery. */
    @Suppress("ReturnCount")
    private suspend fun acceptConfirmedSnapshot(source: String, snapshot: WatchSyncPayload) {
        if (snapshot.phoneEpoch == null || snapshot.sequence == null || source.isBlank()) return
        val confirmation = confirmPermissions(source) ?: return
        if (confirmation.phoneEpoch != snapshot.phoneEpoch) return
        val retained = readRetainedRevocations() ?: return
        val completed = processingMutex.withLock {
            if (!reconcilePrivacy(source, confirmation, retained)) return
            if (
                confirmation.enabledVersions[snapshot.category] == snapshot.version &&
                privacy.allows(snapshot.category, snapshot.version) &&
                validPayload(snapshot.category, snapshot.payload)
            ) {
                val radioVersion = snapshot.radioVersion
                val includeRadioStatus =
                    radioVersion != null &&
                        confirmation.enabledVersions[WatchSyncCategory.RadioStatus] == radioVersion &&
                        privacy.allows(WatchSyncCategory.RadioStatus, radioVersion)
                applyVersioned(snapshot, includeRadioStatus)
            }
            finishVerifiedSync(source, confirmation)
        }
        if (completed) watchPrefs.setLastSuccessfulSyncMillis(nowMillis)
    }

    @Suppress("ReturnCount") // Both an attempt and a fresh grant must still match after Data Layer I/O.
    private suspend fun verifyPendingCompletion(source: String) {
        val expected = syncStateHolder.pendingCompletion(source) ?: return
        val confirmation = confirmPermissions(source) ?: return
        if (confirmation.phoneEpoch != expected.phoneEpoch || confirmation.connectivityEnabled != true) return
        val retained = readRetainedRevocations() ?: return
        val completed = processingMutex.withLock {
            if (syncStateHolder.pendingCompletion(source) != expected) return
            if (!reconcilePrivacy(source, confirmation, retained)) return
            finishVerifiedSync(source, confirmation)
        }
        if (completed) watchPrefs.setLastSuccessfulSyncMillis(nowMillis)
    }

    @Suppress("ReturnCount") // Each failed reconciliation step fails closed.
    private fun reconcilePrivacy(
        source: String,
        confirmation: WatchSyncConfirmation,
        retained: List<Pair<String, WatchSyncRevocation>>,
    ): Boolean {
        if (!privacy.bindsPhone(source, confirmation.phoneEpoch)) return false
        for ((category, version) in confirmation.pendingRevocations) {
            if (!applyRevocation(source, WatchSyncRevocation(category, version, confirmation.phoneEpoch))) return false
        }
        return reconcileRevocations(retained)
    }

    /** Called with the receive lock held, after applying the current grant and its revocations. */
    private fun finishVerifiedSync(source: String, grant: WatchSyncConfirmation): Boolean {
        val completion = syncStateHolder.pendingCompletion(source) ?: return false
        val expectedVersions = completion.publications.mapValues { it.value.version }
        return grant.connectivityEnabled == true &&
            grant.phoneEpoch == completion.phoneEpoch &&
            grant.enabledVersions == expectedVersions &&
            WatchSyncCategory.entries.all { it in expectedVersions || it in completion.revocations } &&
            completion.revocations.all { (category, version) ->
                version >= 0 && privacy.watermark(category) >= version
            } &&
            completion.publications.all { (category, publication) ->
                publication.sequence >= 0 && privacy.allows(category, publication.version)
            } &&
            WearRecoveryClient.covers(completion.phoneEpoch, completion.publications) &&
            syncStateHolder.verifiedCompletion(source, completion)
    }

    private suspend fun readRetainedRevocations(): List<Pair<String, WatchSyncRevocation>>? = try {
        withTimeoutOrNull(5.seconds) { readRevocations() }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    @Suppress("ReturnCount") // Each failed reconciliation step fails closed.
    private fun reconcileRevocations(found: List<Pair<String, WatchSyncRevocation>>): Boolean {
        if (!retryPendingCleanup()) return false
        for ((source, revocation) in found.sortedBy { it.second.version }) {
            if (privacy.matchesPhone(source, revocation.phoneEpoch) && !applyRevocation(source, revocation)) {
                return false
            }
        }
        return WatchSyncCategory.entries.none(privacy::cleanupPending)
    }

    @Suppress("LoopWithTooManyJumpStatements") // Skip malformed DataItems independently.
    private suspend fun queryRevocations(): List<Pair<String, WatchSyncRevocation>> {
        val uri = Uri.Builder().scheme("wear").authority("*").path(WatchSyncPaths.VERSIONED_REVOCATION_PREFIX).build()
        val items = Wearable.getDataClient(this).getDataItems(uri, DataClient.FILTER_PREFIX).await()
        val found = mutableListOf<Pair<String, WatchSyncRevocation>>()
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
                    found.add(
                        source to WatchSyncRevocation(category, version, map.getString(WatchSyncPaths.PHONE_EPOCH_KEY)),
                    )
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
    private fun applyRevocation(source: String, revocation: WatchSyncRevocation): Boolean {
        val (category, version, epoch) = revocation
        if (!privacy.matchesPhone(source, epoch)) {
            return epoch == null || privacy.rememberRevocation(source, epoch, category, version)
        }
        if (!privacy.beginRevocation(category, version)) return false
        if (privacy.cleanupPending(category)) {
            try {
                cleanupRevokedCategory(category)
            } catch (_: Exception) {
                return false
            }
            if (!privacy.finishCleanup(category)) return false
        }
        if (privacy.watermark(category) >= privacy.accepted(category)) WearRecoveryClient.cleared(category)
        val ack = json.encodeToString(revocation).encodeToByteArray()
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

    private suspend fun applyVersioned(snapshot: WatchSyncPayload, includeRadioStatus: Boolean) {
        val (category, version, payload) = snapshot
        val namespace = snapshot.messageRowNamespace
        val digest = MessageDigest.getInstance("SHA-256")
        namespace?.let { digest.update("$it\u0000".encodeToByteArray()) }
        val fingerprint = Base64.encodeToString(digest.digest(payload.encodeToByteArray()), Base64.NO_WRAP)
        val messages =
            if (category == WatchSyncCategory.RecentMessages) {
                json.decodeFromString<List<WearableMessage>>(payload)
            } else {
                null
            }
        val previous = messages?.let {
            privacy
                .messageNotificationState()
                ?.takeIf { version == privacy.accepted(category) }
                ?.let { state ->
                    when {
                        state.namespace == namespace -> state

                        else ->
                            mergeFence(state.namespace, namespace)?.let { fence ->
                                state.copy(cursor = maxOf(state.cursor, MessageNotificationCursor(0, fence)))
                            }
                    }
                }
        }
        val messageState = messages?.let { planMessageNotifications(it, namespace, previous) }
        if (!privacy.acceptSnapshot(category, version, snapshot.sequence, fingerprint, messageState)) return
        val applied =
            when (category) {
                WatchSyncCategory.Nodes -> handleNodesJson(payload, includeRadioStatus)

                WatchSyncCategory.Channels -> handleChannelsJson(payload)

                WatchSyncCategory.RecentMessages ->
                    handleMessages(requireNotNull(messages), requireNotNull(messageState))

                WatchSyncCategory.QuickReplies -> handleQuickRepliesJson(payload)

                WatchSyncCategory.RadioStatus -> handleRadioStatusJson(payload)
            }
        if (applied) WearRecoveryClient.applied(snapshot)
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
            Logger.w { "Unable to decode synchronized nodes" }
            return false
        }
    }

    private fun planMessageNotifications(
        messages: List<WearableMessage>,
        namespace: String?,
        previous: MessageNotificationState?,
    ): MessageNotificationState {
        val cursor =
            maxOf(
                previous?.cursor ?: MessageNotificationCursor.Empty,
                messages.maxOfOrNull { notificationCursor(it, namespace) } ?: MessageNotificationCursor.Empty,
            )
        // A new generation or database establishes a silent baseline. Pending rows require a fresh copy.
        val pending =
            if (previous == null) {
                emptySet()
            } else {
                messages
                    .asSequence()
                    .filter { !it.isMe && it.address != null }
                    .filter { it.uuid in previous.pendingIds || notificationCursor(it, namespace) > previous.cursor }
                    .map { it.uuid }
                    .toSet()
            }
        // A merge keeps pending rows from the same database, but their active receipts still use
        // the previous namespace. Reconcile before persisting the new scope so a restart after
        // that commit cannot lose the match.
        val posted =
            previous
                ?.takeIf { pending.any(it.pendingIds::contains) }
                ?.let {
                    val scope = privacy.messageNotificationScope(it.namespace)
                    WatchNotificationManager(this).activeMessageRows(scope).intersect(it.pendingIds)
                }
        return MessageNotificationState(namespace, cursor, pending - posted.orEmpty())
    }

    @Suppress("ReturnCount") // A skipped or failed post must leave its rows pending.
    private suspend fun handleMessages(messages: List<WearableMessage>, state: MessageNotificationState): Boolean {
        try {
            messageRepository.updateMessages(messages)
            if (state.pendingIds.isNotEmpty()) {
                val notifications = WatchNotificationManager(this)
                val deliveryScope = privacy.messageNotificationScope(state.namespace)
                messages
                    .filter { it.uuid in state.pendingIds && !it.isMe && it.address != null }
                    .distinctBy { it.uuid }
                    .groupBy { it.contactKey }
                    .forEach { (contactKey, group) ->
                        val last = group.last()
                        val rows = group.map { it.uuid }.toSet()
                        val posted = postNotification {
                            notifications.post(
                                contactKey = contactKey,
                                senderName = last.senderName,
                                text = group.joinToString("\n") { message -> message.text },
                                timestamp = last.timestamp,
                                quickReplies = quickReplyRepository.replies.value.orEmpty(),
                                delivery = WatchMessageDelivery(deliveryScope, rows),
                            )
                        }
                        if (!posted) return false
                        privacy.completeMessageNotifications(rows)
                    }
            }
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            Logger.w { "Unable to apply synchronized messages" }
            return false
        }
    }

    private fun handleChannelsJson(jsonStr: String): Boolean {
        try {
            val channels = json.decodeFromString<List<WearableChannel>>(jsonStr)
            channelRepository.updateChannels(channels)
            return true
        } catch (_: Exception) {
            Logger.w { "Unable to decode synchronized channels" }
            return false
        }
    }

    private fun handleQuickRepliesJson(jsonStr: String): Boolean {
        try {
            quickReplyRepository.updateReplies(json.decodeFromString<List<String>>(jsonStr))
            return true
        } catch (_: Exception) {
            Logger.w { "Unable to decode synchronized quick replies" }
            return false
        }
    }

    private fun handleRadioStatusJson(jsonStr: String): Boolean {
        try {
            radioStatusRepository.updateStatus(json.decodeFromString<WearableRadioStatus>(jsonStr))
            return true
        } catch (_: Exception) {
            Logger.w { "Unable to decode synchronized radio status" }
            return false
        }
    }

    private fun clearCategory(category: WatchSyncCategory) {
        when (category) {
            WatchSyncCategory.Nodes -> nodeRepository.updateNodes(emptyList())

            WatchSyncCategory.Channels -> channelRepository.updateChannels(emptyList())

            WatchSyncCategory.RecentMessages -> {
                messageRepository.updateMessages(emptyList())
                privacy.resetMessageNotificationCursor()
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
}

// A replacement listener and the explicit re-pair action share the same serialization.
internal val processingMutex = Mutex()

internal fun watchPrivacyState(context: Context): WatchPrivacyState =
    WatchPrivacyState(context.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)) {
        context.getSharedPreferences("watch_sync_revocations", Context.MODE_PRIVATE).all.isNotEmpty()
    }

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
