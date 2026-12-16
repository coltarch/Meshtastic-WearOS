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
package org.meshtastic.core.service

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.meshtastic.core.common.util.safeCatching
import org.meshtastic.core.model.WearableSendReceipt
import org.meshtastic.core.model.WearableSendResult
import org.meshtastic.core.repository.MessageQueue
import org.meshtastic.core.repository.PersistedPacketId
import org.meshtastic.core.repository.usecase.SendMessageOutcome

/** Stores only request and row identities. The reservation survives interruption before the saved row is known. */
internal sealed interface WearableSendRecord {
    data object Reserved : WearableSendRecord

    data class Saved(val packet: PersistedPacketId, val accepted: Boolean = false) : WearableSendRecord
}

internal class WearableSendHandler(
    private val read: (String) -> WearableSendRecord?,
    private val write: (String, WearableSendRecord?) -> Unit,
    private val send: suspend (WearableIncomingAction.SendMessage, (PersistedPacketId) -> Unit) -> SendMessageOutcome,
    private val queue: MessageQueue,
    private val mutex: Mutex,
) {
    suspend fun handle(id: String, action: WearableIncomingAction.SendMessage): WearableSendReceipt = mutex.withLock {
        safeCatching {
            when (val existing = read(id)) {
                is WearableSendRecord.Saved -> {
                    if (existing.accepted) {
                        WearableSendReceipt(id, WearableSendResult.ACCEPTED, existing.packet.uuid)
                    } else {
                        queue.enqueueConfirmed(existing.packet)
                        accept(id, existing.packet)
                    }
                }

                WearableSendRecord.Reserved -> WearableSendReceipt(id, WearableSendResult.UNCONFIRMED)

                null -> sendNew(id, action)
            }
        }
            .getOrElse { WearableSendReceipt(id, WearableSendResult.FAILED) }
    }

    private suspend fun sendNew(id: String, action: WearableIncomingAction.SendMessage): WearableSendReceipt {
        write(id, WearableSendRecord.Reserved)
        var saved: PersistedPacketId? = null
        return when (
            send(action) { packet ->
                write(id, WearableSendRecord.Saved(packet))
                saved = packet
            }
        ) {
            is SendMessageOutcome.Queued -> accept(id, checkNotNull(saved))

            SendMessageOutcome.Refused,
            SendMessageOutcome.TransparentMode,
            -> {
                write(id, null)
                WearableSendReceipt(id, WearableSendResult.REFUSED)
            }
        }
    }

    private fun accept(id: String, packet: PersistedPacketId): WearableSendReceipt {
        write(id, WearableSendRecord.Saved(packet, accepted = true))
        return WearableSendReceipt(id, WearableSendResult.ACCEPTED, packet.uuid)
    }
}
