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
package org.meshtastic.wear.presentation

import kotlinx.coroutines.CancellationException
import org.meshtastic.core.model.WearableSendResult
import org.meshtastic.wear.data.WearDataLayerClient
import org.meshtastic.wear.presentation.model.PendingWatchReply
import org.meshtastic.wear.presentation.model.WatchSendStatus
import org.meshtastic.wear.presentation.model.WearableMessageRepository

internal data class WatchReplyResult(val id: String, val status: WatchSendStatus)

/** Chat and notification sends use the same outbox and confirmation rules. */
internal class WearableReplySender(
    private val repository: WearableMessageRepository,
    private val client: WearDataLayerClient,
) {
    private val factory = WearableReplyFactory(repository)

    suspend fun send(contactKey: String, text: String): WatchReplyResult = transmit(factory.create(contactKey, text))

    suspend fun retry(id: String): WatchReplyResult? = repository.beginRetry(id)?.let { transmit(it) }

    private suspend fun transmit(reply: PendingWatchReply): WatchReplyResult {
        val id = reply.request.id
        try {
            val node = reply.phoneNodeId ?: client.findReplyPhone()
            if (node == null) {
                val current = repository.updateReply(id, WatchSendStatus.PHONE_UNAVAILABLE)
                return WatchReplyResult(id, current)
            }
            repository.updateReply(id, WatchSendStatus.SENDING, phoneNodeId = node)
            val receipt = client.sendReply(node, reply.request)
            val status =
                when (receipt?.result) {
                    WearableSendResult.ACCEPTED -> WatchSendStatus.ACCEPTED

                    WearableSendResult.REFUSED -> WatchSendStatus.REFUSED

                    WearableSendResult.FAILED -> WatchSendStatus.FAILED

                    WearableSendResult.UNCONFIRMED,
                    null,
                    -> WatchSendStatus.UNCONFIRMED
                }
            val current = repository.updateReply(id, status, phoneMessageUuid = receipt?.messageUuid)
            return WatchReplyResult(id, current)
        } catch (cancellation: CancellationException) {
            repository.updateReply(id, WatchSendStatus.UNCONFIRMED)
            throw cancellation
        }
    }
}
