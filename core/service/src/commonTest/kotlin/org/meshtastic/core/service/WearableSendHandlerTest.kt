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

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.meshtastic.core.model.WearableReply
import org.meshtastic.core.model.WearableSendRequest
import org.meshtastic.core.model.WearableSendResult
import org.meshtastic.core.repository.MessageQueue
import org.meshtastic.core.repository.PersistedPacketId
import org.meshtastic.core.repository.usecase.SendMessageOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WearableSendHandlerTest {
    private val records = mutableMapOf<String, WearableSendRecord>()
    private val scheduled = mutableListOf<PersistedPacketId>()
    private val action = WearableIncomingAction.SendMessage("hello", "0^all")
    private val mutex = Mutex()
    private var initialSends = 0
    private var failEnqueue = false
    private var refuse = false

    @Test
    fun `simultaneous requests and a retry after recreation return the original acceptance`() = runTest {
        val replies = List(2) { async { handler().handle(REQUEST_ID, action) } }.awaitAll()
        val replayed = handler().handle(REQUEST_ID, action)

        assertEquals(replies, listOf(replayed, replayed))
        assertEquals(WearableSendResult.ACCEPTED, replayed.result)
        assertEquals(PACKET.uuid, replayed.messageUuid)
        assertEquals(1, initialSends)
        assertEquals(listOf(PACKET), scheduled)
    }

    @Test
    fun `refusal returns a negative acknowledgment and may be retried`() = runTest {
        refuse = true
        val refused = handler().handle(REQUEST_ID, action)

        assertEquals(WearableSendResult.REFUSED, refused.result)
        assertNull(refused.messageUuid)
        assertEquals(emptyList(), scheduled)

        refuse = false
        assertEquals(WearableSendResult.ACCEPTED, handler().handle(REQUEST_ID, action).result)
        assertEquals(listOf(PACKET), scheduled)
    }

    @Test
    fun `enqueue failure returns an error and retries the same saved row`() = runTest {
        failEnqueue = true
        assertEquals(WearableSendResult.FAILED, handler().handle(REQUEST_ID, action).result)

        failEnqueue = false
        assertEquals(WearableSendResult.ACCEPTED, handler().handle(REQUEST_ID, action).result)
        assertEquals(1, initialSends)
        assertEquals(listOf(PACKET), scheduled)
    }

    @Test
    fun `unfinished reservation cannot create a second mesh message`() = runTest {
        records[REQUEST_ID] = WearableSendRecord.Reserved

        assertEquals(WearableSendResult.UNCONFIRMED, handler().handle(REQUEST_ID, action).result)
        assertEquals(0, initialSends)
        assertEquals(emptyList(), scheduled)
    }

    @Test
    fun `confirmed request requires a canonical identifier and uses the legacy destination rules`() {
        val router = WearableIncomingActionRouter()
        val request = WearableSendRequest(REQUEST_ID, WearableReply(null, 0, "hello"))
        val payload = Json.encodeToString(request).encodeToByteArray()

        assertEquals(request, router.confirmedRequest(payload))
        assertEquals(action, router.routeReply(request.reply))
        assertNull(router.confirmedRequest(Json.encodeToString(request.copy(id = "bad")).encodeToByteArray()))
    }

    private val queue =
        object : MessageQueue {
            override suspend fun enqueue(persistedId: PersistedPacketId) {
                check(!failEnqueue)
                scheduled += persistedId
            }
        }

    private fun handler() = WearableSendHandler(
        read = records::get,
        write = { id, record -> if (record == null) records.remove(id) else records[id] = record },
        send = { _, onSaved ->
            initialSends++
            if (refuse) {
                SendMessageOutcome.Refused
            } else {
                onSaved(PACKET)
                queue.enqueue(PACKET)
                SendMessageOutcome.Queued(1)
            }
        },
        queue = queue,
        mutex = mutex,
    )

    private companion object {
        const val REQUEST_ID = "ce76fd41-d86d-4548-862f-df4fa397d5b6"
        val PACKET = PersistedPacketId(1, 42)
    }
}
