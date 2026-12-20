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

package org.meshtastic.wear.notifications

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.model.WearableReply
import org.meshtastic.core.model.WearableSendReceipt
import org.meshtastic.core.model.WearableSendRequest
import org.meshtastic.core.model.WearableSendResult
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.data.WearDataLayerClient
import org.meshtastic.wear.presentation.MainActivity
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class WatchNotificationManagerTest {
    private val application = RuntimeEnvironment.getApplication()
    private val notificationManager = checkNotNull(application.getSystemService(NotificationManager::class.java))
    private val notifications = WatchNotificationManager(application)

    @After fun tearDown() = stopKoin()

    @Test
    fun replyTextReachesTheServiceForEachConversation() = runTest {
        val client = RecordingDataLayerClient()
        startKoin {
            modules(
                module {
                    single<WearDataLayerClient> { client }
                    single { WearableMessageRepository() }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = backgroundScope.coroutineContext
                        }
                    }
                },
            )
        }
        val posted = postConversations()
        val firstAction = posted.getValue(FIRST_CONTACT).actions.single()
        val secondAction = posted.getValue(SECOND_CONTACT).actions.single()
        assertNotEquals(firstAction.actionIntent, secondAction.actionIntent)
        val flags =
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        val service = Robolectric.buildService(WatchReplyService::class.java).create()
        try {
            listOf(firstAction to "First reply", secondAction to "Second reply").forEachIndexed {
                    index,
                    (action, text),
                ->
                val replyIntent = checkNotNull(action.actionIntent)
                val remoteInputs = checkNotNull(action.remoteInputs)
                assertEquals(flags, shadowOf(replyIntent).flags)
                val resultKey = remoteInputs.single().resultKey
                assertEquals(KEY_REPLY, resultKey)

                val fillIn = Intent()
                val results = Bundle().apply { putCharSequence(resultKey, text) }
                RemoteInput.addResultsToIntent(remoteInputs, fillIn, results)
                replyIntent.send(application, 0, fillIn)

                val delivered = shadowOf(application).nextStartedService
                assertEquals(ComponentName(application, WatchReplyService::class.java), delivered.component)
                service.get().onStartCommand(delivered, 0, index + 1)
                runCurrent()
            }
        } finally {
            service.destroy()
        }

        assertEquals(
            listOf(WearableReply(FIRST_CONTACT, 0, "First reply"), WearableReply(SECOND_CONTACT, 0, "Second reply")),
            client.replies,
        )
        assertEquals(0, notificationManager.activeNotifications.size)
    }

    @Test
    fun notificationTapsOpenTheirOwnConversationWithImmutableIntents() {
        val posted = postConversations()
        val first = checkNotNull(posted.getValue(FIRST_CONTACT).contentIntent)
        val second = checkNotNull(posted.getValue(SECOND_CONTACT).contentIntent)
        assertNotEquals(first, second)
        listOf(FIRST_CONTACT to first, SECOND_CONTACT to second).forEach { (contactKey, contentIntent) ->
            assertEquals(
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                shadowOf(contentIntent).flags,
            )
            contentIntent.send(application, 0, Intent())
            val delivered = shadowOf(application).nextStartedActivity
            assertEquals(ComponentName(application, MainActivity::class.java), delivered.component)
            assertEquals(contactKey, delivered.getStringExtra(EXTRA_CONTACT_KEY))
        }
    }

    private fun postConversations(): Map<String, Notification> {
        // The two valid node IDs deliberately collide under String.hashCode().
        assertEquals(FIRST_CONTACT.hashCode(), SECOND_CONTACT.hashCode())
        shadowOf(notificationManager).setNotificationsEnabled(true)
        notifications.post(FIRST_CONTACT, "First sender", "Incoming message", 1L, emptyList())
        notifications.post(SECOND_CONTACT, "Second sender", "Incoming message", 2L, emptyList())
        return notificationManager.activeNotifications.associate { checkNotNull(it.tag) to it.notification }
    }

    private class RecordingDataLayerClient : WearDataLayerClient {
        override val syncState = MutableStateFlow<WearCompanionSyncState>(WearCompanionSyncState.PhoneUnavailable)
        val replies = mutableListOf<WearableReply>()

        override suspend fun synchronize() = error("Unexpected synchronization")

        override suspend fun findReplyPhone(): String = "phone"

        override suspend fun sendReply(nodeId: String, request: WearableSendRequest): WearableSendReceipt {
            replies += request.reply
            return WearableSendReceipt(request.id, WearableSendResult.ACCEPTED)
        }

        override suspend fun sendCommand(path: String, payload: ByteArray?): Boolean = false
    }

    private companion object {
        const val FIRST_CONTACT = "!0122c370"
        const val SECOND_CONTACT = "!83e640ce"
    }
}
