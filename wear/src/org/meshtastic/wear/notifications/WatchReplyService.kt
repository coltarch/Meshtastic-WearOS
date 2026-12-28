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

import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.RemoteInput
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.getStringSuspend
import org.meshtastic.core.resources.retry
import org.meshtastic.wear.data.WearDataLayerClient
import org.meshtastic.wear.presentation.WearableReplySender
import org.meshtastic.wear.presentation.label
import org.meshtastic.wear.presentation.model.WatchSendStatus
import org.meshtastic.wear.presentation.model.WearableMessageRepository

/** Uses the chat outbox for inline notification replies and retries. */
class WatchReplyService :
    Service(),
    KoinComponent {

    private val repository: WearableMessageRepository by inject()
    private val dataLayerClient: WearDataLayerClient by inject()
    private val applicationScope: ApplicationCoroutineScope by inject()
    private val notifications by lazy { WatchNotificationManager(this) }
    private val sender by lazy { WearableReplySender(repository, dataLayerClient) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val contactKey = intent?.getStringExtra(EXTRA_CONTACT_KEY)
        val requestId = intent?.takeIf { it.action == RETRY_REPLY_ACTION }?.getStringExtra(EXTRA_SEND_REQUEST_ID)
        val text = intent?.let { RemoteInput.getResultsFromIntent(it)?.getCharSequence(KEY_REPLY) }?.toString()

        if (contactKey == null || (requestId == null && text.isNullOrBlank())) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        applicationScope.launch {
            try {
                val reply =
                    if (requestId != null) sender.retry(requestId) else sender.send(contactKey, checkNotNull(text))
                val status = reply?.status ?: requestId?.let { repository.sendStatuses.value[it] }
                when {
                    requestId != null && (status == null || status == WatchSendStatus.ACCEPTED) ->
                        notifications.cancelReplyFailure(requestId)

                    status == WatchSendStatus.ACCEPTED -> notifications.cancel(contactKey)

                    reply != null ->
                        notifications.replyFailed(
                            contactKey,
                            reply.id,
                            getStringSuspend(reply.status.label),
                            getStringSuspend(Res.string.retry),
                        )
                }
            } finally {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }
}
