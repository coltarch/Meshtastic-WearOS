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
package org.meshtastic.wear.notifications

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import org.meshtastic.core.common.util.PendingIntents
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.getStringSuspend
import org.meshtastic.core.resources.messages
import org.meshtastic.core.resources.reply
import org.meshtastic.core.resources.wear_message_notification_channel_description
import org.meshtastic.core.resources.you
import org.meshtastic.wear.R.drawable
import org.meshtastic.wear.presentation.MainActivity

/** The extra a notification's tap carries; the conversation the notification belongs to. */
const val EXTRA_CONTACT_KEY = "extra_contact_key"
internal const val EXTRA_SEND_REQUEST_ID = "extra_send_request_id"
internal const val RETRY_REPLY_ACTION = "org.meshtastic.wear.RETRY_REPLY"
private const val EXTRA_DELIVERY_SCOPE = "org.meshtastic.wear.delivery_scope"
private const val EXTRA_DELIVERY_ROWS = "org.meshtastic.wear.delivery_rows"

internal data class WatchMessageDelivery(val scope: String, val rows: Set<Long>)

/**
 * The reply action's `RemoteInput` key — deliberately the one the in-app "Reply (Mic / Keys)" button already uses, so a
 * reply from the shade and a reply from that button are the same thing to the phone.
 */
const val KEY_REPLY = "extra_voice_reply"

/**
 * The watch's own message notification: one per conversation, answering without opening the app.
 *
 * It mirrors the phone's manager instead of inventing a convention — a single high-importance channel, a
 * `MessagingStyle` conversation, the app's own notification icon, and a reply action offering the phrases the user
 * already synced.
 */
class WatchNotificationManager(private val context: Context) {

    /** Posts the conversation's notification, replacing its previous one: the user's own phrases are the choices. */
    @Suppress("LongParameterList")
    internal suspend fun post(
        contactKey: String,
        senderName: String,
        text: String,
        timestamp: Long,
        quickReplies: List<String>,
        delivery: WatchMessageDelivery? = null,
    ): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        ensureChannel()
        val id = contactKey.hashCode()
        val replyLabel = getStringSuspend(Res.string.reply)
        val input = RemoteInput.Builder(KEY_REPLY).setLabel(replyLabel).setChoices(quickReplies.toTypedArray())
        val action =
            NotificationCompat.Action.Builder(REPLY_ICON, replyLabel, replyIntent(contactKey))
                .addRemoteInput(input.build())
                .setAllowGeneratedReplies(false)
                .build()
        val style =
            NotificationCompat.MessagingStyle(person(getStringSuspend(Res.string.you)))
                .addMessage(text, timestamp, person(senderName))
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(drawable.meshtastic_ic_notification)
                .setStyle(style)
                .setContentTitle(senderName)
                .setContentText(text)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .addExtras(
                    Bundle().apply {
                        delivery?.let {
                            putString(EXTRA_DELIVERY_SCOPE, it.scope)
                            putLongArray(EXTRA_DELIVERY_ROWS, it.rows.toLongArray())
                        }
                    },
                )
                .setAutoCancel(true)
                .setContentIntent(openIntent(contactKey))
                .addAction(action)
                .build()
        NotificationManagerCompat.from(context).notify(contactKey, id, notification)
        return true
    }

    /** Android can confirm a delivery while its notification is still active. */
    internal fun activeMessageRows(scope: String): Set<Long> =
        requireNotNull(context.getSystemService(NotificationManager::class.java))
            .activeNotifications
            .asSequence()
            .filter { it.notification.channelId == CHANNEL_ID }
            .map { it.notification.extras }
            .filter { it.getString(EXTRA_DELIVERY_SCOPE) == scope }
            .flatMap { it.getLongArray(EXTRA_DELIVERY_ROWS)?.asSequence() ?: emptySequence() }
            .toSet()

    suspend fun replyFailed(contactKey: String, requestId: String, description: String, retryLabel: String) {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        ensureChannel()
        val retryUri = Uri.fromParts("meshtastic-watch-reply", requestId, null)
        val intent =
            Intent(context, WatchReplyService::class.java)
                .setAction(RETRY_REPLY_ACTION)
                .setData(retryUri)
                .putExtra(EXTRA_CONTACT_KEY, contactKey)
                .putExtra(EXTRA_SEND_REQUEST_ID, requestId)
        val retry = PendingIntents.service(context, REPLY_FAILURE_ID, intent, updateCurrent = true)
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(drawable.meshtastic_ic_notification)
                .setContentTitle(description)
                .setStyle(NotificationCompat.BigTextStyle().bigText(description))
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(openIntent(contactKey))
                .addAction(REPLY_ICON, retryLabel, retry)
                .build()
        NotificationManagerCompat.from(context).notify(retryUri.toString(), REPLY_FAILURE_ID, notification)
    }

    internal fun cancelReplyFailure(requestId: String) {
        val tag = Uri.fromParts("meshtastic-watch-reply", requestId, null).toString()
        NotificationManagerCompat.from(context).cancel(tag, REPLY_FAILURE_ID)
    }

    /** Clears the incoming-message notification for the conversation. */
    fun cancel(contactKey: String) {
        NotificationManagerCompat.from(context).cancel(contactKey, contactKey.hashCode())
    }

    /** Removes message previews and suggested replies already posted to the notification shade. */
    fun cancelSyncedMessages(withQuickRepliesOnly: Boolean = false) {
        val manager = requireNotNull(context.getSystemService(NotificationManager::class.java))
        manager.activeNotifications
            .filter { it.notification.channelId == CHANNEL_ID }
            .filter { active ->
                !withQuickRepliesOnly ||
                    active.notification.actions.orEmpty().any { action ->
                        action.remoteInputs.orEmpty().any { !it.choices.isNullOrEmpty() }
                    }
            }
            .forEach { manager.cancel(it.tag, it.id) }
    }

    private suspend fun ensureChannel() {
        val name = getStringSuspend(Res.string.messages)
        val description = getStringSuspend(Res.string.wear_message_notification_channel_description)
        val manager = NotificationManagerCompat.from(context)
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null && existing.name == name && existing.description == description) return

        // Re-register the same channel with updated text and retain its existing settings.
        val channel = existing ?: NotificationChannel(CHANNEL_ID, name, NotificationManager.IMPORTANCE_HIGH)
        channel.name = name
        channel.description = description
        manager.createNotificationChannel(channel)
    }

    private fun person(name: String): Person = Person.Builder().setName(name).build()

    private fun openIntent(contactKey: String): PendingIntent = PendingIntents.activity(
        context,
        contactKey.hashCode(),
        conversationIntent(MainActivity::class.java, contactKey),
        updateCurrent = true,
    )

    private fun replyIntent(contactKey: String): PendingIntent = PendingIntents.service(
        context,
        contactKey.hashCode(),
        conversationIntent(WatchReplyService::class.java, contactKey),
        updateCurrent = true,
        mutableReason = "Notification replies use RemoteInput",
    )

    private fun conversationIntent(component: Class<*>, contactKey: String): Intent = Intent(context, component)
        // Distinguish conversations even when their request codes collide.
        .setData(Uri.fromParts("meshtastic-watch-conversation", contactKey, null))
        .putExtra(EXTRA_CONTACT_KEY, contactKey)

    private companion object {
        const val CHANNEL_ID = "watch_messages"
        const val REPLY_FAILURE_ID = 0
        val REPLY_ICON = android.R.drawable.ic_menu_send
    }
}
