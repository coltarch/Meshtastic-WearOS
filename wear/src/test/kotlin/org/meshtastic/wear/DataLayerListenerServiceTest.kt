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
import org.meshtastic.core.repository.WearOperatingMode
import org.meshtastic.wear.di.WearStartupState
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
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
    @After fun tearDown() = stopKoin()

    @Test
    fun copiedPayloadIsProcessedAfterBufferReleaseAndStartup() = runTest {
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
        val buffer = TestEventBuffer()
        val item =
            object : DataItem {
                override fun getUri(): Uri = Uri.parse("wear://phone/quick_replies")

                override fun getData(): ByteArray {
                    check(!buffer.isClosed) { "Data accessed after release" }
                    return DataMap().apply { putString("quick_replies_json", "[\"Hello\"]") }.toByteArray()
                }

                override fun getAssets(): MutableMap<String, DataItemAsset> = mutableMapOf()

                override fun setData(data: ByteArray?): DataItem = error("Not used")

                override fun freeze(): DataItem = this

                override fun isDataValid(): Boolean = !buffer.isClosed
            }
        buffer.events =
            listOf(
                object : DataEvent {
                    override fun getType(): Int = DataEvent.TYPE_CHANGED

                    override fun getDataItem(): DataItem = item

                    override fun freeze(): DataEvent = this

                    override fun isDataValid(): Boolean = !buffer.isClosed
                },
            )
        val controller = Robolectric.buildService(DataLayerListenerService::class.java).create()
        val service = controller.get()
        try {
            service.onDataChanged(buffer)
            assertTrue(buffer.isClosed)
            runCurrent()
            assertNull(replies.replies.value)
            startup.initialize(WearOperatingMode.COMPANION, standaloneSupported = false)
            runCurrent()
            assertEquals(listOf("Hello"), replies.replies.value)
            assertEquals(1, buffer.releaseCount)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun emptyBufferIsReleased() {
        val buffer = TestEventBuffer()
        DataLayerListenerService().onDataChanged(buffer)
        assertTrue(buffer.isClosed)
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
        assertTrue(buffer.isClosed)
        assertEquals(1, buffer.releaseCount)
    }
}
