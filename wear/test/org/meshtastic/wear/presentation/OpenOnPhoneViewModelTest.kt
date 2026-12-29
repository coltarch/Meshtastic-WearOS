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

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.model.WearableSendReceipt
import org.meshtastic.core.model.WearableSendRequest
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.data.WearDataLayerClient
import org.meshtastic.wear.presentation.model.WearableChannelRepository
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class OpenOnPhoneViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val client = OpenOnPhoneTestClient()

    @BeforeTest
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun nodeDetailsHandlesFailedSendsAndRetry() = runTest(dispatcher) {
        val viewModel = NodeDetailsViewModel(client)
        try {
            checkSends(viewModel.openOnPhoneState, "/open_node_on_phone" to "202") { viewModel.openOnPhone(202) }
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun chatHandlesFailedSendsAndRetry() = runTest(dispatcher) {
        val viewModel = chatViewModel(client)
        try {
            checkSends(viewModel.openOnPhoneState, "/open_on_phone" to "3^all") { viewModel.openOnPhone("3^all") }
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private fun TestScope.checkSends(
        state: StateFlow<OpenOnPhoneState>,
        expectedCommand: Pair<String, String?>,
        open: () -> Unit,
    ) {
        val response = CompletableDeferred<Boolean>()
        client.result = { response.await() }
        open()
        open()
        runCurrent()
        assertEquals(OpenOnPhoneState.Sending, state.value)
        assertEquals(listOf(expectedCommand), client.commands)

        response.complete(false)
        runCurrent()
        assertEquals(OpenOnPhoneState.Failed, state.value)

        client.result = { error("Simulated Data Layer exception") }
        open()
        runCurrent()
        assertEquals(OpenOnPhoneState.Failed, state.value)

        client.result = { true }
        open()
        runCurrent()
        assertEquals(OpenOnPhoneState.Idle, state.value)
        assertEquals(List(3) { expectedCommand }, client.commands)
    }
}

internal fun chatViewModel(
    client: WearDataLayerClient,
    repository: WearableMessageRepository = WearableMessageRepository(),
) = ChatViewModel(
    repository = repository,
    channelRepository = WearableChannelRepository(),
    quickReplyRepository = WearableQuickReplyRepository(),
    dataLayerClient = client,
    applicationScope =
    object : ApplicationCoroutineScope {
        override val coroutineContext = Dispatchers.Main
    },
)

internal class OpenOnPhoneTestClient : WearDataLayerClient {
    override val syncState = MutableStateFlow<WearCompanionSyncState>(WearCompanionSyncState.Ready)
    val commands = mutableListOf<Pair<String, String?>>()
    var result: suspend () -> Boolean = { false }

    override suspend fun findReplyPhone(): String? = null

    override suspend fun sendReply(nodeId: String, request: WearableSendRequest): WearableSendReceipt? = null

    override suspend fun synchronize() = Unit

    override suspend fun sendOpenOnPhone(path: String, payload: ByteArray): Boolean {
        commands += path to payload?.decodeToString()
        return result()
    }
}
