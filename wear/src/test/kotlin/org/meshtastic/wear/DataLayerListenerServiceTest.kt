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
import android.net.Uri
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.DataItemAsset
import com.google.android.gms.wearable.DataMap
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import org.meshtastic.core.repository.WearOperatingMode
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

    @Test fun reconnectCleanupRejectsStaleQuickReplySnapshots() = verifyQuickReplyEvents(deleteBeforeStartup = true)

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
        val buffer = TestEventBuffer()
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
                val reconnect = TestEventBuffer()
                reconnect.events =
                    listOf(
                        quickReplyEvent(reconnect, category.dataPath, timestamp = 15L),
                        quickReplyEvent(reconnect, category.revocationPath, timestamp = 20L),
                    )
                service.onDataChanged(reconnect)
                runCurrent()
                assertEquals(emptyList(), replies.replies.value)

                val reenabled = TestEventBuffer()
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
    ): DataEvent = object : DataEvent {
        override fun getType(): Int = type

        override fun getDataItem(): DataItem = object : DataItem {
            override fun getUri(): Uri = Uri.parse("wear://phone$path")

            override fun getData(): ByteArray {
                check(buffer.releaseCount == 0 && type == DataEvent.TYPE_CHANGED)
                return DataMap()
                    .apply {
                        putLong(WatchSyncPaths.TIMESTAMP_KEY, timestamp)
                        if (path == WatchSyncPaths.QUICK_REPLIES) putString("quick_replies_json", "[\"Hello\"]")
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
        val buffer = TestEventBuffer()
        DataLayerListenerService().onDataChanged(buffer)
        assertEquals(1, buffer.releaseCount)
    }

    @Test
    fun processingExceptionStillReleasesBuffer() {
        val buffer =
            TestEventBuffer().apply {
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
