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
package org.meshtastic.wear.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.meshtastic.core.model.WatchSyncCompletion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WearCompanionSyncStateHolderTest {
    private val source = "phone"
    private val epoch = "epoch"

    @Test
    fun `phone publication alone does not finish the wait`() = runTest {
        val holder = WearCompanionSyncStateHolder()
        holder.request("first")
        val waiting = launch { awaitSyncResult(holder, 750.seconds) }
        runCurrent()
        advanceTimeBy(31_000)
        runCurrent()
        val completion = completion("first")
        assertTrue(holder.recordCompletion(source, completion))
        assertEquals(WearCompanionSyncState.Loading, holder.state.value)
        assertTrue(waiting.isActive)

        assertTrue(holder.verifiedCompletion(source, completion))
        waiting.join()
        assertEquals(WearCompanionSyncState.Ready, holder.state.value)
        assertFalse(holder.recordCompletion(source, completion))
    }

    @Test
    fun `timeout can recover with late verified application`() = runTest {
        val holder = WearCompanionSyncStateHolder()
        holder.request("first")
        val waiting = launch { awaitSyncResult(holder, 750.seconds) }
        runCurrent()
        advanceTimeBy(750_000)
        runCurrent()
        waiting.join()
        assertEquals(WearCompanionSyncState.WaitingForFirstSync, holder.state.value)

        val completion = completion("first")
        assertTrue(holder.recordCompletion(source, completion))
        assertEquals(WearCompanionSyncState.WaitingForFirstSync, holder.state.value)
        assertTrue(holder.verifiedCompletion(source, completion))
        assertEquals(WearCompanionSyncState.Ready, holder.state.value)
    }

    @Test
    fun `retry rejects old responses wrong peers and replaced installations`() {
        val holder = WearCompanionSyncStateHolder()
        holder.request("first")
        val first = completion("first")
        assertTrue(holder.recordCompletion(source, first))
        holder.syncTimedOut()
        holder.request("second")
        val second = completion("second")

        holder.syncFailed("first", source)
        holder.legacyCompleted(source, "second")
        assertFalse(holder.verifiedCompletion(source, first))
        assertFalse(holder.recordCompletion(source, first))
        assertFalse(holder.recordCompletion("another phone", second))
        assertFalse(holder.recordCompletion(source, second.copy(phoneEpoch = "reinstalled")))
        assertEquals(WearCompanionSyncState.Loading, holder.state.value)
        assertTrue(holder.recordCompletion(source, second))
        assertTrue(holder.verifiedCompletion(source, second))
    }

    @Test
    fun `failed request and relink invalidate pending completion`() {
        val holder = WearCompanionSyncStateHolder()
        holder.request("first")
        val first = completion("first")
        assertTrue(holder.recordCompletion(source, first))
        holder.syncFailed("first", source)
        assertFalse(holder.verifiedCompletion(source, first))
        assertEquals(WearCompanionSyncState.SyncFailed, holder.state.value)

        holder.request("second")
        val second = completion("second")
        assertTrue(holder.recordCompletion(source, second))
        holder.resetPhone()
        assertFalse(holder.prepareRequest("second", source, epoch))
        assertFalse(holder.verifiedCompletion(source, second))
        assertEquals(WearCompanionSyncState.PhoneUnavailable, holder.state.value)
    }

    @Test
    fun `legacy completion offers an unverified result`() {
        val holder = WearCompanionSyncStateHolder()
        holder.beginAttempt("legacy")
        assertTrue(holder.prepareRequest("legacy", source, epoch = null))
        holder.legacyCompleted("wrong peer", "legacy")
        assertEquals(WearCompanionSyncState.Loading, holder.state.value)
        holder.legacyCompleted(source, "legacy")
        assertEquals(WearCompanionSyncState.Unverified, holder.state.value)
    }

    @Test
    fun `refresh timeout preserves previous sync status for retry`() {
        val holder = WearCompanionSyncStateHolder()
        val first = completion("first")
        holder.request(first.requestId)
        assertTrue(holder.recordCompletion(source, first))
        assertTrue(holder.verifiedCompletion(source, first))

        holder.request("second")
        assertEquals(WearCompanionSyncState.Retrying, holder.state.value)
        holder.syncTimedOut()
        assertEquals(WearCompanionSyncState.SyncFailed, holder.state.value)
        holder.request("third")
        assertEquals(WearCompanionSyncState.Retrying, holder.state.value)
    }

    private fun WearCompanionSyncStateHolder.request(id: String) {
        beginAttempt(id)
        assertTrue(prepareRequest(id, source, epoch))
    }

    private fun completion(id: String) = WatchSyncCompletion(id, epoch, emptyMap(), emptyMap())
}
