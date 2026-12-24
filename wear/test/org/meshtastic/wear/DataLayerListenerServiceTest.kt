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
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataItemAsset
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.MessageEvent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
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
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.model.WatchSyncRevocation
import org.meshtastic.core.repository.WearOperatingMode
import org.meshtastic.wear.data.WearCompanionSyncStateHolder
import org.meshtastic.wear.di.WearStartupState
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DataLayerListenerServiceTest {
    @After fun tearDown() = stopKoin()

    @Test
    fun copiedPayloadIsProcessedAfterBufferReleaseAndStartup() = verifyQuickReplyEvents(deleteBeforeStartup = false)

    @Test
    fun listenerStartupRecoversRetainedSnapshotAndFailsClosedOnRevocationQueryFailure() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val preferences = app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val category = WatchSyncCategory.QuickReplies
        // Model a process stop after position persistence and before repository application.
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
        fun retained() = listOf(RetainedSnapshot(category, 5, "[\"recovered\"]", 12))
        val failed = Robolectric.buildService(DataLayerListenerService::class.java).create()
        try {
            failed.get().readRevocations = { error("unavailable") }
            failed.get().readSnapshots = { retained() }
            runCurrent()
            assertNull(replies.replies.value)
            failed.destroy()
            val restarted = Robolectric.buildService(DataLayerListenerService::class.java).create()
            try {
                restarted.get().readRevocations = { emptyList() }
                restarted.get().readSnapshots = { retained() }
                runCurrent()
                assertEquals(listOf("recovered"), replies.replies.value)
            } finally {
                restarted.destroy()
            }
            val delayed = CompletableDeferred<List<RetainedSnapshot>>()
            val clearing = Robolectric.buildService(DataLayerListenerService::class.java).create()
            try {
                clearing.get().readSnapshots = { delayed.await() }
                clearing.get().readRevocations = { emptyList() }
                clearing.get().sendAcknowledgment = { _, _ -> }
                val clear = Json.encodeToString(WatchSyncRevocation(category, 5)).encodeToByteArray()
                clearing
                    .get()
                    .onMessageReceived(
                        object : MessageEvent {
                            override fun getRequestId() = 2

                            override fun getPath() = WatchSyncPaths.VERSIONED_CLEAR

                            override fun getSourceNodeId() = "phone"

                            override fun getData() = clear
                        },
                    )
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
                delayed.complete(retained())
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
            } finally {
                clearing.destroy()
            }
        } finally {
            preferences.edit().clear().commit()
        }
    }

    @Test fun reconnectCleanupRejectsStaleQuickReplySnapshots() = verifyQuickReplyEvents(deleteBeforeStartup = true)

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
            controller.get().readSnapshots = { emptyList() }
            val buffer = TestEventBuffer.create()
            buffer.events = listOf(quickReplyEvent(buffer, category.versionedRevocationPath(4), 4, version = 4))
            controller.get().onDataChanged(buffer)
            runCurrent()
            assertEquals(emptyList(), replies.replies.value)
            controller.destroy()
            val restarted = Robolectric.buildService(DataLayerListenerService::class.java).create()
            try {
                restarted.get().readSnapshots = { emptyList() }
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
        fun payload(sequence: Long, text: String) = object : MessageEvent {
            override fun getRequestId() = 1

            override fun getPath() = WatchSyncPaths.VERSIONED_PAYLOAD

            override fun getSourceNodeId() = "phone"

            override fun getData() =
                Json.encodeToString(WatchSyncPayload(category, 5, "[\"$text\"]", sequence)).encodeToByteArray()
        }
        val first = Robolectric.buildService(DataLayerListenerService::class.java).create()
        try {
            first.get().readSnapshots = { emptyList() }
            first.get().readRevocations = { emptyList() }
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
                restarted.get().readSnapshots = { emptyList() }
                restarted.get().readRevocations = { emptyList() }
                restarted.get().onMessageReceived(payload(12, "conflict"))
                restarted.get().onMessageReceived(payload(11, "old"))
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
                restarted.get().onMessageReceived(payload(12, "new"))
                runCurrent()
                assertEquals(listOf("new"), replies.replies.value)
                restarted.get().readRevocations = { listOf(Triple(category, 5, "phone")) }
                restarted.get().sendAcknowledgment = { _, _ -> }
                restarted.get().onMessageReceived(payload(13, "revoked"))
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)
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
        service.readSnapshots = { emptyList() }
        val acknowledgments = mutableListOf<WatchSyncRevocation>()
        var attempts = 0
        var cleanupAttempts = 0
        val clearCategory = service.clearSynchronizedCategory
        service.clearSynchronizedCategory = {
            cleanupAttempts++
            if (cleanupAttempts == 1) error("cleanup failed")
            clearCategory(it)
        }
        service.readRevocations = { listOf(Triple(category, 4, "phone")) }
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
            service.readRevocations = { listOf(Triple(category, 4, "phone")) }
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
            assertEquals(listOf(WatchSyncRevocation(category, 4)), acknowledgments)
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
            val clear = Json.encodeToString(WatchSyncRevocation(category, 5)).encodeToByteArray()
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

    private fun verifyQuickReplyEvents(deleteBeforeStartup: Boolean) = runTest {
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
        val snapshot = quickReplyEvent(buffer, category.dataPath, timestamp = 10L)
        buffer.events =
            if (deleteBeforeStartup) {
                listOf(
                    snapshot,
                    quickReplyEvent(buffer, category.dataPath, timestamp = 10L, type = DataEvent.TYPE_DELETED),
                )
            } else {
                listOf(snapshot)
            }
        val controller = Robolectric.buildService(DataLayerListenerService::class.java).create()
        val service = controller.get()
        service.readSnapshots = { emptyList() }
        try {
            service.onDataChanged(buffer)
            assertEquals(1, buffer.releaseCount)
            runCurrent()
            assertNull(replies.replies.value)
            startup.initialize(WearOperatingMode.COMPANION, standaloneSupported = false)
            runCurrent()
            assertEquals(if (deleteBeforeStartup) emptyList() else listOf("Hello"), replies.replies.value)
            assertEquals(1, buffer.releaseCount)
            if (deleteBeforeStartup) {
                val reconnect = TestEventBuffer.create()
                reconnect.events =
                    listOf(
                        quickReplyEvent(reconnect, category.dataPath, timestamp = 15L),
                        quickReplyEvent(reconnect, category.revocationPath, timestamp = 20L),
                    )
                service.onDataChanged(reconnect)
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)

                val reenabled = TestEventBuffer.create()
                reenabled.events = listOf(quickReplyEvent(reenabled, category.dataPath, timestamp = 30L))
                service.onDataChanged(reenabled)
                runCurrent()
                assertEquals(listOf("Hello"), replies.replies.value)
            }
        } finally {
            controller.destroy()
        }
    }

    private fun quickReplyEvent(
        buffer: TestEventBuffer,
        path: String,
        timestamp: Long,
        type: Int = DataEvent.TYPE_CHANGED,
        version: Long? = null,
        sequence: Long? = null,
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
