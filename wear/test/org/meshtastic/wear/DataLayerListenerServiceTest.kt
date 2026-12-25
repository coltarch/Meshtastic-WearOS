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
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package org.meshtastic.wear

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataItemAsset
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.MessageEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncConfirmation
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.model.WatchSyncRevocation
import org.meshtastic.core.model.WearableMessage
import org.meshtastic.core.model.WearableNode
import org.meshtastic.core.repository.WearOperatingMode
import org.meshtastic.wear.data.WearCompanionSyncStateHolder
import org.meshtastic.wear.di.WearStartupState
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
import org.meshtastic.wear.presentation.model.WearableRadioStatusRepository
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DataLayerListenerServiceTest {
    @After
    fun tearDown() {
        stopKoin()
        WearRecoveryClient.clear()
    }

    private fun grant(category: WatchSyncCategory, version: Long, epoch: String = "test-epoch") =
        WatchSyncConfirmation("test-request", epoch, mapOf(category to version), emptyMap())

    private fun revocation(category: WatchSyncCategory, version: Long) =
        "phone" to WatchSyncRevocation(category, version, "test-epoch")

    @Test
    fun copiedPayloadIsProcessedAfterBufferReleaseAndStartup() = verifyQuickReplyEvents(revokeBeforeStartup = false)

    @Test
    fun listenerStartupDoesNotAutomaticallyReplayRetainedSnapshots() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val preferences = app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val category = WatchSyncCategory.QuickReplies
        WatchPrivacyState(preferences).acceptSnapshot(category, 5, 12)
        val dispatcher = StandardTestDispatcher(testScheduler)
        val startup = WearStartupState().apply { initialize(WearOperatingMode.COMPANION, standaloneSupported = false) }
        val replies = WearableQuickReplyRepository()
        startKoin {
            modules(
                module {
                    single { CoroutineDispatchers(dispatcher, dispatcher, dispatcher) }
                    single { startup }
                    single { replies }
                    single { WearCompanionSyncStateHolder() }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = backgroundScope.coroutineContext
                        }
                    }
                },
            )
        }
        val controller = Robolectric.buildService(DataLayerListenerService::class.java).create()
        try {
            runCurrent()
            assertNull(replies.replies.value)
        } finally {
            controller.destroy()
            preferences.edit().clear().commit()
        }
    }

    @Test fun reconnectCleanupRejectsStaleQuickReplySnapshots() = verifyQuickReplyEvents(revokeBeforeStartup = true)

    @Test
    fun restartedListenerNotifiesOnlyNewIncomingDirectMessages() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val messages = WearableMessageRepository()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val startup = WearStartupState().apply { initialize(WearOperatingMode.COMPANION, standaloneSupported = false) }
        startKoin {
            modules(
                module {
                    single { CoroutineDispatchers(dispatcher, dispatcher, dispatcher) }
                    single { startup }
                    single { messages }
                    single { WearableQuickReplyRepository() }
                    single { WearCompanionSyncStateHolder() }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = backgroundScope.coroutineContext
                        }
                    }
                },
            )
        }
        val category = WatchSyncCategory.RecentMessages
        fun listener(version: Long) = Robolectric.buildService(DataLayerListenerService::class.java).create().apply {
            get().readRevocations = { emptyList() }
            get().confirmPermissions = { grant(category, version) }
            get().sendAcknowledgment = { _, _ -> }
        }
        fun snapshot(sequence: Long, vararg rows: WearableMessage, version: Long = 5) = event(
            WatchSyncPaths.VERSIONED_PAYLOAD,
            WatchSyncPayload(category, version, Json.encodeToString(rows.toList()), sequence, "test-epoch"),
        )
        fun previews() = notifications.activeNotifications.map {
            it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        }

        val history = WearableMessage(2, "0!abc", "Sender", "SE", "history", false, 100, address = "!abc")
        val fresh = history.copy(uuid = 3, text = "arrived while listener was down")
        val backfill = history.copy(uuid = 1, text = "older history", timestamp = 99)
        val first = listener(5)
        try {
            first.get().onMessageReceived(snapshot(10, history))
            runCurrent()
            assertEquals(listOf(history), messages.syncedMessages.value)
            assertEquals(emptyList(), previews())
        } finally {
            first.destroy()
        }

        val restarted = listener(5)
        try {
            val delivery = snapshot(12, backfill, fresh, history, fresh)
            restarted.get().onMessageReceived(delivery)
            runCurrent()
            assertEquals(listOf(fresh.text), previews())
            notifications.cancelAll()

            restarted.get().onMessageReceived(delivery)
            restarted.get().onMessageReceived(snapshot(11, history.copy(uuid = 4, text = "stale", timestamp = 101)))
            runCurrent()
            assertEquals(emptyList(), previews())
            assertTrue(messages.syncedMessages.value.any { it.uuid == fresh.uuid })

            val next = history.copy(uuid = 5, text = "next", timestamp = 101)
            val outgoing = next.copy(uuid = 6, text = "outgoing", isMe = true)
            val broadcast = next.copy(uuid = 7, text = "broadcast", address = null)
            restarted.get().onMessageReceived(snapshot(13, history, fresh, outgoing, next, broadcast))
            runCurrent()
            assertEquals(listOf(next.text), previews())

            restarted
                .get()
                .onMessageReceived(
                    event(WatchSyncPaths.VERSIONED_CLEAR, WatchSyncRevocation(category, 5, "test-epoch")),
                )
            runCurrent()
            assertEquals(emptyList(), previews())
            assertEquals(emptyList(), messages.syncedMessages.value)
            restarted.get().confirmPermissions = { grant(category, 6) }
            restarted.get().onMessageReceived(snapshot(14, history, next, version = 6))
            runCurrent()
            assertEquals(emptyList(), previews())
        } finally {
            restarted.destroy()
        }
    }

    @Test
    fun versionedRevocationClearsAndRejectsLegacyAfterRestart() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val startup = WearStartupState().apply { initialize(WearOperatingMode.COMPANION, standaloneSupported = false) }
        val replies = WearableQuickReplyRepository().apply { updateReplies(listOf("secret")) }
        startKoin {
            modules(
                module {
                    single { CoroutineDispatchers(dispatcher, dispatcher, dispatcher) }
                    single { startup }
                    single { replies }
                    single { WearCompanionSyncStateHolder() }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = backgroundScope.coroutineContext
                        }
                    }
                },
            )
        }
        val category = WatchSyncCategory.QuickReplies
        val controller = Robolectric.buildService(DataLayerListenerService::class.java).create()
        try {
            val buffer = TestEventBuffer.create()
            buffer.events = listOf(quickReplyEvent(buffer, category.versionedRevocationPath(4), 4, version = 4))
            controller.get().sendAcknowledgment = { _, _ -> }
            controller.get().onDataChanged(buffer)
            runCurrent()
            assertEquals(emptyList(), replies.replies.value)
            controller.destroy()
            val restarted = Robolectric.buildService(DataLayerListenerService::class.java).create()
            try {
                val delayed = TestEventBuffer.create()
                delayed.events = listOf(quickReplyEvent(delayed, category.dataPath, 100))
                restarted.get().onDataChanged(delayed)
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
            } finally {
                restarted.destroy()
            }
        } finally {
            app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun orderedSnapshotsSurviveReorderingRevocationAndListenerRestart() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val preferences = app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val startup = WearStartupState().apply { initialize(WearOperatingMode.COMPANION, standaloneSupported = false) }
        val replies = WearableQuickReplyRepository()
        startKoin {
            modules(
                module {
                    single { CoroutineDispatchers(dispatcher, dispatcher, dispatcher) }
                    single { startup }
                    single { replies }
                    single { WearCompanionSyncStateHolder() }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = backgroundScope.coroutineContext
                        }
                    }
                },
            )
        }
        val category = WatchSyncCategory.QuickReplies
        fun payload(sequence: Long, text: String, version: Long = 5, epoch: String = "test-epoch") =
            event(WatchSyncPaths.VERSIONED_PAYLOAD, WatchSyncPayload(category, version, "[\"$text\"]", sequence, epoch))
        val first = Robolectric.buildService(DataLayerListenerService::class.java).create()
        try {
            first.get().readRevocations = { emptyList() }
            first.get().confirmPermissions = { grant(category, 5) }
            first.get().onMessageReceived(payload(12, "new"))
            val delayed = TestEventBuffer.create()
            delayed.events = listOf(quickReplyEvent(delayed, category.snapshotPath(5), 0, version = 5, sequence = 11))
            first.get().onDataChanged(delayed)
            first.get().onMessageReceived(payload(12, "new"))
            // A reset phone can reuse a counter with different contents. It is not an equal replay.
            first.get().onMessageReceived(payload(12, "conflict"))
            runCurrent()
            assertEquals(listOf("new"), replies.replies.value)
            first.destroy()
            replies.clear()
            val restarted = Robolectric.buildService(DataLayerListenerService::class.java).create()
            try {
                restarted.get().readRevocations = { emptyList() }
                restarted.get().confirmPermissions = { null }
                restarted.get().onMessageReceived(payload(12, "new"))
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
                restarted.get().confirmPermissions = { grant(category, 5) }
                restarted.get().onMessageReceived(payload(12, "conflict"))
                restarted.get().onMessageReceived(payload(11, "old"))
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
                restarted.get().onMessageReceived(payload(12, "new"))
                runCurrent()
                assertEquals(listOf("new"), replies.replies.value)
                // A clear received while the snapshot confirmation is in flight must win.
                val delayedConfirmation = CompletableDeferred<WatchSyncConfirmation>()
                restarted.get().confirmPermissions = { delayedConfirmation.await() }
                restarted.get().onMessageReceived(payload(13, "revoked"))
                runCurrent()
                restarted.get().sendAcknowledgment = { _, _ -> }
                restarted
                    .get()
                    .onMessageReceived(
                        event(WatchSyncPaths.VERSIONED_CLEAR, WatchSyncRevocation(category, 5, "test-epoch")),
                    )
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
                delayedConfirmation.complete(grant(category, 5))
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)

                // No automatic generation reset, even after the replacement answers a live request.
                restarted.get().confirmPermissions = { grant(category, 0, "new-epoch") }
                restarted.get().onMessageReceived(payload(12, "replacement", version = 0, epoch = "new-epoch"))
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)

                assertTrue(WatchPrivacyState(preferences).replacePhone("phone", "new-epoch") { replies.clear() })
                restarted.get().onMessageReceived(payload(12, "replacement", version = 0, epoch = "new-epoch"))
                restarted.get().onMessageReceived(payload(999, "old phone"))
                restarted
                    .get()
                    .onMessageReceived(
                        event(WatchSyncPaths.VERSIONED_CLEAR, WatchSyncRevocation(category, 5, "test-epoch")),
                    )
                runCurrent()
                assertEquals(listOf("replacement"), replies.replies.value)
                restarted.get().confirmPermissions = { null }
                restarted
                    .get()
                    .onMessageReceived(event(WatchSyncPaths.VERSIONED_CLEAR, WatchSyncRevocation(category, 100)))
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
                restarted.get().confirmPermissions = { grant(category, 0, "new-epoch") }
                restarted.get().onMessageReceived(payload(12, "replacement", version = 0, epoch = "new-epoch"))
                runCurrent()
                assertEquals(listOf("replacement"), replies.replies.value)
            } finally {
                restarted.destroy()
            }
        } finally {
            preferences.edit().clear().commit()
        }
    }

    @Test
    fun reconnectReconcilesRevocationBeforeSnapshotsAndRetriesAcknowledgment() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val startup = WearStartupState().apply { initialize(WearOperatingMode.COMPANION, standaloneSupported = false) }
        val replies = WearableQuickReplyRepository().apply { updateReplies(listOf("secret")) }
        startKoin {
            modules(
                module {
                    single { CoroutineDispatchers(dispatcher, dispatcher, dispatcher) }
                    single { startup }
                    single { replies }
                    single { WearCompanionSyncStateHolder() }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = backgroundScope.coroutineContext
                        }
                    }
                },
            )
        }
        val category = WatchSyncCategory.QuickReplies
        val controller = Robolectric.buildService(DataLayerListenerService::class.java).create()
        val service = controller.get()
        val acknowledgments = mutableListOf<WatchSyncRevocation>()
        var attempts = 0
        var cleanupAttempts = 0
        val clearCategory = service.clearSynchronizedCategory
        service.clearSynchronizedCategory = {
            cleanupAttempts++
            if (cleanupAttempts == 1) error("cleanup failed")
            clearCategory(it)
        }
        WatchPrivacyState(app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE))
            .bindsPhone("phone", "test-epoch")
        service.confirmPermissions = { grant(category, 5) }
        service.sendAcknowledgment = { source, data ->
            assertEquals("phone", source)
            attempts++
            if (attempts == 1) error("offline")
            acknowledgments.add(Json.decodeFromString(data.decodeToString()))
        }
        try {
            service.readRevocations = { error("offline") }
            val offline = TestEventBuffer.create()
            offline.events = listOf(quickReplyEvent(offline, category.snapshotPath(3), 0, version = 3))
            service.onDataChanged(offline)
            runCurrent()
            assertEquals(listOf("secret"), replies.replies.value)
            service.readRevocations = { listOf(revocation(category, 4)) }
            val stale = TestEventBuffer.create()
            stale.events = listOf(quickReplyEvent(stale, category.snapshotPath(3), 1, version = 3))
            service.onDataChanged(stale)
            runCurrent()
            assertEquals(listOf("secret"), replies.replies.value)
            assertEquals(0, attempts)
            val retry = TestEventBuffer.create()
            retry.events = listOf(quickReplyEvent(retry, category.snapshotPath(3), 1, version = 3))
            service.onDataChanged(retry)
            runCurrent()
            assertEquals(emptyList(), replies.replies.value)
            assertEquals(1, attempts)
            val renewed = TestEventBuffer.create()
            renewed.events = listOf(quickReplyEvent(renewed, category.snapshotPath(5), 2, version = 5))
            service.onDataChanged(renewed)
            runCurrent()
            assertEquals(listOf("Hello"), replies.replies.value)
            assertEquals(listOf(WatchSyncRevocation(category, 4, "test-epoch")), acknowledgments)
            val livePayload = Json.encodeToString(WatchSyncPayload(category, 3, "[\"stale\"]")).encodeToByteArray()
            service.onMessageReceived(
                object : MessageEvent {
                    override fun getRequestId() = 1

                    override fun getPath() = WatchSyncPaths.VERSIONED_PAYLOAD

                    override fun getSourceNodeId() = "phone"

                    override fun getData() = livePayload
                },
            )
            runCurrent()
            assertEquals(listOf("Hello"), replies.replies.value)
            val malformed = Json.encodeToString(WatchSyncPayload(category, 8, "invalid")).encodeToByteArray()
            service.onMessageReceived(
                object : MessageEvent {
                    override fun getRequestId() = 2

                    override fun getPath() = WatchSyncPaths.VERSIONED_PAYLOAD

                    override fun getSourceNodeId() = "phone"

                    override fun getData() = malformed
                },
            )
            runCurrent()
            val clear = Json.encodeToString(WatchSyncRevocation(category, 5, "test-epoch")).encodeToByteArray()
            service.onMessageReceived(
                object : MessageEvent {
                    override fun getRequestId() = 3

                    override fun getPath() = WatchSyncPaths.VERSIONED_CLEAR

                    override fun getSourceNodeId() = "phone"

                    override fun getData() = clear
                },
            )
            runCurrent()
            assertEquals(emptyList(), replies.replies.value)
        } finally {
            controller.destroy()
            app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test
    fun nodeTelemetryRequiresAnIndependentCurrentRadioGrant() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferences = context.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val nodes = WearableNodeRepository()
        val startup = WearStartupState().apply { initialize(WearOperatingMode.COMPANION, standaloneSupported = false) }
        startKoin {
            modules(
                module {
                    single { CoroutineDispatchers(dispatcher, dispatcher, dispatcher) }
                    single { startup }
                    single { nodes }
                    single { WearableRadioStatusRepository() }
                    single { WearCompanionSyncStateHolder() }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = backgroundScope.coroutineContext
                        }
                    }
                },
            )
        }
        val nodeCategory = WatchSyncCategory.Nodes
        val radio = WatchSyncCategory.RadioStatus
        val node = WearableNode(1, "Node", "N", true, 90, 1f, 100)
        fun snapshot(sequence: Long, radioVersion: Long) = event(
            WatchSyncPaths.VERSIONED_PAYLOAD,
            WatchSyncPayload(
                nodeCategory,
                7,
                Json.encodeToString(listOf(node)),
                sequence,
                "test-epoch",
                radioVersion,
            ),
        )
        val controller = Robolectric.buildService(DataLayerListenerService::class.java).create()
        try {
            val service = controller.get()
            service.readRevocations = { emptyList() }
            service.sendAcknowledgment = { _, _ -> }
            service.confirmPermissions = { grant(nodeCategory, 7) }
            service.onMessageReceived(snapshot(1, 3))
            runCurrent()
            assertEquals("Node", nodes.syncedNodes.value.single().name)
            assertNull(nodes.syncedNodes.value.single().battery)

            service.confirmPermissions = {
                grant(nodeCategory, 7).copy(enabledVersions = mapOf(nodeCategory to 7, radio to 3))
            }
            service.onMessageReceived(snapshot(2, 3))
            runCurrent()
            assertEquals(90, nodes.syncedNodes.value.single().battery)

            service.onMessageReceived(
                event(WatchSyncPaths.VERSIONED_CLEAR, WatchSyncRevocation(radio, 3, "test-epoch")),
            )
            service.onMessageReceived(snapshot(3, 3))
            runCurrent()
            assertNull(nodes.syncedNodes.value.single().battery)

            service.confirmPermissions = {
                grant(nodeCategory, 7).copy(enabledVersions = mapOf(nodeCategory to 7, radio to 4))
            }
            service.onMessageReceived(snapshot(4, 3))
            runCurrent()
            assertNull(nodes.syncedNodes.value.single().battery)
            service.onMessageReceived(snapshot(5, 4))
            runCurrent()
            assertEquals(90, nodes.syncedNodes.value.single().battery)
        } finally {
            controller.destroy()
            preferences.edit().clear().commit()
        }
    }

    @Test
    fun startupRetriesWhenPhoneIsUnavailableAndWhenNoSnapshotWasApplied() = runTest {
        val category = WatchSyncCategory.QuickReplies
        var source: String? = null
        var confirmed = false
        var syncs = 0
        val recovery = backgroundScope.launch {
            WearRecoveryClient.recover(
                { source },
                { if (confirmed) grant(category, 5).copy(lastSequence = 10) else null },
                {
                    syncs++
                    // The first pass delivers only a delayed snapshot from before startup.
                    val sequence = if (syncs == 1) 10L else 12L
                    WearRecoveryClient.applied(WatchSyncPayload(category, 5, "[]", sequence, "test-epoch"))
                },
            )
        }
        runCurrent()
        assertEquals(0, syncs)
        source = "phone"
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(0, syncs)
        confirmed = true
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(1, syncs)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, syncs)
        assertTrue(recovery.isCompleted)
    }

    private inline fun <reified T> event(path: String, data: T): MessageEvent {
        val bytes = Json.encodeToString(data).encodeToByteArray()
        return object : MessageEvent {
            override fun getRequestId() = 1

            override fun getPath() = path

            override fun getSourceNodeId() = "phone"

            override fun getData() = bytes
        }
    }

    private fun verifyQuickReplyEvents(revokeBeforeStartup: Boolean) = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        WatchPrivacyState(prefs).bindsPhone("phone", "test-epoch")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val startup = WearStartupState()
        val replies = WearableQuickReplyRepository()
        startKoin {
            modules(
                module {
                    single { CoroutineDispatchers(dispatcher, dispatcher, dispatcher) }
                    single { startup }
                    single { replies }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = backgroundScope.coroutineContext
                        }
                    }
                },
            )
        }
        val category = WatchSyncCategory.QuickReplies
        val buffer = TestEventBuffer.create()
        val snapshot = quickReplyEvent(buffer, category.snapshotPath(1), timestamp = 10L, version = 1, sequence = 1)
        buffer.events =
            if (revokeBeforeStartup) {
                listOf(
                    snapshot,
                    quickReplyEvent(
                        buffer,
                        category.versionedRevocationPath(1),
                        timestamp = 10L,
                        version = 1,
                        epoch = "test-epoch",
                    ),
                )
            } else {
                listOf(snapshot)
            }
        val controller = Robolectric.buildService(DataLayerListenerService::class.java).create()
        val service = controller.get()
        service.confirmPermissions = { grant(category, 1) }
        service.readRevocations = { emptyList() }
        service.sendAcknowledgment = { _, _ -> }
        try {
            service.onDataChanged(buffer)
            assertEquals(1, buffer.releaseCount)
            runCurrent()
            assertNull(replies.replies.value)
            startup.initialize(WearOperatingMode.COMPANION, standaloneSupported = false)
            runCurrent()
            assertEquals(if (revokeBeforeStartup) emptyList() else listOf("Hello"), replies.replies.value)
            assertEquals(1, buffer.releaseCount)
        } finally {
            controller.destroy()
            prefs.edit().clear().commit()
        }
    }

    private fun quickReplyEvent(
        buffer: TestEventBuffer,
        path: String,
        timestamp: Long,
        type: Int = DataEvent.TYPE_CHANGED,
        version: Long? = null,
        sequence: Long? = version,
        epoch: String? = if (path.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix)) "test-epoch" else null,
    ): DataEvent = object : DataEvent {
        override fun getType(): Int = type

        override fun getDataItem(): DataItem = object : DataItem {
            override fun getUri(): Uri = Uri.parse("wear://phone$path")

            override fun getData(): ByteArray {
                check(buffer.releaseCount == 0 && type == DataEvent.TYPE_CHANGED)
                return DataMap()
                    .apply {
                        putLong(WatchSyncPaths.TIMESTAMP_KEY, timestamp)
                        version?.let { putLong(WatchSyncPaths.PRIVACY_VERSION_KEY, it) }
                        sequence?.let { putLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY, it) }
                        epoch?.let { putString(WatchSyncPaths.PHONE_EPOCH_KEY, it) }
                        if (
                            path == WatchSyncPaths.QUICK_REPLIES ||
                            path.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix)
                        ) {
                            putString("quick_replies_json", "[\"Hello\"]")
                        }
                    }
                    .toByteArray()
            }

            override fun getAssets(): MutableMap<String, DataItemAsset> = mutableMapOf()

            override fun setData(data: ByteArray?): DataItem = error("Not used")

            override fun freeze(): DataItem = this

            override fun isDataValid(): Boolean = buffer.releaseCount == 0
        }

        override fun freeze(): DataEvent = this

        override fun isDataValid(): Boolean = buffer.releaseCount == 0
    }

    @Test
    fun emptyBufferIsReleased() {
        val buffer = TestEventBuffer.create()
        DataLayerListenerService().onDataChanged(buffer)
        assertEquals(1, buffer.releaseCount)
    }

    @Test
    fun processingExceptionStillReleasesBuffer() {
        val buffer =
            TestEventBuffer.create().apply {
                events =
                    listOf(
                        object : DataEvent {
                            override fun getType(): Int = error("Malformed event")

                            override fun getDataItem(): DataItem = error("Not used")

                            override fun freeze(): DataEvent = this

                            override fun isDataValid(): Boolean = true
                        },
                    )
            }
        assertFailsWith<IllegalStateException> { DataLayerListenerService().onDataChanged(buffer) }
        assertEquals(1, buffer.releaseCount)
    }
}
