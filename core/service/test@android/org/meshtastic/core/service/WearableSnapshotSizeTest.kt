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
import com.google.android.gms.wearable.DataMap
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
    fun oversizedDataMapDuringCleanupStillPublishesRevocationsAndOtherCategories() = runTest {
        val sync = SyncFixture(this)
        sync.prefs.setSyncNodesEnabled(true)
        sync.prefs.setSyncRadioStatusEnabled(false)
        sync.nodes.setNodes(TestDataFactory.createTestNodes(2_000))

        sync.run("cleanup")

        assertTrue(sync.dataPaths.contains(WatchSyncCategory.RadioStatus.versionedRevocationPath(0L)))
        assertEquals(listOf(WatchSyncCategory.QuickReplies.snapshotPath(0L)), sync.snapshotPaths)
        assertEquals(WatchSyncCategory.QuickReplies, sync.payloads.single().category)
        assertEquals(WatchSyncPaths.SYNC_FAILED to "cleanup", sync.terminalStatuses.single())
        assertEquals(WatchConnectionError.SnapshotTooLarge, sync.state.state.value.error)
        assertNull(sync.prefs.lastSuccessfulSyncMillis.value)
    }

    @Test
    fun platformSizeRejectionSuppressesLiveCopyAndCompletion() = runTest {
        val sync = SyncFixture(this)
        sync.dataFailure = ApiException(Status(WearableStatusCodes.DATA_ITEM_TOO_LARGE))

        sync.run("rejected", versioned = true)

        assertTrue(sync.snapshotPaths.any { it.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix) })
        assertEquals(WatchSyncCategory.RadioStatus, sync.payloads.single().category)
        assertEquals(WatchSyncPaths.SYNC_FAILED to "rejected", sync.terminalStatuses.single())
        assertEquals(WatchConnectionError.SnapshotTooLarge, sync.state.state.value.error)
        assertNull(sync.prefs.lastSuccessfulSyncMillis.value)
    }

    @Test
    fun dataBudgetIncludesSerializedKeysAndMetadata() = runTest {
        val sync = SyncFixture(this)
        val sample = "x".repeat(90_000)
        sync.setReply(sample)
        sync.run("sample")
        val map = DataMap.fromByteArray(sync.replyItems.single())
        val live = sync.payloads.single { it.category == WatchSyncCategory.QuickReplies }
        assertEquals(live.payload, map.getString("quick_replies_json"))
        assertEquals(live.version, map.getLong(WatchSyncPaths.PRIVACY_VERSION_KEY))
        assertEquals(live.sequence, map.getLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY))
        assertEquals(live.phoneEpoch, map.getString(WatchSyncPaths.PHONE_EPOCH_KEY))
        assertTrue(map.getLong(WatchSyncPaths.TIMESTAMP_KEY) > 0L)

        val boundary = sample + "x".repeat(99_000 - sync.replyItems.single().size)
        sync.setReply(boundary)
        sync.run("at-data-limit")
        assertEquals(99_000, sync.replyItems.last().size)
        assertEquals(WatchSyncPaths.SYNC_COMPLETED to "at-data-limit", sync.terminalStatuses.last())

        sync.setReply(boundary + "x")
        sync.run("over-data-limit")
        assertEquals(2, sync.replyItems.size)
        assertEquals(2, sync.replyMessages.size)
        assertEquals(WatchSyncPaths.SYNC_FAILED to "over-data-limit", sync.terminalStatuses.last())
        assertEquals(WatchConnectionError.SnapshotTooLarge, sync.state.state.value.error)
    }

    @Test
    fun liveBudgetIncludesEscapingAndEnvelopeAtExactBoundary() = runTest {
        val sync = SyncFixture(this)
        val sample = "\\".repeat(1_200) + "x".repeat(90_000)
        sync.setReply(sample)
        sync.run("sample")
        val boundary = sample + "x".repeat(100_000 - sync.replyMessages.single().size)
        sync.setReply(boundary)
        sync.run("at-message-limit")
        assertEquals(100_000, sync.replyMessages.last().size)
        assertTrue(sync.replyItems.last().size < 99_000)
        assertEquals(WatchSyncPaths.SYNC_COMPLETED to "at-message-limit", sync.terminalStatuses.last())

        sync.setReply(boundary + "x")
        sync.run("over-message-limit")
        assertEquals(2, sync.replyItems.size)
        assertEquals(2, sync.replyMessages.size)
        assertEquals(WatchSyncPaths.SYNC_FAILED to "over-message-limit", sync.terminalStatuses.last())
    }

    @Test
    fun multibyteTextExceedsBudgetEvenWithFewCharacters() = runTest {
        val sync = SyncFixture(this)
        sync.setReply("界".repeat(34_000))
        sync.run("utf8")

        assertTrue(sync.replyItems.isEmpty())
        assertTrue(sync.replyMessages.isEmpty())
        assertEquals(WatchSyncCategory.RadioStatus, sync.payloads.single().category)
        assertEquals(WatchSyncPaths.SYNC_FAILED to "utf8", sync.terminalStatuses.single())
        assertEquals(WatchConnectionError.SnapshotTooLarge, sync.state.state.value.error)
    }

    @Test
    fun failureOnEitherTransportStillReportsFailureWhenOtherCopyIsAccepted() = runTest {
        for (failData in listOf(true, false)) {
            val sync = SyncFixture(this)
            val failure = ApiException(Status(WearableStatusCodes.TARGET_NODE_NOT_CONNECTED))
            if (failData) sync.dataFailure = failure else sync.messageFailure = failure
            sync.run("partial")

            assertEquals(1, sync.replyItems.size)
            assertEquals(1, sync.replyMessages.size)
            assertEquals(WatchSyncCategory.RadioStatus, sync.payloads.last().category)
            assertEquals(WatchSyncPaths.SYNC_FAILED to "partial", sync.terminalStatuses.single())
            assertEquals(WatchConnectionError.SynchronizationFailed, sync.state.state.value.error)
            assertNull(sync.prefs.lastSuccessfulSyncMillis.value)
        }
    }

    private class SyncFixture(scope: TestScope) {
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
        val replyItems = mutableListOf<ByteArray>()
        val replyMessages = mutableListOf<ByteArray>()
        var dataFailure: Exception? = null
        var messageFailure: Exception? = null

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
                    val request = it.args[0] as PutDataRequest
                    val path = request.uri.path.orEmpty()
                    dataPaths.add(path)
                    if (path.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix)) {
                        replyItems.add(checkNotNull(request.data))
                        dataFailure?.let { failure ->
                            return@calls Tasks.forException<DataItem>(failure)
                        }
                    }
                    Tasks.forResult(mock<DataItem>())
                }
            every { clients.sendMessage(any(), any(), any()) } calls
                {
                    val path = it.args[1] as String
                    val bytes = it.args[2] as ByteArray?
                    val body = bytes?.decodeToString()
                    when (path) {
                        WatchSyncPaths.VERSIONED_PAYLOAD -> {
                            val payload = Json.decodeFromString<WatchSyncPayload>(checkNotNull(body))
                            payloads.add(payload)
                            if (payload.category == WatchSyncCategory.QuickReplies) {
                                replyMessages.add(checkNotNull(bytes))
                                messageFailure?.let { failure ->
                                    return@calls Tasks.forException<Int>(failure)
                                }
                            }
                        }

                        WatchSyncPaths.SYNC_FAILED,
                        WatchSyncPaths.SYNC_COMPLETED,
                        WatchSyncPaths.VERSIONED_COMPLETION,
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

        suspend fun run(requestId: String, versioned: Boolean = false) = service.performSynchronization(
            "watch",
            reportDisconnectedAsError = false,
            requestId = requestId,
            versionedCompletion = versioned,
        )

        fun setReply(text: String) = replies.setActions(listOf(QuickChatAction(message = text, position = 0)))
    }
}
