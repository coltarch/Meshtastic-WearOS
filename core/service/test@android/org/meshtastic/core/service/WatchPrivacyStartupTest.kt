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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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
import org.meshtastic.core.model.WatchSyncConfirmation
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.model.WatchSyncRevocation
import org.meshtastic.core.repository.WatchPrefs
import org.meshtastic.core.repository.WatchSyncPreferences
import org.meshtastic.core.repository.WatchSyncPrivacy
import org.meshtastic.core.repository.WatchSyncStateHolder
import org.meshtastic.core.testing.FakeWatchPrefs
import org.meshtastic.core.testing.node.FakeNodeRepository
import org.meshtastic.core.testing.radio.FakeServiceRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class WatchPrivacyStartupTest {
    @Test
    fun `pending revocation is retried before publishing a re-enabled category`() = runTest {
        val category = WatchSyncCategory.RadioStatus
        val state =
            MutableStateFlow(
                WatchSyncPrivacy(
                    true,
                    WatchSyncPreferences(false, false, false, syncQuickReplies = false),
                    versions = mapOf(category to 2L),
                    pendingRevocations = mapOf(category to 1L),
                ),
            )
        val prefs =
            object : WatchPrefs by FakeWatchPrefs() {
                override val syncPrivacy = state

                override suspend fun <T> withSyncPrivacy(block: (WatchSyncPrivacy) -> T): T = block(state.value)
            }
        val watch = mock<Node>()
        every { watch.id } returns "watch"
        every { watch.displayName } returns "Watch"
        val capability = mock<CapabilityInfo>()
        every { capability.nodes } returns setOf(watch)
        val clients = mock<WearableClients>()
        val stored = mutableSetOf<Uri>()
        every { clients.getDataItemUris(any()) } calls
            {
                val prefix = (it.args[0] as Uri).path.orEmpty()
                Tasks.forResult(stored.filter { uri -> uri.path.orEmpty().startsWith(prefix) })
            }
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        val messages = mutableListOf<WatchSyncPayload>()
        val clears = mutableListOf<WatchSyncRevocation>()
        every { clients.sendMessage(any(), any(), any()) } calls
            {
                if (it.args[1] == WatchSyncPaths.VERSIONED_PAYLOAD) {
                    messages.add(Json.decodeFromString((it.args[2] as ByteArray).decodeToString()))
                }
                if (it.args[1] == WatchSyncPaths.VERSIONED_CLEAR) {
                    clears.add(Json.decodeFromString((it.args[2] as ByteArray).decodeToString()))
                }
                Tasks.forResult(1)
            }
        val calls = mutableListOf<String>()
        val snapshotSequences = mutableListOf<Long>()
        every { clients.putDataItem(any()) } calls
            {
                val request = it.args[0] as PutDataRequest
                val path = request.uri.path
                if (path == category.snapshotPath(2)) {
                    snapshotSequences.add(
                        DataMap.fromByteArray(requireNotNull(request.data))
                            .getLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY),
                    )
                }
                calls.add("put:$path")
                stored.add(Uri.parse("wear://phone$path"))
                Tasks.forResult(mock<DataItem>())
            }
        var fail = true
        every { clients.deleteDataItems(any<Uri>()) } calls
            {
                val path = (it.args[0] as Uri).path
                calls.add("delete:$path")
                if (path == category.dataPath && fail) {
                    Tasks.forException(IllegalStateException("delete failed"))
                } else {
                    stored.removeAll { uri -> uri.path == path }
                    Tasks.forResult(0)
                }
            }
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
                WatchSyncStateHolder(),
                CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                object : ApplicationCoroutineScope {
                    override val coroutineContext = backgroundScope.coroutineContext
                },
                ApplicationProvider.getApplicationContext(),
            )
        service.performSynchronization(null, reportDisconnectedAsError = false)
        assertFalse("put:${category.snapshotPath(2)}" in calls)
        assertEquals(1L, state.value.pendingRevocations[category])
        fail = false
        calls.clear()
        service.performSynchronization(null, reportDisconnectedAsError = false)
        assertTrue(calls.indexOf("delete:${category.dataPath}") < calls.indexOf("put:${category.snapshotPath(2)}"))
        assertEquals(1L, state.value.pendingRevocations[category])
        assertTrue(messages.any { it.category == category && it.version == 2L })
        assertEquals(snapshotSequences.last(), messages.last { it.category == category }.sequence)

        // The old Play Services task can finish after deletion and outlive the original service.
        val stale = Uri.parse("wear://phone${category.snapshotPath(0)}")
        stored.add(stale)
        val restarted =
            WearableSyncService(
                clients,
                prefs,
                FakeNodeRepository(),
                mock(),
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
        restarted.performSynchronization(null, reportDisconnectedAsError = false)
        assertFalse(stale in stored)
        assertTrue(stored.any { it.path == category.snapshotPath(2) })
        assertTrue(snapshotSequences.last() > snapshotSequences.first())
        assertEquals(snapshotSequences.last(), messages.last { it.category == category }.sequence)

        val lastPayload = messages.last { it.category == category }
        restarted.confirmPrivacy("watch-request") { bytes ->
            val confirmation = Json.decodeFromString<WatchSyncConfirmation>(bytes.decodeToString())
            assertEquals("watch-request", confirmation.requestId)
            assertEquals(lastPayload.phoneEpoch, confirmation.phoneEpoch)
            assertEquals(lastPayload.sequence, confirmation.lastSequence)
            assertEquals(mapOf(category to 2L), confirmation.enabledVersions)
            assertEquals(mapOf(category to 1L), confirmation.pendingRevocations)
        }
        state.value = state.value.copy(connectivityEnabled = false)
        restarted.confirmPrivacy("new-request") { bytes ->
            val confirmation = Json.decodeFromString<WatchSyncConfirmation>(bytes.decodeToString())
            assertTrue(confirmation.enabledVersions.isEmpty())
            assertEquals(lastPayload.phoneEpoch, confirmation.phoneEpoch)
        }
        state.value = state.value.copy(connectivityEnabled = true)
        state.value = state.value.copy(versions = mapOf(category to 4L), pendingRevocations = mapOf(category to 3L))
        restarted.performSynchronization(null, reportDisconnectedAsError = false)
        val reordered = messages.filter { it.category == category }.distinctBy { it.version }.reversed()
        assertEquals(listOf(4L, 2L), reordered.map { it.version })
        assertEquals(listOf(3L, 1L), clears.filter { it.category == category }.map { it.version }.distinct().reversed())
    }

    @Test
    fun `delayed disabled connectivity blocks startup and manual sync then clears snapshots`() =
        verifyDelayedPrivacy(connectivityEnabled = false)

    @Test
    fun `delayed disabled categories are cleared before any payload`() =
        verifyDelayedPrivacy(connectivityEnabled = true)

    private fun verifyDelayedPrivacy(connectivityEnabled: Boolean) = runTest {
        val source = MutableSharedFlow<WatchSyncPrivacy>(replay = 1)
        val prefs =
            object : WatchPrefs by FakeWatchPrefs() {
                override val syncPrivacy = source
            }
        val paths = mutableListOf<String>()
        val clients = mock<WearableClients>()
        val capability = mock<CapabilityInfo>()
        every { capability.nodes } returns emptySet()
        every { clients.addListener(any(), any()) } returns Tasks.forResult(Unit)
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        every { clients.putDataItem(any()) } calls
            {
                paths.add((it.args[0] as PutDataRequest).uri.path.orEmpty())
                Tasks.forResult(mock<DataItem>())
            }
        every { clients.deleteDataItems(any<Uri>()) } returns Tasks.forResult(0)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service =
            WearableSyncService(
                clients,
                prefs,
                mock(),
                mock(),
                mock(),
                mock(),
                mock(),
                WatchSyncStateHolder(),
                CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                object : ApplicationCoroutineScope {
                    override val coroutineContext = backgroundScope.coroutineContext
                },
                ApplicationProvider.getApplicationContext(),
            )
        service.start()
        service.forceSync()
        runCurrent()
        assertFalse(service.connectivityAllowed)
        assertTrue(paths.isEmpty())

        source.emit(
            WatchSyncPrivacy(
                connectivityEnabled,
                WatchSyncPreferences(
                    syncNodes = false,
                    syncChannels = false,
                    syncRecentMessages = false,
                    syncQuickReplies = false,
                    syncRadioStatus = false,
                ),
            ),
        )
        runCurrent()
        assertEquals(connectivityEnabled, service.connectivityAllowed)
        assertEquals(
            WatchSyncCategory.entries.flatMap { listOf(it.revocationPath, it.versionedRevocationPath(0)) }.toSet(),
            paths.toSet(),
        )
        assertTrue(paths.none { path -> WatchSyncCategory.entries.any { it.dataPath == path } })
    }

    @Test
    fun `late data write after timeout triggers another cleanup`() = runTest {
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
        val pendingWrite = TaskCompletionSource<DataItem>()
        val watch = mock<Node>()
        every { watch.id } returns "watch"
        every { watch.displayName } returns "Watch"
        val capability = mock<CapabilityInfo>()
        every { capability.nodes } returns setOf(watch)
        val clients = mock<WearableClients>()
        every { clients.addListener(any(), any()) } returns Tasks.forResult(Unit)
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        every { clients.sendMessage(any(), any(), any()) } returns Tasks.forResult(1)
        every { clients.putDataItem(any()) } calls
            {
                val path = (it.args[0] as PutDataRequest).uri.path
                if (path == WatchSyncCategory.RadioStatus.snapshotPath(0)) {
                    pendingWrite.task
                } else {
                    Tasks.forResult(mock<DataItem>())
                }
            }
        val deletes = mutableListOf<String?>()
        every { clients.deleteDataItems(any<Uri>()) } calls
            {
                deletes.add((it.args[0] as Uri).path)
                Tasks.forResult(0)
            }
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
                WatchSyncStateHolder(),
                CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                object : ApplicationCoroutineScope {
                    override val coroutineContext = backgroundScope.coroutineContext
                },
                ApplicationProvider.getApplicationContext(),
            )
        service.start()
        runCurrent()
        prefs.setWatchConnectivityEnabled(false)
        runCurrent()
        advanceTimeBy(30_001)
        runCurrent()
        val beforeCompletion = deletes.count { it == WatchSyncCategory.RadioStatus.dataPath }
        assertTrue(beforeCompletion > 0)
        pendingWrite.setResult(mock<DataItem>())
        runCurrent()
        assertTrue(deletes.count { it == WatchSyncCategory.RadioStatus.dataPath } > beforeCompletion)
    }

    @Test
    fun `read failure never enables connectivity or publishes data`() = runTest {
        val prefs =
            object : WatchPrefs by FakeWatchPrefs() {
                override val syncPrivacy = flow<WatchSyncPrivacy> { throw IllegalStateException("read failed") }
            }
        val clients = mock<WearableClients>()
        val capability = mock<CapabilityInfo>()
        var writes = 0
        every { capability.nodes } returns emptySet()
        every { clients.addListener(any(), any()) } returns Tasks.forResult(Unit)
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        every { clients.putDataItem(any()) } calls
            {
                writes++
                Tasks.forResult(mock<DataItem>())
            }
        every { clients.deleteDataItems(any<Uri>()) } calls
            {
                writes++
                Tasks.forResult(0)
            }
        every { clients.sendMessage(any(), any(), any()) } calls
            {
                writes++
                Tasks.forResult(1)
            }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val service =
            WearableSyncService(
                clients,
                prefs,
                mock(),
                mock(),
                mock(),
                mock(),
                mock(),
                WatchSyncStateHolder(),
                CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                object : ApplicationCoroutineScope {
                    override val coroutineContext = backgroundScope.coroutineContext
                },
                ApplicationProvider.getApplicationContext(),
            )
        service.start()
        service.forceSync()
        runCurrent()
        assertFalse(service.connectivityAllowed)
        assertEquals(0, writes)
    }
}
