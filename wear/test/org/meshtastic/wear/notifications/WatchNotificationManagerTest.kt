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
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.setResourceReaderAndroidContext
import org.junit.After
import org.junit.Before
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
import org.meshtastic.wear.presentation.WearComposeTestRunner
import org.meshtastic.wear.presentation.WearableReplySender
import org.meshtastic.wear.presentation.model.WatchSendStatus
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

@RunWith(WearComposeTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class WatchNotificationManagerTest {
    private val application = RuntimeEnvironment.getApplication()
    private val notificationManager = checkNotNull(application.getSystemService(NotificationManager::class.java))
    private val notifications = WatchNotificationManager(application)

    @Before
    @OptIn(ExperimentalResourceApi::class)
    fun initializeComposeResources() {
        setResourceReaderAndroidContext(application)
    }

    @After fun tearDown() = stopKoin()

    @Test
    @Config(qualifiers = "en")
    fun localizedNotificationUpdatesTheExistingChannelAndPreservesItsSettings() = runTest {
        shadowOf(notificationManager).setNotificationsEnabled(true)
        val previousChannel =
            NotificationChannel("watch_messages", "Messages", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Old description"
                setSound(null, null)
                enableVibration(true)
                setShowBadge(false)
            }
        notificationManager.createNotificationChannel(previousChannel)
        RuntimeEnvironment.setQualifiers("de")

        notifications.post(FIRST_CONTACT, "Sender", "Incoming message", 1L, emptyList())

        val channel = checkNotNull(notificationManager.getNotificationChannel("watch_messages"))
        assertEquals("Nachrichten", channel.name)
        assertEquals("Direct messages from the mesh", channel.description)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals(previousChannel.sound, channel.sound)
        assertEquals(previousChannel.shouldVibrate(), channel.shouldVibrate())
        assertEquals(previousChannel.canShowBadge(), channel.canShowBadge())
        assertEquals(1, notificationManager.notificationChannels.size)

        val posted = notificationManager.activeNotifications.single().notification
        assertEquals(channel.id, posted.channelId)
        val action = posted.actions.single()
        assertEquals("Antworten", action.title)
        assertEquals("Antworten", action.remoteInputs.single().label)
        val style = checkNotNull(NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(posted))
        assertEquals("Du", style.user.name)
    }

    @Test
    @Config(qualifiers = "en")
    fun replyFailureCreatesTheChannelWithDefaultLabels() = runTest {
        shadowOf(notificationManager).setNotificationsEnabled(true)

        notifications.replyFailed(FIRST_CONTACT, "failed-reply", "Reply failed", "Retry")

        val channel = checkNotNull(notificationManager.getNotificationChannel("watch_messages"))
        assertEquals("Messages", channel.name)
        assertEquals("Direct messages from the mesh", channel.description)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
    }

    @Test
    fun replyTextReachesTheServiceForEachConversation() = runTest {
        val client = RecordingDataLayerClient()
        startReplyServiceDependencies(client, WearableMessageRepository(), backgroundScope)
        val posted = postConversations()
        val firstAction = posted.getValue(FIRST_CONTACT).actions.single()
        val secondAction = posted.getValue(SECOND_CONTACT).actions.single()
        assertNotEquals(firstAction.actionIntent, secondAction.actionIntent)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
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
                assertEquals(
                    ComponentName(application, WatchReplyService::class.java),
                    delivered.component,
                )
                service.get().onStartCommand(delivered, 0, index + 1)
                runCurrent()
            }
        } finally {
            service.destroy()
        }

        assertEquals(
            listOf(
                WearableReply(FIRST_CONTACT, 0, "First reply"),
                WearableReply(SECOND_CONTACT, 0, "Second reply"),
            ),
            client.replies,
        )
        assertEquals(
            setOf(FIRST_CONTACT, SECOND_CONTACT),
            notificationManager.activeNotifications.map { it.tag }.toSet(),
        )
    }

    @Test
    fun repeatedFailureUpdatesOnlyItsOwnRetryCard() = runTest {
        postConversations()
        notifications.replyFailed(FIRST_CONTACT, "first-reply", "Reply refused", "Retry")
        notifications.replyFailed(FIRST_CONTACT, "second-reply", "Another reply refused", "Retry")
        notifications.replyFailed(FIRST_CONTACT, "first-reply", "Reply still refused", "Retry")

        val failures =
            notificationManager.activeNotifications.filter {
                it.notification.category != Notification.CATEGORY_MESSAGE
            }
        assertEquals(
            setOf("Reply still refused", "Another reply refused"),
            failures.map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) }.toSet(),
        )
        assertEquals(2, failures.size)
        assertNotEquals(
            failures.first().notification.actions.single().actionIntent,
            failures.last().notification.actions.single().actionIntent,
        )
    }

    @Test
    fun acceptedRetryClearsItsOwnFailureAndKeepsNewMessages() = runTest {
        val client = RecordingDataLayerClient()
        val repository = WearableMessageRepository()
        startReplyServiceDependencies(client, repository, backgroundScope)
        postConversations()
        val sender = WearableReplySender(repository, client)
        client.result = WearableSendResult.REFUSED
        val failed = sender.send(FIRST_CONTACT, "First reply")
        assertEquals(WatchSendStatus.REFUSED, failed.status)
        notifications.replyFailed(FIRST_CONTACT, failed.id, "Reply refused", "Retry")
        notifications.post(FIRST_CONTACT, "First sender", "New incoming message", 3L, emptyList())

        val active = notificationManager.activeNotifications.toList()
        val failedCard = active.single {
            it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == "Reply refused"
        }
        val retry = failedCard.notification.actions.single().actionIntent
        client.result = WearableSendResult.ACCEPTED
        val service = Robolectric.buildService(WatchReplyService::class.java).create()
        try {
            repeat(2) { attempt ->
                retry.send()
                service.get().onStartCommand(shadowOf(application).nextStartedService, 0, attempt + 1)
                runCurrent()
            }
        } finally {
            service.destroy()
        }

        assertEquals(listOf(failed.id, failed.id), client.requests.map { it.id })
        assertEquals(WatchSendStatus.ACCEPTED, repository.sendStatuses.value[failed.id])
        val remaining = notificationManager.activeNotifications.associate { it.tag to it.notification }
        assertEquals(setOf(FIRST_CONTACT, SECOND_CONTACT), remaining.keys)
        assertEquals(
            "New incoming message",
            remaining.getValue(FIRST_CONTACT).extras.getCharSequence(Notification.EXTRA_TEXT),
        )
    }

    @Test
    fun notificationTapsOpenTheirOwnConversationWithImmutableIntents() = runTest {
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

    private suspend fun postConversations(): Map<String, Notification> {
        // The two valid node IDs deliberately collide under String.hashCode().
        assertEquals(FIRST_CONTACT.hashCode(), SECOND_CONTACT.hashCode())
        shadowOf(notificationManager).setNotificationsEnabled(true)
        notifications.post(FIRST_CONTACT, "First sender", "Incoming message", 1L, emptyList())
        notifications.post(SECOND_CONTACT, "Second sender", "Incoming message", 2L, emptyList())
        return notificationManager.activeNotifications.associate {
            checkNotNull(it.tag) to it.notification
        }
    }

    private fun startReplyServiceDependencies(
        client: WearDataLayerClient,
        repository: WearableMessageRepository,
        scope: CoroutineScope,
    ) {
        startKoin {
            modules(
                module {
                    single { client }
                    single { repository }
                    single<ApplicationCoroutineScope> {
                        object : ApplicationCoroutineScope {
                            override val coroutineContext = scope.coroutineContext
                        }
                    }
                },
            )
        }
    }

    private class RecordingDataLayerClient : WearDataLayerClient {
        override val syncState = MutableStateFlow<WearCompanionSyncState>(WearCompanionSyncState.PhoneUnavailable)
        val requests = mutableListOf<WearableSendRequest>()
        val replies: List<WearableReply>
            get() = requests.map { it.reply }

        var result = WearableSendResult.ACCEPTED

        override suspend fun synchronize() = error("Unexpected synchronization")

        override suspend fun findReplyPhone(): String = "phone"

        override suspend fun sendReply(nodeId: String, request: WearableSendRequest): WearableSendReceipt {
            requests += request
            return WearableSendReceipt(
                request.id,
                result,
                123L.takeIf { result == WearableSendResult.ACCEPTED },
            )
        }

        override suspend fun sendOpenOnPhone(path: String, payload: ByteArray): Boolean = false
    }

    private companion object {
        const val FIRST_CONTACT = "!0122c370"
        const val SECOND_CONTACT = "!83e640ce"
    }
}
