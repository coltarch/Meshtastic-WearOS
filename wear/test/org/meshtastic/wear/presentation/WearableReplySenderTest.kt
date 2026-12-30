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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.model.WearableSendReceipt
import org.meshtastic.core.model.WearableSendRequest
import org.meshtastic.core.model.WearableSendResult
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.data.WearDataLayerClient
import org.meshtastic.wear.presentation.model.WatchSendStatus
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class WearableReplySenderTest {
    private val repository = WearableMessageRepository()
    private val transport = ReplyTransport()
    private val sender = WearableReplySender(repository, transport)

    @Test
    fun `missing phone leaves a visible error and retry keeps the same request`() = runTest {
        transport.phone = null
        val result = sender.send(CONTACT, "hello")

        assertEquals(WatchSendStatus.PHONE_UNAVAILABLE, result.status)
        assertEquals(MessageStatus.ERROR, repository.syncedMessages.value.single().status)
        assertEquals(emptyList(), transport.requests)

        transport.phone = "phone"
        transport.result = WearableSendResult.ACCEPTED
        assertEquals(WatchSendStatus.ACCEPTED, sender.retry(result.id)?.status)
        assertEquals(result.id, transport.requests.single().second.id)
        assertEquals(MessageStatus.QUEUED, repository.syncedMessages.value.single().status)
        assertNull(sender.retry(result.id))
    }

    @Test
    fun `unconfirmed retry stays on the original phone and refusal is visible`() = runTest {
        val result = sender.send(CONTACT, "hello")
        assertEquals(WatchSendStatus.UNCONFIRMED, result.status)
        assertEquals(MessageStatus.ERROR, repository.syncedMessages.value.single().status)

        transport.phone = "other-phone"
        transport.result = WearableSendResult.REFUSED
        assertEquals(WatchSendStatus.REFUSED, sender.retry(result.id)?.status)
        assertEquals(listOf("phone", "phone"), transport.requests.map { it.first })
        assertEquals(listOf(result.id, result.id), transport.requests.map { it.second.id })
        assertEquals(WatchSendStatus.REFUSED, repository.sendStatuses.value.getValue(result.id))
    }

    @Test
    fun `sync keeps unrelated identical messages and replaces only the matching watch send`() = runTest {
        val first = sender.send(CONTACT, "hello")
        val second = sender.send(CONTACT, "hello")
        assertNotEquals(first.id, second.id)
        val local = repository.syncedMessages.value.first { it.sendRequestId == first.id }
        val unrelated = local.copy(uuid = 7, sendRequestId = null, status = MessageStatus.DELIVERED)

        repository.updateMessages(listOf(unrelated))
        assertEquals(3, repository.syncedMessages.value.size)

        val delivered = local.copy(uuid = 8, status = MessageStatus.DELIVERED)
        repository.updateMessages(listOf(delivered, unrelated))

        assertEquals(setOf(7L, 8L), repository.syncedMessages.value.filter { it.uuid > 0 }.map { it.uuid }.toSet())
        assertEquals(setOf(second.id), repository.sendStatuses.value.keys)
        assertEquals(MessageStatus.DELIVERED, repository.syncedMessages.value.first { it.uuid == 8L }.status)
        assertNull(sender.retry(first.id))
    }

    @Test
    fun `acknowledgment reconciles a snapshot that arrived before its request identity was synchronized`() = runTest {
        transport.result = WearableSendResult.ACCEPTED
        val result = sender.send(CONTACT, "hello")
        val watchMessage = repository.syncedMessages.value.single()
        val synced = watchMessage.copy(uuid = PHONE_MESSAGE_UUID, sendRequestId = null, status = MessageStatus.ENROUTE)

        repository.updateMessages(listOf(synced))

        assertEquals(listOf(synced), repository.syncedMessages.value)
        assertNull(repository.sendStatuses.value[result.id])
    }

    @Test
    fun `cancellation preserves unconfirmed reply and propagates`() = runTest {
        transport.cancelSend = true
        assertFailsWith<CancellationException> { sender.send(CONTACT, "hello") }
        assertEquals(WatchSendStatus.UNCONFIRMED, repository.sendStatuses.value.values.single())
    }

    private class ReplyTransport : WearDataLayerClient {
        override val syncState = MutableStateFlow<WearCompanionSyncState>(WearCompanionSyncState.Ready)
        var phone: String? = "phone"
        var result: WearableSendResult? = null
        var cancelSend = false
        val requests = mutableListOf<Pair<String, WearableSendRequest>>()

        override suspend fun findReplyPhone(): String? = phone

        override suspend fun sendReply(nodeId: String, request: WearableSendRequest): WearableSendReceipt? {
            if (cancelSend) throw CancellationException("cancelled")
            requests += nodeId to request
            return result?.let {
                WearableSendReceipt(
                    request.id,
                    it,
                    PHONE_MESSAGE_UUID.takeIf { _ -> it == WearableSendResult.ACCEPTED },
                )
            }
        }

        override suspend fun synchronize() = Unit

        override suspend fun sendOpenOnPhone(path: String, payload: ByteArray): Boolean = false
    }

    private companion object {
        const val CONTACT = "0^all"
        const val PHONE_MESSAGE_UUID = 123L
    }
}
