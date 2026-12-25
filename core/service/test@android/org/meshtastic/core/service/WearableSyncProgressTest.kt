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
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataRequest
import dev.mokkery.answering.calls
import dev.mokkery.answering.returns
import dev.mokkery.every
import dev.mokkery.matcher.any
import dev.mokkery.mock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.repository.WatchConnectionState
import org.meshtastic.core.repository.WatchSyncPreferences
import org.meshtastic.core.repository.WatchSyncProgress
import org.meshtastic.core.repository.WatchSyncStage
import org.meshtastic.core.repository.WatchSyncStateHolder
import org.meshtastic.core.testing.FakeWatchPrefs
import org.meshtastic.core.testing.node.FakeNodeRepository
import org.meshtastic.core.testing.packet.FakePacketRepository
import org.meshtastic.core.testing.radio.FakeServiceRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WearableSyncProgressTest {
    @Test
    fun recentMessageSnapshotSendsTheSameRowNamespaceOnBothTransports() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs =
            FakeWatchPrefs().apply {
                syncPreferences.value =
                    WatchSyncPreferences(
                        syncNodes = false,
                        syncChannels = false,
                        syncRecentMessages = true,
                        syncQuickReplies = false,
                        syncRadioStatus = false,
                    )
            }
        val watch = mock<Node>()
        every { watch.id } returns "watch"
        every { watch.displayName } returns "Watch"
        val capability = mock<CapabilityInfo>()
        every { capability.nodes } returns setOf(watch)
        val clients = mock<WearableClients>()
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        every { clients.deleteDataItems(any<Uri>()) } returns Tasks.forResult(1)
        val category = WatchSyncCategory.RecentMessages
        val snapshots = mutableListOf<DataMap>()
        every { clients.putDataItem(any()) } calls
            {
                val request = it.args[0] as PutDataRequest
                if (request.uri.path == category.snapshotPath(0)) {
                    snapshots.add(DataMap.fromByteArray(requireNotNull(request.data)))
                }
                Tasks.forResult(mock<DataItem>())
            }
        val payloads = mutableListOf<WatchSyncPayload>()
        every { clients.sendMessage(any(), any(), any()) } calls
            {
                if (it.args[1] == WatchSyncPaths.VERSIONED_PAYLOAD) {
                    payloads.add(Json.decodeFromString((it.args[2] as ByteArray).decodeToString()))
                }
                Tasks.forResult(1)
            }
        val service =
            WearableSyncService(
                clients,
                prefs,
                FakeNodeRepository(),
                FakePacketRepository(),
                mock(),
                mock(),
                FakeServiceRepository(),
                WatchSyncStateHolder(),
                CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                object : ApplicationCoroutineScope {
                    override val coroutineContext = backgroundScope.coroutineContext
                },
                ApplicationProvider.getApplicationContext(),
            )
        service.performSynchronization(null, reportDisconnectedAsError = false)

        val data = snapshots.single()
        val payload = payloads.single()
        assertEquals(category, payload.category)
        assertEquals("fake-packet-rows", payload.messageRowNamespace)
        assertEquals(payload.messageRowNamespace, data.getString(WatchSyncPaths.MESSAGE_ROW_NAMESPACE_KEY))
        assertEquals(payload.sequence, data.getLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY))
        assertEquals(payload.payload, data.getString("messages_json"))
    }

    @Test
    fun radioStatusCompletesProgressBeforeSendingCompletion() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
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
        val capability = mock<CapabilityInfo>()
        every { capability.nodes } returns setOf(watch)
        val clients = mock<WearableClients>()
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        every { clients.deleteDataItems(any<Uri>()) } returns Tasks.forResult(1)
        every { clients.putDataItem(any()) } returns Tasks.forResult(mock<DataItem>())

        val state = WatchSyncStateHolder()
        val reportedProgress = mutableListOf<WatchSyncProgress?>()
        val statuses = mutableListOf<Pair<String, String?>>()
        every { clients.sendMessage(any(), any(), any()) } calls
            {
                val path = it.args[1] as String
                if (path == WatchSyncPaths.SYNC_STARTED || path == WatchSyncPaths.SYNC_COMPLETED) {
                    statuses.add(path to (it.args[2] as ByteArray?)?.decodeToString())
                }
                if (it.args[1] == WatchSyncPaths.VERSIONED_PAYLOAD || it.args[1] == WatchSyncPaths.SYNC_COMPLETED) {
                    reportedProgress.add(state.state.value.syncProgress)
                }
                Tasks.forResult(1)
            }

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
        service.performSynchronization(null, reportDisconnectedAsError = false, requestId = "request-1")

        assertEquals(
            listOf<Pair<String, String?>>(
                WatchSyncPaths.SYNC_STARTED to "request-1",
                WatchSyncPaths.SYNC_COMPLETED to "request-1",
            ),
            statuses,
        )

        assertEquals(
            listOf<WatchSyncProgress?>(
                WatchSyncProgress(WatchSyncStage.RadioStatus, completedStages = 0, totalStages = 1),
                WatchSyncProgress(WatchSyncStage.RadioStatus, completedStages = 1, totalStages = 1),
            ),
            reportedProgress,
        )
        assertEquals(WatchConnectionState.Connected, state.state.value.connectionState)
        assertNull(state.state.value.syncProgress)
    }
}
