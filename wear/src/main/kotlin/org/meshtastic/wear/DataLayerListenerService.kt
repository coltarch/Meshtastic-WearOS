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
import co.touchlab.kermit.Logger
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.serialization.json.Json
import org.koin.android.ext.android.inject
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.common.util.nowMillis
import org.meshtastic.core.common.wear.NewMessageDetector
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncPaths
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
    private val appliedSnapshots = mutableMapOf<WatchSyncCategory, Long>()
    private val applicationScope: ApplicationCoroutineScope by inject()
    private val serviceJob by lazy { SupervisorJob(applicationScope.coroutineContext[Job]) }
    private val scope by lazy { applicationScope + serviceJob + dispatchers.default }
    private val companionUpdates by lazy {
        // Apply snapshots and their deletions in callback order, including while startup is pending.
        Channel<() -> Unit>(Channel.UNLIMITED).also { updates ->
            scope.launch {
                val status = startupState.status.first { it !is WearStartupStatus.Loading }
                val isCompanion = status is WearStartupStatus.Ready && status.mode == WearOperatingMode.COMPANION
                for (update in updates) {
                    if (isCompanion) update()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        Logger.d { "DataLayerListenerService created" }
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        val revocationUpdates = mutableListOf<() -> Unit>()
        val snapshotUpdates = mutableListOf<() -> Unit>()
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

    private fun copyDataEvent(
        event: DataEvent,
        revocationUpdates: MutableList<() -> Unit>,
        snapshotUpdates: MutableList<() -> Unit>,
    ) {
        val type = event.type
        val path = event.dataItem.uri.path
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
            WatchSyncPaths.CLEAR_CATEGORY -> {
                val categoryJson = String(messageEvent.data)
                dispatchWhenCompanion { handleClearCategoryJson(categoryJson) }
            }

            WatchSyncPaths.SYNC_STARTED -> dispatchWhenCompanion(syncStateHolder::syncStarted)

            WatchSyncPaths.SYNC_COMPLETED ->
                dispatchWhenCompanion {
                    syncStateHolder.syncCompleted()
                    scope.launch { watchPrefs.setLastSuccessfulSyncMillis(nowMillis) }
                }

            WatchSyncPaths.SYNC_FAILED -> dispatchWhenCompanion(syncStateHolder::syncFailed)
        }
    }

    private fun dispatchWhenCompanion(block: () -> Unit) {
        companionUpdates.trySend(block)
    }

    private fun handleNodesJson(jsonStr: String, includeRadioStatus: Boolean) {
        try {
            val nodes = json.decodeFromString<List<WearableNode>>(jsonStr)
            nodeRepository.updateNodes(if (includeRadioStatus) nodes else nodes.map(WearableNode::withoutRadioStatus))
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized nodes" }
        }
    }

    private fun handleMessagesJson(jsonStr: String) {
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
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized messages" }
        }
    }

    private fun handleChannelsJson(jsonStr: String) {
        try {
            val channels = json.decodeFromString<List<WearableChannel>>(jsonStr)
            channelRepository.updateChannels(channels)
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized channels" }
        }
    }

    private fun handleQuickRepliesJson(jsonStr: String) {
        try {
            quickReplyRepository.updateReplies(json.decodeFromString<List<String>>(jsonStr))
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized quick replies" }
        }
    }

    private fun handleRadioStatusJson(jsonStr: String) {
        try {
            radioStatusRepository.updateStatus(json.decodeFromString<WearableRadioStatus>(jsonStr))
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
            Logger.w { "Unable to decode synchronized radio status" }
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
