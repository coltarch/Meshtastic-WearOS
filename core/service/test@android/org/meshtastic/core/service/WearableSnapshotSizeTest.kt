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
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.WearableStatusCodes
import dev.mokkery.answering.calls
import dev.mokkery.answering.returns
import dev.mokkery.every
import dev.mokkery.matcher.any
import dev.mokkery.mock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.QuickChatAction
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.repository.WatchConnectionError
import org.meshtastic.core.repository.WatchConnectionState
import org.meshtastic.core.repository.WatchSyncPreferences
import org.meshtastic.core.repository.WatchSyncStateHolder
import org.meshtastic.core.testing.FakeWatchPrefs
import org.meshtastic.core.testing.message.FakeQuickChatActionRepository
import org.meshtastic.core.testing.node.FakeNodeRepository
import org.meshtastic.core.testing.radio.FakeServiceRepository
import org.meshtastic.core.testing.support.TestDataFactory
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WearableSnapshotSizeTest {
    @Test
    fun oversizedLiveEnvelopeSkipsBothCopiesAndRetryUsesShrunkenSnapshot() = runTest {
        val sync = SyncFixture(this)
        // About 60 KB in the DataMap string, over 100 KB after JSON escapes it a second time.
        sync.replies.setActions(listOf(QuickChatAction(message = "\\".repeat(30_000), position = 0)))

        sync.run("large")

        assertFalse(sync.snapshotPaths.any { it.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix) })
        val radio = sync.payloads.single()
        assertEquals(WatchSyncCategory.RadioStatus, radio.category)
        assertEquals(WatchSyncPaths.SYNC_FAILED to "large", sync.terminalStatuses.single())
        assertEquals(WatchConnectionError.SnapshotTooLarge, sync.state.state.value.error)
        assertNull(sync.prefs.lastSuccessfulSyncMillis.value)

        sync.replies.setActions(listOf(QuickChatAction(message = "Short reply", position = 0)))
        sync.run("retry")

        assertTrue(sync.snapshotPaths.any { it.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix) })
        val reply = sync.payloads.single { it.category == WatchSyncCategory.QuickReplies }
        assertEquals(listOf("Short reply"), Json.decodeFromString<List<String>>(reply.payload))
        assertTrue(assertNotNull(reply.sequence) > assertNotNull(radio.sequence))
        assertEquals(WatchSyncPaths.SYNC_COMPLETED to "retry", sync.terminalStatuses.last())
        assertEquals(WatchConnectionState.Connected, sync.state.state.value.connectionState)
        assertNotNull(sync.prefs.lastSuccessfulSyncMillis.value)
    }

    @Test
    fun oversizedDataMapDuringCleanupStillPublishesRevocations() = runTest {
        val sync = SyncFixture(this)
        sync.prefs.setSyncNodesEnabled(true)
        sync.prefs.setSyncRadioStatusEnabled(false)
        sync.nodes.setNodes(TestDataFactory.createTestNodes(2_000))

        sync.run("cleanup")

        assertTrue(sync.dataPaths.contains(WatchSyncCategory.RadioStatus.versionedRevocationPath(0L)))
        assertTrue(sync.snapshotPaths.isEmpty())
        assertTrue(sync.payloads.isEmpty())
        assertEquals(WatchSyncPaths.SYNC_FAILED to "cleanup", sync.terminalStatuses.single())
        assertEquals(WatchConnectionError.SnapshotTooLarge, sync.state.state.value.error)
        assertNull(sync.prefs.lastSuccessfulSyncMillis.value)
    }

    @Test
    fun platformSizeRejectionSuppressesLiveCopyAndCompletion() = runTest {
        val sync = SyncFixture(this, rejectQuickReplies = true)

        sync.run("rejected")

        assertTrue(sync.snapshotPaths.any { it.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix) })
        assertEquals(WatchSyncCategory.RadioStatus, sync.payloads.single().category)
        assertEquals(WatchSyncPaths.SYNC_FAILED to "rejected", sync.terminalStatuses.single())
        assertEquals(WatchConnectionError.SnapshotTooLarge, sync.state.state.value.error)
        assertNull(sync.prefs.lastSuccessfulSyncMillis.value)
    }

    private class SyncFixture(scope: TestScope, rejectQuickReplies: Boolean = false) {
        val prefs =
            FakeWatchPrefs().apply {
                syncPreferences.value =
                    WatchSyncPreferences(
                        syncNodes = false,
                        syncChannels = false,
                        syncRecentMessages = false,
                        syncQuickReplies = true,
                        syncRadioStatus = true,
                    )
            }
        val nodes = FakeNodeRepository()
        val replies = FakeQuickChatActionRepository()
        val state = WatchSyncStateHolder()
        val dataPaths = mutableListOf<String>()
        val snapshotPaths: List<String>
            get() = dataPaths.filter { path -> WatchSyncCategory.entries.any { path.startsWith(it.snapshotPrefix) } }

        val payloads = mutableListOf<WatchSyncPayload>()
        val terminalStatuses = mutableListOf<Pair<String, String?>>()

        private val service: WearableSyncService

        init {
            val dispatcher = StandardTestDispatcher(scope.testScheduler)
            val watch = mock<Node>()
            every { watch.id } returns "watch"
            every { watch.displayName } returns "Watch"
            val capability = mock<CapabilityInfo>()
            every { capability.nodes } returns setOf(watch)
            val clients = mock<WearableClients>()
            every { clients.getCapability(any(), any()) } returns Tasks.forResult(capability)
            every { clients.deleteDataItems(any<Uri>()) } returns Tasks.forResult(1)
            every { clients.putDataItem(any()) } calls
                {
                    val path = (it.args[0] as PutDataRequest).uri.path.orEmpty()
                    dataPaths.add(path)
                    if (rejectQuickReplies && path.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix)) {
                        Tasks.forException(ApiException(Status(WearableStatusCodes.DATA_ITEM_TOO_LARGE)))
                    } else {
                        Tasks.forResult(mock<DataItem>())
                    }
                }
            every { clients.sendMessage(any(), any(), any()) } calls
                {
                    val path = it.args[1] as String
                    val body = (it.args[2] as ByteArray?)?.decodeToString()
                    when (path) {
                        WatchSyncPaths.VERSIONED_PAYLOAD -> payloads.add(Json.decodeFromString(checkNotNull(body)))

                        WatchSyncPaths.SYNC_FAILED,
                        WatchSyncPaths.SYNC_COMPLETED,
                        -> terminalStatuses.add(path to body)
                    }
                    Tasks.forResult(1)
                }
            service =
                WearableSyncService(
                    clients,
                    prefs,
                    nodes,
                    mock(),
                    replies,
                    mock(),
                    FakeServiceRepository(),
                    state,
                    CoroutineDispatchers(dispatcher, dispatcher, dispatcher),
                    object : ApplicationCoroutineScope {
                        override val coroutineContext = scope.backgroundScope.coroutineContext
                    },
                    ApplicationProvider.getApplicationContext(),
                )
        }

        suspend fun run(requestId: String) =
            service.performSynchronization("watch", reportDisconnectedAsError = false, requestId = requestId)
    }
}
