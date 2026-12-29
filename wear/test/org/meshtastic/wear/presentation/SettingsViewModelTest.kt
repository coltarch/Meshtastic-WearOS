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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.meshtastic.core.model.WearableSendReceipt
import org.meshtastic.core.model.WearableSendRequest
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.data.WearDataLayerClient
import org.meshtastic.wear.data.WearPhoneRelink
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SettingsViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `companion sync delegates to the bounded Data Layer operation`() = runTest(dispatcher) {
        val client = RecordingDataLayerClient()
        val viewModel = CompanionConnectionViewModel(client)

        viewModel.refreshPhoneLink()
        advanceUntilIdle()

        assertEquals(1, client.syncCalls)
    }

    @Test
    fun cancellingRelinkDoesNotAdoptCandidateAndCanBeRetried() = runTest(dispatcher) {
        val client = RecordingDataLayerClient()
        val viewModel = CompanionConnectionViewModel(client)

        viewModel.lookForResetPhone()
        assertEquals(client.phone, viewModel.relinkCandidate.value)
        viewModel.cancelRelink()
        viewModel.confirmRelink()
        assertNull(viewModel.relinkCandidate.value)
        assertEquals(emptyList(), client.relinked)

        viewModel.lookForResetPhone()
        viewModel.confirmRelink()
        assertEquals(listOf(client.phone), client.relinked)
    }
}

private class RecordingDataLayerClient : WearDataLayerClient {
    override suspend fun findReplyPhone(): String? = null

    override suspend fun sendReply(nodeId: String, request: WearableSendRequest): WearableSendReceipt? = null

    override val syncState = MutableStateFlow<WearCompanionSyncState>(WearCompanionSyncState.PhoneUnavailable)
    var syncCalls = 0
    val phone = WearPhoneRelink("Phone", "source", "epoch")
    val relinked = mutableListOf<WearPhoneRelink>()

    override suspend fun findResetPhone(): WearPhoneRelink = phone

    override suspend fun relinkPhone(phone: WearPhoneRelink): Boolean = relinked.add(phone)

    override suspend fun synchronize() {
        syncCalls += 1
    }

    override suspend fun sendOpenOnPhone(path: String, payload: ByteArray): Boolean = true
}
