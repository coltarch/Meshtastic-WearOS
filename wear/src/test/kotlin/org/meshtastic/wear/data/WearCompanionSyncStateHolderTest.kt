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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class WearCompanionSyncStateHolderTest {
    @Test
    fun `sync can complete after thirty seconds`() = runTest {
        val holder = WearCompanionSyncStateHolder()
        holder.beginAttempt("first")
        val waiting = launch { awaitSyncResult(holder, 750.seconds) }
        runCurrent()
        advanceTimeBy(31_000)
        runCurrent()
        assertEquals(WearCompanionSyncState.Loading, holder.state.value)
        assertTrue(holder.statusCompleted("first"))
        waiting.join()
        assertEquals(WearCompanionSyncState.Ready, holder.state.value)
    }

    @Test
    fun `silent phone times out and matching late completion repairs state`() = runTest {
        val holder = WearCompanionSyncStateHolder()
        holder.beginAttempt("first")
        val waiting = launch { awaitSyncResult(holder, 750.seconds) }
        runCurrent()
        advanceTimeBy(750_000)
        runCurrent()
        waiting.join()
        assertEquals(WearCompanionSyncState.WaitingForFirstSync, holder.state.value)
        assertTrue(holder.statusCompleted("first"))
        assertEquals(WearCompanionSyncState.Ready, holder.state.value)
    }

    @Test
    fun `old and uncorrelated statuses cannot finish a newer attempt`() {
        val holder = WearCompanionSyncStateHolder()
        holder.beginAttempt("first")
        holder.syncTimedOut()
        holder.beginAttempt("second")
        holder.statusStarted("first")
        holder.statusFailed("first")
        assertFalse(holder.statusCompleted("first"))
        assertFalse(holder.statusCompleted(null))
        assertEquals(WearCompanionSyncState.Loading, holder.state.value)
        assertTrue(holder.statusCompleted("second"))
        assertEquals(WearCompanionSyncState.Ready, holder.state.value)
    }

    @Test
    fun `matching completion cannot undo a local failure or disconnect`() {
        val holder = WearCompanionSyncStateHolder()
        holder.beginAttempt("first")
        holder.syncFailed()
        assertFalse(holder.statusCompleted("first"))
        holder.beginAttempt("second")
        holder.phoneUnavailable()
        assertFalse(holder.statusCompleted("second"))
        assertEquals(WearCompanionSyncState.PhoneUnavailable, holder.state.value)
    }

    @Test
    fun `initial timeout becomes waiting for first sync`() {
        val holder = WearCompanionSyncStateHolder()

        holder.beginAttempt()
        holder.syncTimedOut()

        assertEquals(WearCompanionSyncState.WaitingForFirstSync, holder.state.value)
    }

    @Test
    fun `refresh failure preserves completed sync status for later retry`() {
        val holder = WearCompanionSyncStateHolder()
        holder.syncCompleted()

        holder.beginAttempt()
        assertEquals(WearCompanionSyncState.Retrying, holder.state.value)

        holder.syncFailed()
        assertEquals(WearCompanionSyncState.SyncFailed, holder.state.value)

        holder.beginAttempt()
        assertEquals(WearCompanionSyncState.Retrying, holder.state.value)
    }

    @Test
    fun `phone unavailability is distinct from synchronization failure`() {
        val holder = WearCompanionSyncStateHolder()

        holder.phoneUnavailable()

        assertEquals(WearCompanionSyncState.PhoneUnavailable, holder.state.value)
    }

    @Test
    fun `malformed payload failure cannot be overwritten by completion`() {
        val holder = WearCompanionSyncStateHolder()

        holder.beginAttempt()
        holder.syncFailed()
        holder.syncCompleted()

        assertEquals(WearCompanionSyncState.SyncFailed, holder.state.value)
    }
}
