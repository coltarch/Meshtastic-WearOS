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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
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
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncCompletion
import org.meshtastic.core.model.WatchSyncConfirmation
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.model.WatchSyncPublication
import org.meshtastic.core.model.WatchSyncRevocation
import org.meshtastic.core.model.WearableMessage
import org.meshtastic.core.model.WearableNode
import org.meshtastic.core.prefs.di.createWatchDataStore
import org.meshtastic.core.prefs.watch.WatchPrefsImpl
import org.meshtastic.core.repository.WatchPrefs
import org.meshtastic.core.repository.WearOperatingMode
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.data.WearCompanionSyncStateHolder
import org.meshtastic.wear.di.WearStartupState
import org.meshtastic.wear.notifications.WatchMessageDelivery
import org.meshtastic.wear.notifications.WatchNotificationManager
import org.meshtastic.wear.presentation.NodeConnectivity
import org.meshtastic.wear.presentation.WearComposeTestRunner
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
import org.meshtastic.wear.presentation.model.WearableRadioStatusRepository
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

@RunWith(WearComposeTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DataLayerListenerServiceTest {
    @Before
    @OptIn(ExperimentalResourceApi::class)
    fun initializeComposeResources() {
        setResourceReaderAndroidContext(ApplicationProvider.getApplicationContext<Application>())
    }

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
        val messages = startMessageGraph()
        val category = WatchSyncCategory.RecentMessages
        val history = incomingMessage(2, "history", 100)
        val fresh = history.copy(uuid = 3, text = "arrived while listener was down")
        val backfill = history.copy(uuid = 1, text = "older history", timestamp = 99)
        val first = messageListener()
        try {
            first.get().onMessageReceived(messageSnapshot(10, history))
            runCurrent()
            assertEquals(listOf(history), messages.syncedMessages.value)
            assertEquals(emptyList(), notifications.previews())
        } finally {
            first.destroy()
        }

        val restarted = messageListener()
        try {
            val delivery = messageSnapshot(12, backfill, fresh, history, fresh)
            restarted.get().onMessageReceived(delivery)
            runCurrent()
            assertEquals(listOf(fresh.text), notifications.previews())
            notifications.cancelAll()

            restarted.get().onMessageReceived(delivery)
            restarted
                .get()
                .onMessageReceived(messageSnapshot(11, history.copy(uuid = 4, text = "stale", timestamp = 101)))
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
            assertTrue(messages.syncedMessages.value.any { it.uuid == fresh.uuid })

            val next = history.copy(uuid = 5, text = "next", timestamp = 101)
            val outgoing = next.copy(uuid = 6, text = "outgoing", isMe = true)
            val broadcast = next.copy(uuid = 7, text = "broadcast", address = null)
            restarted.get().onMessageReceived(messageSnapshot(13, history, fresh, outgoing, next, broadcast))
            runCurrent()
            assertEquals(listOf(next.text), notifications.previews())

            restarted.get().onMessageReceived(messageClear())
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
            assertEquals(emptyList(), messages.syncedMessages.value)
            restarted.get().confirmPermissions = { grant(category, 6) }
            restarted.get().onMessageReceived(messageSnapshot(14, history, next, version = 6))
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
        } finally {
            restarted.destroy()
        }
    }

    @Test
    fun sameDatabaseAfterPhoneRestartNotifiesNewRowOnce() = runTest {
        val notifications =
            requireNotNull(
                ApplicationProvider.getApplicationContext<Context>().getSystemService(NotificationManager::class.java),
            )
        startMessageGraph()
        val history = incomingMessage(2, "history", 100)
        val first = messageListener()
        first.get().onMessageReceived(messageSnapshot(10, history, namespace = "same-database"))
        runCurrent()
        first.destroy()

        val restarted = messageListener()
        try {
            val fresh = incomingMessage(3, "arrived while phone restarted", 90)
            val delivery = messageSnapshot(11, fresh, history, namespace = "same-database")
            restarted.get().onMessageReceived(delivery)
            runCurrent()
            assertEquals(listOf(fresh.text), notifications.previews())
            notifications.cancelAll()
            restarted.get().onMessageReceived(delivery)
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
        } finally {
            restarted.destroy()
        }
    }

    @Test
    fun firstSnapshotAfterMergeAlertsOnlyRowsAfterTheMergeFence() = runTest {
        val notifications =
            requireNotNull(
                ApplicationProvider.getApplicationContext<Context>().getSystemService(NotificationManager::class.java),
            )
        startMessageGraph()
        val listener = messageListener()
        try {
            val history = incomingMessage(2, "old history", 100)
            listener.get().onMessageReceived(messageSnapshot(10, history, namespace = "10/20/2"))
            runCurrent()
            val imported = incomingMessage(4, "imported history", 101)
            val fresh = incomingMessage(5, "arrived after merge", 90)
            val delivery = messageSnapshot(11, fresh, imported, history, namespace = "10/20/4/4")
            listener.get().onMessageReceived(delivery)
            runCurrent()
            assertEquals(listOf(fresh.text), notifications.previews())
            notifications.cancelAll()
            listener.get().onMessageReceived(delivery)
            runCurrent()
            assertEquals(emptyList(), notifications.previews())

            // A different database is still a silent baseline even if it carries a merge fence.
            listener.get().onMessageReceived(messageSnapshot(12, fresh.copy(uuid = 50), namespace = "30/40/4/4"))
            runCurrent()
            assertEquals(emptyList(), notifications.previews())

            listener.get().confirmPermissions = { grant(WatchSyncCategory.RecentMessages, 6) }
            listener
                .get()
                .onMessageReceived(messageSnapshot(13, fresh.copy(uuid = 51), version = 6, namespace = "30/40/6/50"))
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun rowOrderSurvivesClockRollbackAndTimestampEdits() = runTest {
        val notifications =
            requireNotNull(
                ApplicationProvider.getApplicationContext<Context>().getSystemService(NotificationManager::class.java),
            )
        startMessageGraph()
        val listener = messageListener()
        try {
            val history = incomingMessage(2, "history", 100)
            listener.get().onDataChanged(messageDataItem(10, "first-db", history))
            runCurrent()
            assertEquals(emptyList(), notifications.previews())

            val newRow = incomingMessage(3, "new row after clock rollback", 90)
            val editedHistory = history.copy(timestamp = 110)
            listener.get().onMessageReceived(messageSnapshot(11, newRow, editedHistory, namespace = "first-db"))
            runCurrent()
            assertEquals(listOf(newRow.text), notifications.previews())
            notifications.cancelAll()
            listener.get().onDataChanged(messageDataItem(11, "first-db", newRow, editedHistory))
            runCurrent()
            assertEquals(emptyList(), notifications.previews())

            listener.get().onMessageReceived(messageSnapshot(12, history.copy(uuid = 40), namespace = "other-db"))
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
            val next = newRow.copy(uuid = 41, timestamp = 80)
            listener.get().onMessageReceived(messageSnapshot(13, next, namespace = "other-db"))
            runCurrent()
            assertEquals(listOf(next.text), notifications.previews())
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun equalSequenceWithDifferentNamespaceCannotResetMessageBaseline() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        startMessageGraph()
        val listener = messageListener()
        try {
            val history = incomingMessage(2, "history", 100)
            listener.get().onMessageReceived(messageSnapshot(10, history, namespace = "first-db"))
            runCurrent()
            listener.get().onMessageReceived(messageSnapshot(10, history, namespace = "second-db"))
            runCurrent()
            assertEquals("first-db", watchPrivacyState(app).messageNotificationState()?.namespace)

            val row = incomingMessage(3, "new direct message", 90)
            listener.get().onMessageReceived(messageSnapshot(11, row, namespace = "first-db"))
            runCurrent()
            assertEquals(listOf(row.text), notifications.previews())
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun pendingAlertSurvivesMergeWithFreshPermission() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        startMessageGraph()
        val privacy = watchPrivacyState(app)
        val row = incomingMessage(5, "pending before merge", 100)
        assertTrue(privacy.bindsPhone("phone", "test-epoch"))
        val state = MessageNotificationState("10/20/2", MessageNotificationCursor(0, 5), setOf(5))
        assertTrue(privacy.acceptSnapshot(WatchSyncCategory.RecentMessages, 5, 12, messageState = state))
        val listener = messageListener()
        try {
            listener.get().onMessageReceived(messageSnapshot(13, row, namespace = "10/20/4/8"))
            runCurrent()
            assertEquals(listOf(row.text), notifications.previews())
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun mergeCommitsMatchingReceiptBeforeRetryingUnpostedRows() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val privacy = watchPrivacyState(app)
        val posted = incomingMessage(5, "posted before merge", 100)
        val unposted = incomingMessage(6, "still waiting", 101)
        val beforeMerge = "10/20/2"
        val afterMerge = "10/20/4/8"
        startMessageGraph()
        assertTrue(privacy.bindsPhone("phone", "test-epoch"))
        val state = MessageNotificationState(beforeMerge, MessageNotificationCursor(0, 6), setOf(5, 6))
        assertTrue(privacy.acceptSnapshot(WatchSyncCategory.RecentMessages, 5, 12, messageState = state))
        // Android posted one row before the listener could record its completion.
        val delivery = WatchMessageDelivery(privacy.messageNotificationScope(beforeMerge), setOf(posted.uuid))
        WatchNotificationManager(app)
            .post(
                posted.contactKey,
                posted.senderName,
                posted.text,
                posted.timestamp,
                emptyList(),
                delivery,
            )
        val merged = messageSnapshot(13, unposted, posted, namespace = afterMerge)
        val listener = messageListener()
        try {
            listener.get().postNotification = {
                throw IllegalStateException("interrupted before posting")
            }
            listener.get().onMessageReceived(merged)
            runCurrent()
            assertEquals(afterMerge, privacy.messageNotificationState()?.namespace)
            assertEquals(setOf(unposted.uuid), privacy.messageNotificationState()?.pendingIds)
            assertEquals(listOf(posted.text), notifications.previews())
        } finally {
            listener.destroy()
        }

        val restarted = messageListener()
        try {
            restarted.get().onMessageReceived(merged)
            runCurrent()
            assertEquals(listOf(unposted.text), notifications.previews())
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
        } finally {
            restarted.destroy()
        }
    }

    @Test
    fun failedNewPostRetriesWithAlertOverOlderConversationNotification() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        startMessageGraph()
        val privacy = watchPrivacyState(app)
        val old = incomingMessage(4, "older notification", 100)
        val fresh = incomingMessage(5, "new message", 101)
        val listener = messageListener()
        try {
            listener.get().onMessageReceived(messageSnapshot(10, old, namespace = "test-db"))
            runCurrent()
            val delivery = WatchMessageDelivery(privacy.messageNotificationScope("test-db"), setOf(old.uuid))
            WatchNotificationManager(app)
                .post(old.contactKey, old.senderName, old.text, old.timestamp, emptyList(), delivery)

            listener.get().postNotification = { throw IllegalStateException("simulated posting failure") }
            val next = messageSnapshot(11, fresh, old, namespace = "test-db")
            listener.get().onMessageReceived(next)
            runCurrent()
            assertEquals(setOf(fresh.uuid), privacy.messageNotificationState()?.pendingIds)
            assertEquals(listOf(old.text), notifications.previews())

            listener.get().postNotification = { it() }
            listener.get().onMessageReceived(next)
            runCurrent()
            assertEquals(listOf(fresh.text), notifications.previews())
            val flags = notifications.activeNotifications.single().notification.flags
            assertFalse(flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun committedPendingAlertWaitsForFreshPermissionThenRetries() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val messages = startMessageGraph()
        val privacy = watchPrivacyState(app)
        val row = incomingMessage(5, "pending direct message", 100)
        // Simulate stopping immediately after the snapshot and notification intent were committed.
        savePendingMessage(privacy, row, sequence = 12)
        val listener = messageListener()
        try {
            listener.get().confirmPermissions = { null }
            val replay = messageSnapshot(12, row, namespace = "test-db")
            listener.get().onMessageReceived(replay)
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
            assertEquals(emptyList(), messages.syncedMessages.value)
            assertEquals(setOf(row.uuid), privacy.messageNotificationState()?.pendingIds)

            listener.get().confirmPermissions = { grant(WatchSyncCategory.RecentMessages, 5) }
            listener.get().onMessageReceived(replay)
            runCurrent()
            assertEquals(listOf(row.text), notifications.previews())
            val flags = notifications.activeNotifications.single().notification.flags
            assertFalse(flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
            notifications.cancelAll()
            listener.get().onMessageReceived(replay)
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun startupRecordsAnActiveDeliveryBeforeClearingItsPreview() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val privacy = watchPrivacyState(app)
        val row = incomingMessage(5, "already posted", 100)
        savePendingMessage(privacy, row, sequence = 12)
        val manager = WatchNotificationManager(app)
        val delivery = WatchMessageDelivery(privacy.messageNotificationScope("test-db"), setOf(row.uuid))
        manager.post(row.contactKey, row.senderName, "older preview", row.timestamp, emptyList())
        manager.post(row.contactKey, row.senderName, row.text, row.timestamp, emptyList(), delivery)
        assertEquals(listOf(row.text), notifications.previews())

        // Simulate a stop after Android posted, followed by the app's preview cleanup on startup.
        clearStartupMessagePreviews(app)
        assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
        assertEquals(emptyList(), notifications.previews())
        val messages = startMessageGraph()
        val listener = messageListener()
        try {
            listener.get().onMessageReceived(messageSnapshot(12, row, namespace = "test-db"))
            runCurrent()
            assertEquals(listOf(row), messages.syncedMessages.value)
            assertEquals(emptyList(), notifications.previews())
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun activeReceiptCompletesPostedRetryWithoutPostingAgain() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val privacy = watchPrivacyState(app)
        val row = incomingMessage(5, "already posted", 100)
        startMessageGraph()
        savePendingMessage(privacy, row, sequence = 12)
        val delivery = WatchMessageDelivery(privacy.messageNotificationScope("test-db"), setOf(row.uuid))
        WatchNotificationManager(app)
            .post(row.contactKey, row.senderName, row.text, row.timestamp, emptyList(), delivery)
        val listener = messageListener()
        try {
            var attempts = 0
            listener.get().postNotification = {
                attempts++
                it()
            }
            listener.get().onMessageReceived(messageSnapshot(13, row, namespace = "test-db"))
            runCurrent()
            assertEquals(0, attempts)
            assertEquals(listOf(row.text), notifications.previews())
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun disabledNotificationsKeepAnUnpostedRowPending() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val privacy = watchPrivacyState(app)
        val row = incomingMessage(5, "pending until enabled", 100)
        startMessageGraph()
        savePendingMessage(privacy, row, sequence = 12)
        val listener = messageListener()
        try {
            shadowOf(notifications).setNotificationsEnabled(false)
            val snapshot = messageSnapshot(13, row, namespace = "test-db")
            listener.get().onMessageReceived(snapshot)
            runCurrent()
            assertEquals(emptyList(), notifications.previews())
            assertEquals(setOf(row.uuid), privacy.messageNotificationState()?.pendingIds)

            shadowOf(notifications).setNotificationsEnabled(true)
            listener.get().onMessageReceived(snapshot)
            runCurrent()
            assertEquals(listOf(row.text), notifications.previews())
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
        } finally {
            shadowOf(notifications).setNotificationsEnabled(true)
            listener.destroy()
        }
    }

    @Test
    fun mixedPostedAndUnconfirmedRowsOnlyPostTheUnconfirmedRows() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val privacy = watchPrivacyState(app)
        val posted = incomingMessage(5, "already posted", 100)
        val pending = incomingMessage(6, "not yet posted", 101)
        startMessageGraph()
        assertTrue(privacy.bindsPhone("phone", "test-epoch"))
        val state = MessageNotificationState("test-db", MessageNotificationCursor(0, 6), setOf(5, 6))
        assertTrue(privacy.acceptSnapshot(WatchSyncCategory.RecentMessages, 5, 12, messageState = state))
        val delivery = WatchMessageDelivery(privacy.messageNotificationScope("test-db"), setOf(posted.uuid))
        WatchNotificationManager(app)
            .post(posted.contactKey, posted.senderName, posted.text, posted.timestamp, emptyList(), delivery)
        val listener = messageListener()
        try {
            listener.get().onMessageReceived(messageSnapshot(13, pending, posted, namespace = "test-db"))
            runCurrent()
            assertEquals(listOf(pending.text), notifications.previews())
            val flags = notifications.activeNotifications.single().notification.flags
            assertFalse(flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun pendingAlertCanNotifyAgainIfItsPreviewWasDismissedBeforeCompletion() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val privacy = watchPrivacyState(app)
        val row = incomingMessage(5, "dismissed before completion", 100)
        savePendingMessage(privacy, row, sequence = 12)
        val manager = WatchNotificationManager(app)
        val delivery = WatchMessageDelivery(privacy.messageNotificationScope("test-db"), setOf(row.uuid))
        manager.post(row.contactKey, row.senderName, row.text, row.timestamp, emptyList(), delivery)
        manager.cancel(row.contactKey)

        clearStartupMessagePreviews(app)
        assertEquals(setOf(row.uuid), privacy.messageNotificationState()?.pendingIds)
        startMessageGraph()
        val listener = messageListener()
        try {
            listener.get().onMessageReceived(messageSnapshot(13, row, namespace = "test-db"))
            runCurrent()
            assertEquals(listOf(row.text), notifications.previews())
            val flags = notifications.activeNotifications.single().notification.flags
            assertFalse(flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun pendingAlertOutsideTheConfirmedWindowIsDiscarded() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val privacy = watchPrivacyState(app)
        val row = incomingMessage(5, "outside the recent window", 100)
        savePendingMessage(privacy, row, sequence = 12)
        val messages = startMessageGraph()
        val listener = messageListener()
        try {
            val newerRow = incomingMessage(6, "outgoing", 90).copy(isMe = true)
            listener.get().onMessageReceived(messageSnapshot(13, newerRow, namespace = "test-db"))
            runCurrent()
            assertEquals(emptySet(), privacy.messageNotificationState()?.pendingIds)
            assertEquals(emptyList(), notifications.previews())

            listener.get().onMessageReceived(messageSnapshot(14, newerRow, row, namespace = "test-db"))
            runCurrent()
            assertEquals(setOf(newerRow.uuid, row.uuid), messages.syncedMessages.value.map { it.uuid }.toSet())
            assertEquals(emptyList(), notifications.previews())
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun olderPhoneWithoutRowNamespaceUsesTimestampFallback() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val messages = startMessageGraph()
        val listener = messageListener()
        try {
            val history = incomingMessage(2, "history", 100)
            listener.get().onMessageReceived(messageSnapshot(10, history))
            runCurrent()
            val rollback = incomingMessage(3, "received after clock rollback", 90)
            listener.get().onMessageReceived(messageSnapshot(11, rollback, history))
            runCurrent()
            assertTrue(rollback in messages.syncedMessages.value)
            assertEquals(emptyList(), notifications.previews())

            val next = incomingMessage(4, "received after the clock caught up", 101)
            listener.get().onMessageReceived(messageSnapshot(12, next, rollback, history))
            runCurrent()
            assertEquals(listOf(next.text), notifications.previews())
        } finally {
            listener.destroy()
        }
    }

    @Test
    fun messageRevocationDiscardsAnAlertWaitingForConfirmation() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val notifications = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val privacy = watchPrivacyState(app)
        val row = incomingMessage(5, "pending private message", 100)
        savePendingMessage(privacy, row, sequence = 12)
        val messages = startMessageGraph()
        val listener = messageListener()
        val confirmation = CompletableDeferred<WatchSyncConfirmation>()
        try {
            listener.get().confirmPermissions = { confirmation.await() }
            listener.get().onMessageReceived(messageSnapshot(12, row, namespace = "test-db"))
            runCurrent()
            listener.get().onMessageReceived(messageClear())
            runCurrent()
            confirmation.complete(grant(WatchSyncCategory.RecentMessages, 5))
            runCurrent()
            assertEquals(emptyList(), messages.syncedMessages.value)
            assertEquals(emptyList(), notifications.previews())
            assertNull(privacy.messageNotificationState())
        } finally {
            listener.destroy()
        }
    }

    private fun TestScope.startMessageGraph(): WearableMessageRepository {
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
        return messages
    }

    private fun messageListener() = Robolectric.buildService(DataLayerListenerService::class.java).create().apply {
        get().readRevocations = { emptyList() }
        get().confirmPermissions = { grant(WatchSyncCategory.RecentMessages, 5) }
        get().sendAcknowledgment = { _, _ -> }
    }

    private fun messageSnapshot(
        sequence: Long,
        vararg rows: WearableMessage,
        version: Long = 5,
        namespace: String? = null,
    ) = event(
        WatchSyncPaths.VERSIONED_PAYLOAD,
        WatchSyncPayload(
            WatchSyncCategory.RecentMessages,
            version,
            Json.encodeToString(rows.toList()),
            sequence,
            "test-epoch",
            messageRowNamespace = namespace,
        ),
    )

    private fun messageClear() = event(
        WatchSyncPaths.VERSIONED_CLEAR,
        WatchSyncRevocation(WatchSyncCategory.RecentMessages, 5, "test-epoch"),
    )

    private fun messageDataItem(sequence: Long, namespace: String, vararg rows: WearableMessage): TestEventBuffer =
        TestEventBuffer.create().apply {
            val path = WatchSyncCategory.RecentMessages.snapshotPath(5)
            events =
                listOf(
                    dataEvent(this, path, DataEvent.TYPE_CHANGED) {
                        putLong(WatchSyncPaths.PRIVACY_VERSION_KEY, 5)
                        putLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY, sequence)
                        putString(WatchSyncPaths.PHONE_EPOCH_KEY, "test-epoch")
                        putString(WatchSyncPaths.MESSAGE_ROW_NAMESPACE_KEY, namespace)
                        putString("messages_json", Json.encodeToString(rows.toList()))
                    },
                )
        }

    private fun savePendingMessage(privacy: WatchPrivacyState, row: WearableMessage, sequence: Long) {
        assertTrue(privacy.bindsPhone("phone", "test-epoch"))
        val state = MessageNotificationState("test-db", notificationCursor(row, "test-db"), setOf(row.uuid))
        assertTrue(privacy.acceptSnapshot(WatchSyncCategory.RecentMessages, 5, sequence, messageState = state))
    }

    private fun incomingMessage(id: Long, text: String, timestamp: Long) =
        WearableMessage(id, "0!abc", "Sender", "SE", text, false, timestamp, address = "!abc")

    private fun NotificationManager.previews() = activeNotifications.map {
        it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
    }

    @Test
    fun legacyUpgradeRequiresConfirmationAndKeepsRevocationsScopedToTheInstallation() = runTest {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val preferences = app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        val category = WatchSyncCategory.QuickReplies
        val legacy = WatchPrivacyState(preferences)
        assertTrue(legacy.beginRevocation(category, 4))
        assertTrue(legacy.finishCleanup(category))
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
            val service = controller.get()
            val state = WatchPrivacyState(preferences)
            val legacyClears =
                listOf(
                    "phone" to WatchSyncRevocation(category, 4),
                    "other" to WatchSyncRevocation(category, 99),
                )
            service.readRevocations = { legacyClears }
            service.confirmPermissions = { grant(category, 0, "replacement") }
            service.sendAcknowledgment = { _, _ -> }
            val initial =
                event(
                    WatchSyncPaths.VERSIONED_PAYLOAD,
                    WatchSyncPayload(category, 0, "[\"new\"]", 1, "replacement"),
                )
            service.onMessageReceived(initial)
            runCurrent()
            assertNull(state.phoneSource())
            assertNull(replies.replies.value)
            assertEquals(4L, state.watermark(category))
            assertTrue(state.canReplacePhone("phone", "replacement"))

            // A real clear from the candidate can also precede confirmation.
            service.onMessageReceived(
                event(
                    WatchSyncPaths.VERSIONED_CLEAR,
                    WatchSyncRevocation(category, 98, "replacement"),
                    source = "other",
                ),
            )
            service.onMessageReceived(
                event(WatchSyncPaths.VERSIONED_CLEAR, WatchSyncRevocation(category, 0, "replacement")),
            )
            runCurrent()
            assertTrue(state.replacePhone("phone", "replacement") { replies.clear() })
            service.onMessageReceived(initial)
            runCurrent()
            assertEquals(emptyList(), replies.replies.value)
            assertEquals(0L, state.watermark(category))
            assertEquals(4L, preferences.getLong("QuickReplies.revoked", -1))

            service.confirmPermissions = { grant(category, 1, "replacement") }
            val retry =
                event(
                    WatchSyncPaths.VERSIONED_PAYLOAD,
                    WatchSyncPayload(category, 1, "[\"new\"]", 2, "replacement"),
                )
            service.onMessageReceived(retry)
            service.onMessageReceived(event(WatchSyncPaths.VERSIONED_CLEAR, WatchSyncRevocation(category, 80)))
            service.onMessageReceived(
                event(WatchSyncPaths.VERSIONED_PAYLOAD, WatchSyncPayload(category, 5, "[\"old\"]")),
            )
            service.onMessageReceived(
                event(
                    WatchSyncPaths.VERSIONED_PAYLOAD,
                    WatchSyncPayload(category, 1, "[\"foreign\"]", 99, "replacement"),
                    source = "other",
                ),
            )
            runCurrent()
            assertEquals(listOf("new"), replies.replies.value)
            assertEquals(0L, state.watermark(category))
        } finally {
            controller.destroy()
            preferences.edit().clear().commit()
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
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val clock =
            object : Clock {
                override fun now(): Instant = start + testScheduler.currentTime.milliseconds
            }
        val nodes = WearableNodeRepository(clock, testScheduler.timeSource)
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
        val node = WearableNode(1, "Node", "N", true, 90, 1f, start.toEpochMilliseconds())
        fun snapshot(sequence: Long, radioVersion: Long?, snapshotNode: WearableNode = node) = event(
            WatchSyncPaths.VERSIONED_PAYLOAD,
            WatchSyncPayload(
                nodeCategory,
                7,
                Json.encodeToString(listOf(snapshotNode)),
                sequence,
                "test-epoch",
                radioVersion,
            ),
        )
        val controller = Robolectric.buildService(DataLayerListenerService::class.java).create()
        try {
            val service = controller.get()
            fun radioGrant(version: Long) =
                grant(nodeCategory, 7).copy(enabledVersions = mapOf(nodeCategory to 7, radio to version))
            suspend fun assertRadioHidden(expected: WearableNode = node) {
                val received = nodes.syncedNodes.single()
                assertEquals(expected.copy(online = false, battery = null, snr = null, lastSeen = 0), received)
                assertEquals(NodeConnectivity.Unknown, nodes.nodesWithConnectivity.first().single().connectivity)
            }

            service.readRevocations = { emptyList() }
            service.sendAcknowledgment = { _, _ -> }
            service.confirmPermissions = { grant(nodeCategory, 7) }
            service.onMessageReceived(snapshot(1, 3))
            runCurrent()
            assertRadioHidden()

            service.confirmPermissions = { radioGrant(3) }
            // An older snapshot lacking a radio generation cannot authorize the node telemetry.
            service.onMessageReceived(snapshot(2, null))
            runCurrent()
            assertRadioHidden()
            service.onMessageReceived(snapshot(3, 3))
            runCurrent()
            val received = nodes.syncedNodes.single()
            assertEquals(node, received)
            assertEquals(NodeConnectivity.Online, nodes.nodesWithConnectivity.first().single().connectivity)

            val inFlightGrant = CompletableDeferred<WatchSyncConfirmation>()
            service.confirmPermissions = { inFlightGrant.await() }
            val updated = node.copy(name = "Updated node")
            service.onMessageReceived(snapshot(4, 3, updated))
            runCurrent()
            service.onMessageReceived(
                event(WatchSyncPaths.VERSIONED_CLEAR, WatchSyncRevocation(radio, 3, "test-epoch")),
            )
            runCurrent()
            assertRadioHidden()
            inFlightGrant.complete(radioGrant(3))
            runCurrent()
            assertRadioHidden(updated)

            service.confirmPermissions = { radioGrant(4) }
            service.onMessageReceived(snapshot(5, 3))
            runCurrent()
            assertRadioHidden()
            service.onMessageReceived(snapshot(6, 4))
            runCurrent()
            assertEquals(node, nodes.syncedNodes.single())
            service.onMessageReceived(snapshot(5, 3))
            runCurrent()
            assertEquals(node, nodes.syncedNodes.single())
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

    @Test
    fun startupRetriesWhenVersionedPublicationsArriveWithoutCompletion() = runTest {
        val category = WatchSyncCategory.QuickReplies
        val confirmation = grant(category, 5).copy(lastSequence = 10, connectivityEnabled = true)
        var attempts = 0
        var verified = false
        val recovery = backgroundScope.launch {
            WearRecoveryClient.recover(
                { "phone" },
                { confirmation },
                {
                    attempts++
                    WearRecoveryClient.applied(WatchSyncPayload(category, 5, "[]", 10L + attempts, "test-epoch"))
                    verified = attempts == 2
                },
                syncVerified = { verified },
            )
        }

        runCurrent()
        assertEquals(1, attempts)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(2, attempts)
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(recovery.isCompleted)
    }

    @Test
    fun completionBeforeDataWaitsForApplicationAndIgnoresDuplicateCopies() = withCompletionWatch {
        begin("request")
        completion("request", sequence = 5)
        runCurrent()
        assertPending()

        dataItem(sequence = 5)
        runCurrent()
        assertReady("Hello")

        live(sequence = 5, text = "Hello")
        completion("request", sequence = 5)
        runCurrent()
        assertEquals(1, timestamps.size)
    }

    @Test
    fun newerLiveSnapshotSatisfiesAnOlderPublicationInTheSameGeneration() = withCompletionWatch {
        begin("request")
        live(sequence = 6, text = "Newer")
        dataItem(sequence = 5)
        runCurrent()
        assertEquals(listOf("Newer"), replies.replies.value)
        assertPending()

        completion("request", sequence = 5)
        runCurrent()
        assertReady("Newer")
    }

    @Test
    fun permissionFailureOnBothCopiesCannotCompleteAndRetryCanRecover() = verifyRejectedCopies(dataItemFirst = true)

    @Test
    fun revocationReadFailureOnBothCopiesCannotCompleteAndRetryCanRecover() =
        verifyRejectedCopies(dataItemFirst = false)

    private fun verifyRejectedCopies(dataItemFirst: Boolean) = withCompletionWatch {
        begin("first")
        if (dataItemFirst) {
            listener.confirmPermissions = { null }
            dataItem(sequence = 5)
            live(sequence = 5, text = "Hello")
        } else {
            listener.readRevocations = { error("Retained revocations unavailable") }
            live(sequence = 5, text = "Hello")
            dataItem(sequence = 5)
        }
        completion("first", sequence = 5)
        runCurrent()
        assertNull(replies.replies.value)
        assertPending()

        holder.syncTimedOut()
        assertEquals(WearCompanionSyncState.WaitingForFirstSync, holder.state.value)
        begin("retry")
        var confirmations = 0
        listener.confirmPermissions = {
            confirmations++
            grant
        }
        listener.readRevocations = { retained }
        completion("first", sequence = 5)
        status(WatchSyncPaths.SYNC_FAILED, "first")
        runCurrent()
        assertEquals(0, confirmations)
        assertPending()

        dataItem(sequence = 6)
        completion("retry", sequence = 6)
        runCurrent()
        assertReady("Hello")
    }

    @Test
    fun completedPublicationCannotCrossARevocationOrGenerationChange() = withCompletionWatch {
        begin("request")
        live(sequence = 5, text = "Before clear")
        runCurrent()
        grant = grant.copy(enabledVersions = mapOf(category to 3))
        listener.onMessageReceived(event(WatchSyncPaths.VERSIONED_CLEAR, revocation(category, 1).second))
        live(sequence = 6, text = "After clear", version = 3)
        completion("request", sequence = 5)
        runCurrent()
        assertEquals(listOf("After clear"), replies.replies.value)
        assertPending()
    }

    @Test
    fun emptySyncWaitsForTheLastDisabledCategoryToBeCleared() = withCompletionWatch {
        val disabled = WatchSyncCategory.entries.associateWith { 1L }
        grant = grant.copy(enabledVersions = emptyMap())
        retained =
            disabled.entries.filter { it.key != category }.map { (category, version) -> revocation(category, version) }
        begin("empty")
        listener.onMessageReceived(
            event(
                WatchSyncPaths.VERSIONED_COMPLETION,
                WatchSyncCompletion("empty", "test-epoch", emptyMap(), disabled),
            ),
        )
        runCurrent()
        assertPending()

        retained = retained + revocation(category, 1)
        listener.onMessageReceived(event(WatchSyncPaths.VERSIONED_CLEAR, revocation(category, 1).second))
        runCurrent()
        assertEquals(WearCompanionSyncState.Ready, holder.state.value)
        assertEquals(1, timestamps.size)
        assertEquals(emptyList(), replies.replies.value)
    }

    @Test
    fun restartedProcessNeedsItsOwnRequestAndAppliedPublications() = withCompletionWatch {
        begin("old")
        live(sequence = 5, text = "Before restart")
        runCurrent()
        assertEquals(listOf("Before restart"), replies.replies.value)
        restart()
        completion("old", sequence = 5)
        runCurrent()
        assertPending()

        begin("new")
        completion("new", sequence = 6)
        live(sequence = 5, text = "Before restart")
        runCurrent()
        assertPending()

        live(sequence = 6, text = "After restart")
        runCurrent()
        assertReady("After restart")
    }

    @Test
    fun legacyPhoneCanPopulateDataWithoutVerifyingCompletion() = withCompletionWatch {
        begin("legacy", epoch = null)
        grant = grant.copy(connectivityEnabled = null)
        live(sequence = 5, text = "From old phone")
        status(WatchSyncPaths.SYNC_COMPLETED, "legacy")
        runCurrent()

        assertEquals(listOf("From old phone"), replies.replies.value)
        assertEquals(WearCompanionSyncState.Unverified, holder.state.value)
        assertTrue(timestamps.isEmpty())
    }

    private fun withCompletionWatch(block: suspend CompletionWatch.() -> Unit) = runTest {
        val watch = CompletionWatch(this)
        try {
            watch.block()
        } finally {
            watch.destroy()
        }
    }

    private inner class CompletionWatch(private val scope: TestScope) {
        val category = WatchSyncCategory.QuickReplies
        val replies = WearableQuickReplyRepository()
        val timestamps = mutableListOf<Long>()
        var holder = WearCompanionSyncStateHolder()
            private set

        var grant = grant(category, 1).copy(connectivityEnabled = true)
        var retained = WatchSyncCategory.entries.filter { it != category }.map { revocation(it, 0) }
        private val app = ApplicationProvider.getApplicationContext<Context>()
        private val preferences = app.getSharedPreferences("watch_sync_v1", Context.MODE_PRIVATE)

        init {
            preferences.edit().clear().commit()
            val dispatcher = StandardTestDispatcher(scope.testScheduler)
            val dispatchers = CoroutineDispatchers(dispatcher, dispatcher, dispatcher)
            val prefs = WatchPrefsImpl(createWatchDataStore(app, dispatchers), scope.backgroundScope)
            val startup =
                WearStartupState().apply { initialize(WearOperatingMode.COMPANION, standaloneSupported = false) }
            startKoin {
                modules(
                    module {
                        single { dispatchers }
                        single { startup }
                        single { replies }
                        factory { holder }
                        single<WatchPrefs> {
                            object : WatchPrefs by prefs {
                                override suspend fun setLastSuccessfulSyncMillis(timestampMillis: Long) {
                                    timestamps.add(timestampMillis)
                                }
                            }
                        }
                        single<ApplicationCoroutineScope> {
                            object : ApplicationCoroutineScope {
                                override val coroutineContext = scope.backgroundScope.coroutineContext
                            }
                        }
                    },
                )
            }
        }

        private var controller = startListener()
        val listener: DataLayerListenerService
            get() = controller.get()

        private fun startListener() = Robolectric.buildService(DataLayerListenerService::class.java).create().apply {
            get().confirmPermissions = { grant }
            get().readRevocations = { retained }
            get().sendAcknowledgment = { _, _ -> }
            get().clearSynchronizedCategory = { if (it == category) replies.clear() }
        }

        fun begin(id: String, epoch: String? = "test-epoch") {
            holder.beginAttempt(id)
            assertTrue(holder.prepareRequest(id, "phone", epoch))
        }

        fun completion(id: String, sequence: Long) {
            val disabled = WatchSyncCategory.entries.filter { it != category }.associateWith { 0L }
            val completion =
                WatchSyncCompletion(id, "test-epoch", mapOf(category to WatchSyncPublication(1, sequence)), disabled)
            listener.onMessageReceived(event(WatchSyncPaths.VERSIONED_COMPLETION, completion))
        }

        fun dataItem(sequence: Long) {
            val data = TestEventBuffer.create()
            data.events =
                listOf(quickReplyEvent(data, category.snapshotPath(1), timestamp = 0, version = 1, sequence = sequence))
            listener.onDataChanged(data)
        }

        fun live(sequence: Long, text: String, version: Long = 1) {
            val payload = WatchSyncPayload(category, version, Json.encodeToString(listOf(text)), sequence, "test-epoch")
            listener.onMessageReceived(event(WatchSyncPaths.VERSIONED_PAYLOAD, payload))
        }

        fun status(path: String, id: String) {
            listener.onMessageReceived(bytesEvent(path, id.encodeToByteArray()))
        }

        fun runCurrent() = scope.runCurrent()

        fun assertPending() {
            assertEquals(WearCompanionSyncState.Loading, holder.state.value)
            assertTrue(timestamps.isEmpty())
        }

        fun assertReady(reply: String) {
            assertEquals(listOf(reply), replies.replies.value)
            assertEquals(WearCompanionSyncState.Ready, holder.state.value)
            assertEquals(1, timestamps.size)
        }

        fun restart() {
            controller.destroy()
            WearRecoveryClient.clear()
            replies.clear()
            holder = WearCompanionSyncStateHolder()
            controller = startListener()
        }

        fun destroy() {
            controller.destroy()
            preferences.edit().clear().commit()
        }
    }

    private inline fun <reified T> event(path: String, data: T, source: String = "phone"): MessageEvent =
        bytesEvent(path, Json.encodeToString(data).encodeToByteArray(), source)

    private fun bytesEvent(path: String, bytes: ByteArray, source: String = "phone"): MessageEvent =
        object : MessageEvent {
            override fun getRequestId() = 1

            override fun getPath() = path

            override fun getSourceNodeId() = source

            override fun getData() = bytes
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
    ): DataEvent = dataEvent(buffer, path, type) {
        putLong(WatchSyncPaths.TIMESTAMP_KEY, timestamp)
        version?.let { putLong(WatchSyncPaths.PRIVACY_VERSION_KEY, it) }
        sequence?.let { putLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY, it) }
        epoch?.let { putString(WatchSyncPaths.PHONE_EPOCH_KEY, it) }
        if (
            path == WatchSyncPaths.QUICK_REPLIES || path.startsWith(WatchSyncCategory.QuickReplies.snapshotPrefix)
        ) {
            putString("quick_replies_json", "[\"Hello\"]")
        }
    }

    private fun dataEvent(buffer: TestEventBuffer, path: String, type: Int, writeData: DataMap.() -> Unit): DataEvent =
        object : DataEvent {
            override fun getType(): Int = type

            override fun getDataItem(): DataItem = object : DataItem {
                override fun getUri(): Uri = Uri.parse("wear://phone$path")

                override fun getData(): ByteArray {
                    check(buffer.releaseCount == 0 && type == DataEvent.TYPE_CHANGED)
                    return DataMap().apply(writeData).toByteArray()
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
