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
package org.meshtastic.wear.presentation.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.model.WearableMessage
import org.meshtastic.core.model.WearableSendRequest

enum class WatchSendStatus(val canRetry: Boolean = false) {
    SENDING,
    ACCEPTED,
    PHONE_UNAVAILABLE(true),
    UNCONFIRMED(true),
    REFUSED(true),
    FAILED(true),
}

@Serializable
internal data class PendingWatchReply(
    val request: WearableSendRequest,
    val message: WearableMessage,
    val status: WatchSendStatus = WatchSendStatus.SENDING,
    val phoneNodeId: String? = null,
    val phoneMessageUuid: Long? = null,
)

class WearableMessageRepository
internal constructor(
    restoredReplies: List<PendingWatchReply>,
    private val persist: (List<PendingWatchReply>) -> Unit,
) {
    constructor() : this(emptyList(), {})

    private var phoneMessages = emptyList<WearableMessage>()
    private var pending =
        restoredReplies
            .associateBy { it.request.id }
            .mapValues { (_, reply) ->
                if (reply.status == WatchSendStatus.SENDING) reply.copy(status = WatchSendStatus.UNCONFIRMED) else reply
            }

    private val _syncedMessages = MutableStateFlow(displayMessages())
    val syncedMessages: StateFlow<List<WearableMessage>> = _syncedMessages.asStateFlow()

    private val _sendStatuses = MutableStateFlow(pending.mapValues { it.value.status })
    val sendStatuses: StateFlow<Map<String, WatchSendStatus>> = _sendStatuses.asStateFlow()

    @Synchronized
    fun updateMessages(messages: List<WearableMessage>) {
        phoneMessages = messages
        publish()
    }

    @Synchronized
    internal fun addLocalReply(reply: PendingWatchReply) {
        pending = pending + (reply.request.id to reply)
        publish()
    }

    @Synchronized
    internal fun beginRetry(id: String): PendingWatchReply? {
        val reply = pending[id]?.takeIf { it.status.canRetry } ?: return null
        return reply.copy(status = WatchSendStatus.SENDING).also(::addLocalReply)
    }

    @Synchronized
    internal fun updateReply(
        id: String,
        status: WatchSendStatus,
        phoneNodeId: String? = null,
        phoneMessageUuid: Long? = null,
    ): WatchSendStatus {
        val reply = pending[id] ?: return WatchSendStatus.ACCEPTED
        addLocalReply(
            reply.copy(
                status = status,
                phoneNodeId = phoneNodeId ?: reply.phoneNodeId,
                phoneMessageUuid = phoneMessageUuid ?: reply.phoneMessageUuid,
            ),
        )
        return status
    }

    private fun publish() {
        val matches = phoneMessages.filter(WearableMessage::isMe).mapNotNull { it.sendRequestId }.toSet()
        val previous = pending
        pending = pending.filterNot { (id, reply) ->
            id in matches ||
                phoneMessages.any { synced ->
                    synced.sendRequestId == null &&
                        synced.isMe &&
                        synced.uuid == reply.phoneMessageUuid &&
                        synced.contactKey == reply.message.contactKey
                }
        }
        if (pending != previous || pending.isNotEmpty()) persist(pending.values.toList())
        _sendStatuses.value = pending.mapValues { it.value.status }
        _syncedMessages.value = displayMessages()
    }

    private fun displayMessages(): List<WearableMessage> = (
        phoneMessages +
            pending.values.map { reply ->
                val status =
                    when (reply.status) {
                        WatchSendStatus.SENDING -> MessageStatus.UNKNOWN
                        WatchSendStatus.ACCEPTED -> MessageStatus.QUEUED
                        else -> MessageStatus.ERROR
                    }
                reply.message.copy(status = status)
            }
        )
        .sortedByDescending(WearableMessage::timestamp)
}
