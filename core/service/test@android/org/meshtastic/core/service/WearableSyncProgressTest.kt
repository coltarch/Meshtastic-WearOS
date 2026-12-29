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
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncCompletion
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.model.WatchSyncPublication
import org.meshtastic.core.repository.PacketRepository
import org.meshtastic.core.repository.RecentMessageLimit
import org.meshtastic.core.repository.RecentMessageRows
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
import kotlin.test.assertTrue
import org.meshtastic.core.model.Node as MeshNode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WearableSyncProgressTest {
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun recentMessageInvalidationsDebounceAndPublishTheBoundedSnapshotOnBothTransports() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs =
            FakeWatchPrefs().apply {
                syncPreferences.value =
                    WatchSyncPreferences(
                        syncNodes = false,
                        syncChannels = false,
                        syncRecentMessages = true,
                        recentMessageLimit = RecentMessageLimit.FIFTY,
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
        every { clients.addListener(any(), any()) } returns Tasks.forResult(Unit)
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
        val invalidations = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val limits = mutableListOf<Int>()
        var namespace = "initial-rows"
        val packets =
            object : PacketRepository by FakePacketRepository() {
                override fun getContacts() = error("Recent messages must not observe contacts")

                override fun observeRecentMessageInvalidations() = invalidations.onStart { emit(Unit) }

                override suspend fun getRecentMessages(
                    limit: Int,
                    getNode: suspend (String?) -> MeshNode,
                ): RecentMessageRows {
                    limits.add(limit)
                    return RecentMessageRows(namespace, emptyList())
                }
            }

        val service =
            WearableSyncService(
                clients,
                prefs,
                FakeNodeRepository(),
                packets,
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
        service.start()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("initial-rows", payloads.last().messageRowNamespace)
        val initialReads = limits.size
        snapshots.clear()
        payloads.clear()

        namespace = "merged-rows"
        assertTrue(invalidations.tryEmit(Unit))
        runCurrent()
        advanceTimeBy(500)
        assertTrue(invalidations.tryEmit(Unit))
        runCurrent()
        advanceTimeBy(749)
        runCurrent()
        assertEquals(initialReads, limits.size)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(initialReads + 1, limits.size)
        assertEquals(setOf(50), limits.toSet())
        val data = snapshots.single()
        val payload = payloads.single()
        assertEquals(category, payload.category)
        assertEquals("merged-rows", payload.messageRowNamespace)
        assertEquals(payload.messageRowNamespace, data.getString(WatchSyncPaths.MESSAGE_ROW_NAMESPACE_KEY))
        assertEquals(payload.sequence, data.getLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY))
        assertEquals(payload.payload, data.getString("messages_json"))

        // Keep invalidating faster than the quiet period across multiple maximum-wait windows.
        payloads.clear()
        val readsBeforeTraffic = limits.size
        repeat(18) { index ->
            namespace = "traffic-$index"
            assertTrue(invalidations.tryEmit(Unit))
            runCurrent()
            advanceTimeBy(500)
            runCurrent()
            if (index == 7) assertTrue(limits.size > readsBeforeTraffic)
        }
        assertTrue(limits.size >= readsBeforeTraffic + 3)
        assertTrue(payloads.last().messageRowNamespace?.startsWith("traffic-") == true)
        assertTrue(payloads.first().messageRowNamespace != payloads.last().messageRowNamespace)
        assertEquals(setOf(50), limits.toSet())

        // Cancel with a batch pending and verify the observer and pending refresh both stop.
        namespace = "pending"
        assertTrue(invalidations.tryEmit(Unit))
        runCurrent()
        val readsBeforeDisable = limits.size
        prefs.setSyncRecentMessagesEnabled(false)
        runCurrent()
        assertEquals(0, invalidations.subscriptionCount.value)
        assertTrue(invalidations.tryEmit(Unit))
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(readsBeforeDisable, limits.size)
    }

    @Test fun radioStatusCompletesProgressBeforeSendingCompletion() = verifyRadioStatusCompletion(versioned = false)

    @Test
    fun versionedCompletionMatchesBothCopiesAndIdentifiesDisabledCategories() =
        verifyRadioStatusCompletion(versioned = true)

    private fun verifyRadioStatusCompletion(versioned: Boolean) = runTest {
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
        val snapshots = mutableListOf<DataMap>()
        every { clients.putDataItem(any()) } calls
            {
                val request = it.args[0] as PutDataRequest
                if (request.uri.path == WatchSyncCategory.RadioStatus.snapshotPath(0)) {
                    snapshots.add(DataMap.fromByteArray(requireNotNull(request.data)))
                }
                Tasks.forResult(mock<DataItem>())
            }

        val state = WatchSyncStateHolder()
        val reportedProgress = mutableListOf<WatchSyncProgress?>()
        val statuses = mutableListOf<Pair<String, String?>>()
        val payloads = mutableListOf<WatchSyncPayload>()
        val completionPath = if (versioned) WatchSyncPaths.VERSIONED_COMPLETION else WatchSyncPaths.SYNC_COMPLETED
        every { clients.sendMessage(any(), any(), any()) } calls
            {
                val path = it.args[1] as String
                if (
                    path == WatchSyncPaths.SYNC_STARTED ||
                    path == WatchSyncPaths.SYNC_COMPLETED ||
                    path == WatchSyncPaths.VERSIONED_COMPLETION
                ) {
                    statuses.add(path to (it.args[2] as ByteArray?)?.decodeToString())
                }
                if (path == WatchSyncPaths.VERSIONED_PAYLOAD) {
                    payloads.add(Json.decodeFromString((it.args[2] as ByteArray).decodeToString()))
                }
                if (path == WatchSyncPaths.VERSIONED_PAYLOAD || path == completionPath) {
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
        service.performSynchronization(
            "watch",
            reportDisconnectedAsError = false,
            requestId = "request-1",
            versionedCompletion = versioned,
        )

        assertEquals(listOf(WatchSyncPaths.SYNC_STARTED, completionPath), statuses.map { it.first })
        assertEquals("request-1", statuses.first().second)
        val completionBody = requireNotNull(statuses.last().second)
        if (versioned) {
            val completion = Json.decodeFromString<WatchSyncCompletion>(completionBody)
            val payload = payloads.single()
            val data = snapshots.single()
            assertEquals("request-1", completion.requestId)
            assertEquals(payload.phoneEpoch, completion.phoneEpoch)
            assertEquals(data.getString(WatchSyncPaths.PHONE_EPOCH_KEY), completion.phoneEpoch)
            assertEquals(
                WatchSyncPublication(payload.version, requireNotNull(payload.sequence)),
                completion.publications.getValue(payload.category),
            )
            assertEquals(data.getLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY), payload.sequence)
            assertEquals(setOf(WatchSyncCategory.RadioStatus), completion.publications.keys)
            assertEquals(
                WatchSyncCategory.entries.filter { it != payload.category }.associateWith { 0L },
                completion.revocations,
            )
        } else {
            assertEquals("request-1", completionBody)
        }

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
