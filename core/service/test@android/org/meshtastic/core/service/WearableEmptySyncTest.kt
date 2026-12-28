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
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataRequest
import dev.mokkery.answering.calls
import dev.mokkery.answering.returns
import dev.mokkery.every
import dev.mokkery.matcher.any
import dev.mokkery.mock
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import org.meshtastic.core.repository.WatchConnectionError
import org.meshtastic.core.repository.WatchConnectionState
import org.meshtastic.core.repository.WatchSyncPreferences
import org.meshtastic.core.repository.WatchSyncStateHolder
import org.meshtastic.core.testing.FakeWatchPrefs
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@OptIn(ExperimentalCoroutinesApi::class)
class WearableEmptySyncTest {
    private val emptyPreferences =
        WatchSyncPreferences(
            syncNodes = false,
            syncChannels = false,
            syncRecentMessages = false,
            syncQuickReplies = false,
            syncRadioStatus = false,
        )

    @Test fun allDisabledClearsEveryCategoryOnEveryReachableWatch() = verifyEmptySync()

    @Test fun versionedEmptySyncIncludesAllRevocations() = verifyEmptySync(versioned = true)

    @Test fun versionedClearFailureSendsFailureWithoutCompletion() = verifyEmptySync(failClear = true, versioned = true)

    @Test fun clearFailureReportsFailureAfterAttemptingEveryCategory() = verifyEmptySync(failClear = true)

    @Test fun startFailureStillClearsEveryCategory() = verifyEmptySync(failStart = true)

    @Test fun completionFailureDoesNotPersistSuccessfulSync() = verifyEmptySync(failCompletion = true)

    @Test fun turningConnectivityOffRetriesAFailedClear() = verifyDisconnectCleanup(persistentFailure = false)

    @Test
    fun failedLiveClearDoesNotChangeDurableCleanupResult() =
        verifyDisconnectCleanup(persistentFailure = false, failLiveClear = true)

    @Test
    fun turningConnectivityOffDeletesSnapshotsWhileWatchIsOffline() =
        verifyDisconnectCleanup(persistentFailure = false, watchReachable = false)

    @Test
    fun turningConnectivityOffReportsPersistentOfflineDeleteFailure() =
        verifyDisconnectCleanup(persistentFailure = true, watchReachable = false)

    @Test
    fun offlineCategoryCleanupLeavesEnabledSnapshotsAlone() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = FakeWatchPrefs().apply { syncPreferences.value = emptyPreferences.copy(syncQuickReplies = true) }
        val capability = mock<CapabilityInfo>()
        every { capability.nodes } returns emptySet()
        val clients = mock<WearableClients>()
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        val putPaths = mutableListOf<String>()
        every { clients.putDataItem(any()) } calls
            {
                putPaths.add((it.args[0] as PutDataRequest).uri.path.orEmpty())
                Tasks.forResult(mock<DataItem>())
            }
        val deletedUris = mutableListOf<Uri>()
        every { clients.deleteDataItems(any<Uri>()) } calls
            {
                deletedUris.add(it.args[0] as Uri)
                Tasks.forResult(0)
            }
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
        service.performSynchronization(null, reportDisconnectedAsError = false)

        val disabled = WatchSyncCategory.entries - WatchSyncCategory.QuickReplies
        assertEquals(disabled.map { Uri.parse("wear://*${it.dataPath}") }, deletedUris)
        assertEquals(disabled.flatMap { listOf(it.revocationPath, it.versionedRevocationPath(0)) }, putPaths)
    }

    private fun verifyDisconnectCleanup(
        persistentFailure: Boolean,
        watchReachable: Boolean = true,
        failLiveClear: Boolean = false,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = FakeWatchPrefs().apply { syncPreferences.value = emptyPreferences }
        val node = mock<Node>()
        every { node.id } returns "watch"
        every { node.displayName } returns "Watch"
        val capability = mock<CapabilityInfo>()
        every { capability.nodes } returns if (watchReachable) setOf(node) else emptySet()
        val clients = mock<WearableClients>()
        every { clients.addListener(any(), any()) } returns Tasks.forResult(Unit)
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        every { clients.putDataItem(any()) } returns Tasks.forResult(mock<DataItem>())
        val deletedUris = mutableListOf<Uri>()
        var failNextDelete = false
        every { clients.deleteDataItems(any<Uri>()) } calls
            {
                val uri = it.args[0] as Uri
                deletedUris.add(uri)
                if (failNextDelete && uri.path == WatchSyncPaths.MESSAGES) {
                    failNextDelete = persistentFailure
                    Tasks.forException(IllegalStateException("delete failed"))
                } else {
                    Tasks.forResult(1)
                }
            }
        val clearCommands = mutableListOf<WatchSyncCategory>()
        every { clients.sendMessage(any(), any(), any()) } calls
            {
                val path = it.args[1] as String
                val category =
                    (it.args[2] as ByteArray?)
                        ?.takeIf { path == "/clear_sync_category" }
                        ?.let { bytes ->
                            Json.decodeFromString<WatchSyncCategory>(bytes.decodeToString())
                        }
                category?.let(clearCommands::add)
                if (category == WatchSyncCategory.RecentMessages && failLiveClear) {
                    Tasks.forException(IllegalStateException("clear failed"))
                } else {
                    Tasks.forResult(1)
                }
            }
        val state = WatchSyncStateHolder()
        val service =
            WearableSyncService(
                clients,
                prefs,
                mock(),
                mock(),
                mock(),
                mock(),
                mock(),
                state,
                CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                object : ApplicationCoroutineScope {
                    override val coroutineContext = backgroundScope.coroutineContext
                },
                ApplicationProvider.getApplicationContext(),
            )
        service.start()
        runCurrent()
        clearCommands.clear()
        deletedUris.clear()
        val shouldRetry = persistentFailure || (watchReachable && !failLiveClear)
        failNextDelete = shouldRetry

        prefs.setWatchConnectivityEnabled(false)
        runCurrent()
        val expectedUris = WatchSyncCategory.entries.map { Uri.parse("wear://*${it.dataPath}") }
        val expectedCommands = if (watchReachable) WatchSyncCategory.entries.toList() else emptyList()
        assertEquals(expectedUris, deletedUris)

        advanceTimeBy(1_000)
        runCurrent()
        service.performSynchronization(null, reportDisconnectedAsError = false)

        assertEquals(expectedCommands, clearCommands)
        assertEquals(if (shouldRetry) expectedUris + expectedUris else expectedUris, deletedUris)
        if (persistentFailure) {
            assertEquals(WatchConnectionState.SyncFailed, state.state.value.connectionState)
            assertEquals(WatchConnectionError.CleanupFailed, state.state.value.error)
        } else {
            assertEquals(WatchConnectionState.Disconnected, state.state.value.connectionState)
            assertNull(state.state.value.error)
        }
    }

    private fun verifyEmptySync(
        failClear: Boolean = false,
        failStart: Boolean = false,
        failCompletion: Boolean = false,
        versioned: Boolean = false,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val prefs = FakeWatchPrefs().apply { syncPreferences.value = emptyPreferences }
        val clients = mock<WearableClients>()
        val watches = if (versioned) listOf("watch-a") else listOf("watch-a", "watch-b")
        val nodes =
            watches
                .map { id ->
                    mock<Node>().also { node ->
                        every { node.id } returns id
                        every { node.displayName } returns id
                    }
                }
                .toSet()
        val capability = mock<CapabilityInfo>()
        every { capability.nodes } returns nodes
        val state = WatchSyncStateHolder()
        every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
        every { clients.putDataItem(any()) } returns Tasks.forResult(mock<DataItem>())
        val deletedPaths = mutableListOf<String?>()
        every { clients.deleteDataItems(any<Uri>()) } calls
            {
                deletedPaths.add((it.args[0] as Uri).path)
                if (failClear) Tasks.forException(IllegalStateException("delete failed")) else Tasks.forResult(1)
            }
        val messages = mutableListOf<Triple<String, String, ByteArray?>>()
        val completionPath = if (versioned) WatchSyncPaths.VERSIONED_COMPLETION else WatchSyncPaths.SYNC_COMPLETED
        every { clients.sendMessage(any(), any(), any()) } calls
            {
                val path = it.args[1] as String
                messages.add(Triple(it.args[0] as String, path, it.args[2] as ByteArray?))
                if ((failStart && path == WatchSyncPaths.SYNC_STARTED) || (failCompletion && path == completionPath)) {
                    Tasks.forException(IllegalStateException("status failed"))
                } else {
                    Tasks.forResult(1)
                }
            }
        // Strict, unused repositories ensure an empty plan never reads or transfers enabled-category payloads.
        val service =
            WearableSyncService(
                clients,
                prefs,
                mock(),
                mock(),
                mock(),
                mock(),
                mock(),
                state,
                CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                object : ApplicationCoroutineScope {
                    override val coroutineContext = backgroundScope.coroutineContext
                },
                ApplicationProvider.getApplicationContext(),
            )
        service.performSynchronization(
            watches.singleOrNull(),
            reportDisconnectedAsError = false,
            requestId = if (versioned) "empty" else null,
            versionedCompletion = versioned,
        )

        assertEquals(setOf("/nodes", "/channels", "/messages", "/quick_replies", "/radio_status"), deletedPaths.toSet())
        assertEquals(WatchSyncCategory.entries.size, deletedPaths.size)
        watches.forEach { watch ->
            val sent = messages.filter { it.first == watch }
            val clears = sent.filter { it.second == "/clear_sync_category" }
            assertEquals(
                WatchSyncCategory.entries.toSet(),
                clears
                    .map {
                        Json.decodeFromString<WatchSyncCategory>(checkNotNull(it.third).decodeToString())
                    }
                    .toSet(),
            )
            assertEquals(WatchSyncCategory.entries.size, clears.size)
            if (!failClear) assertEquals(WatchSyncPaths.SYNC_STARTED, sent.first().second)
            assertEquals(
                if (failClear || failStart || failCompletion) {
                    WatchSyncPaths.SYNC_FAILED
                } else {
                    completionPath
                },
                sent.last().second,
            )
            if (versioned && sent.last().second == completionPath) {
                val completion =
                    Json.decodeFromString<WatchSyncCompletion>(requireNotNull(sent.last().third).decodeToString())
                assertEquals("empty", completion.requestId)
                assertEquals(emptyMap(), completion.publications)
                assertEquals(WatchSyncCategory.entries.associateWith { 0L }, completion.revocations)
            }
        }
        if (failClear || failStart || failCompletion) {
            assertNull(prefs.lastSuccessfulSyncMillis.value)
            assertEquals(WatchConnectionState.SyncFailed, state.state.value.connectionState)
        } else {
            assertNotNull(prefs.lastSuccessfulSyncMillis.value)
            assertEquals(WatchConnectionState.Connected, state.state.value.connectionState)
        }
    }
}
