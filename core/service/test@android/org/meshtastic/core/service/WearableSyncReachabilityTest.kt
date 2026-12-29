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

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.Node
import dev.mokkery.answering.calls
import dev.mokkery.answering.returns
import dev.mokkery.every
import dev.mokkery.matcher.any
import dev.mokkery.mock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.repository.WatchConnectionError
import org.meshtastic.core.repository.WatchConnectionState
import org.meshtastic.core.repository.WatchSyncPreferences
import org.meshtastic.core.repository.WatchSyncProgress
import org.meshtastic.core.repository.WatchSyncStage
import org.meshtastic.core.repository.WatchSyncStateHolder
import org.meshtastic.core.testing.FakeWatchPrefs
import org.meshtastic.core.testing.node.FakeNodeRepository
import org.meshtastic.core.testing.radio.FakeServiceRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WearableSyncReachabilityTest {
    @Test fun lateCompletionRecordsTheSendWithoutRestoringReachability() = verifyLateCompletion(succeeds = true)

    @Test fun failedCompletionLeavesTheWatchUnreachableAndDoesNotRecordASend() = verifyLateCompletion(succeeds = false)

    private fun verifyLateCompletion(succeeds: Boolean) = runTest {
        val prefs =
            FakeWatchPrefs().apply {
                syncPreferences.value =
                    WatchSyncPreferences(
                        syncNodes = false,
                        syncChannels = false,
                        syncRecentMessages = false,
                        syncQuickReplies = false,
                        syncRadioStatus = true,
                    )
            }
        val watch = mock<Node>()
        every { watch.id } returns "watch"
        every { watch.displayName } returns "Watch"
        val reachable = mock<CapabilityInfo>()
        every { reachable.nodes } returns setOf(watch)
        val unreachable = mock<CapabilityInfo>()
        every { unreachable.nodes } returns emptySet()
        val clients = mock<WearableClients>()
        lateinit var listener: CapabilityClient.OnCapabilityChangedListener
        every { clients.addListener(any(), any()) } calls
            {
                listener = it.args[0] as CapabilityClient.OnCapabilityChangedListener
                Tasks.forResult(Unit)
            }
        val started = TaskCompletionSource<Int>()
        val completion = TaskCompletionSource<Int>()
        val statuses = mutableListOf<String>()
        var capabilityQueries = 0
        every { clients.getCapability(any(), any()) } calls
            {
                // Startup registers the listener. The privacy collector independently queues the first attempt.
                Tasks.forResult(if (capabilityQueries++ == 0) unreachable else reachable)
            }
        every { clients.deleteDataItems(any<Uri>()) } returns Tasks.forResult(1)
        every { clients.putDataItem(any()) } returns Tasks.forResult(mock<DataItem>())
        every { clients.sendMessage(any(), any(), any()) } calls
            {
                val path = it.args[1] as String
                statuses.add(path)
                when (path) {
                    WatchSyncPaths.SYNC_STARTED -> started.task
                    WatchSyncPaths.SYNC_COMPLETED -> completion.task
                    else -> Tasks.forResult(1)
                }
            }

        val state = WatchSyncStateHolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service =
            WearableSyncService(
                clients,
                prefs,
                FakeNodeRepository(),
                mock(),
                mock(),
                mock(),
                FakeServiceRepository(),
                state,
                CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                object : ApplicationCoroutineScope {
                    override val coroutineContext = backgroundScope.coroutineContext
                },
                ApplicationProvider.getApplicationContext(),
            )
        service.start()
        runCurrent()
        assertEquals(1, statuses.count { it == WatchSyncPaths.SYNC_STARTED })

        listener.onCapabilityChanged(unreachable)
        assertEquals(WatchConnectionState.CheckingConnection, state.state.value.connectionState)
        assertEquals(0, state.state.value.reachableWatchCount)
        started.setResult(1)
        runCurrent()

        assertEquals(1, statuses.count { it == WatchSyncPaths.SYNC_COMPLETED })
        assertEquals(WatchConnectionState.Syncing, state.state.value.connectionState)
        listener.onCapabilityChanged(unreachable)
        assertEquals(0, state.state.value.reachableWatchCount)
        assertEquals(WatchSyncProgress(WatchSyncStage.RadioStatus, 1, 1), state.state.value.syncProgress)
        assertNull(prefs.lastSuccessfulSyncMillis.value)

        if (succeeds) {
            completion.setResult(1)
            runCurrent()

            val completedAt = assertNotNull(prefs.lastSuccessfulSyncMillis.value)
            assertEquals(WatchConnectionState.Disconnected, state.state.value.connectionState)
            assertEquals(completedAt, state.state.value.lastCommunicationMillis)
            assertEquals(completedAt, state.state.value.lastSuccessfulSyncMillis)
        } else {
            completion.setException(IllegalStateException("Test completion failure"))
            runCurrent()

            assertEquals(1, statuses.count { it == WatchSyncPaths.SYNC_FAILED })
            assertEquals(WatchConnectionState.SyncFailed, state.state.value.connectionState)
            assertEquals(WatchConnectionError.SynchronizationFailed, state.state.value.error)
            assertNull(prefs.lastSuccessfulSyncMillis.value)
            assertNull(state.state.value.lastSuccessfulSyncMillis)
        }
        assertEquals(0, state.state.value.reachableWatchCount)
        assertNull(state.state.value.syncProgress)
    }
}
