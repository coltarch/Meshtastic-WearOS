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
package org.meshtastic.wear.data

import android.app.Application
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.meshtastic.core.common.util.safeCatching
import org.meshtastic.core.model.WearableSendReceipt
import org.meshtastic.core.model.WearableSendRequest
import org.meshtastic.core.model.WearableSendResult
import org.meshtastic.core.service.WearableIncomingActionRouter
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface WearCompanionSyncState {
    data object Loading : WearCompanionSyncState

    data object Ready : WearCompanionSyncState

    data object PhoneUnavailable : WearCompanionSyncState

    data object WaitingForFirstSync : WearCompanionSyncState

    data object SyncFailed : WearCompanionSyncState

    data object Retrying : WearCompanionSyncState
}

/** Process-local source of truth for the Companion-mode transport and synchronization lifecycle. */
class WearCompanionSyncStateHolder {
    private val mutableState = MutableStateFlow<WearCompanionSyncState>(WearCompanionSyncState.Loading)

    @Volatile private var completedSync = false

    @Volatile private var attemptFailed = false

    @Volatile private var requestId: String? = null

    @Volatile private var timedOut = false

    private var terminal = false

    val state: StateFlow<WearCompanionSyncState> = mutableState.asStateFlow()

    @Synchronized
    fun beginAttempt(id: String? = null) {
        requestId = id
        timedOut = false
        terminal = false
        attemptFailed = false
        mutableState.value = if (completedSync) WearCompanionSyncState.Retrying else WearCompanionSyncState.Loading
    }

    @Synchronized
    fun syncStarted() {
        beginAttempt()
    }

    @Synchronized
    fun statusStarted(id: String?) {
        if (id != requestId) return
        if (id == null) syncStarted()
    }

    @Synchronized
    fun statusCompleted(id: String?): Boolean {
        if (id != requestId || terminal || (attemptFailed && !timedOut)) return false
        attemptFailed = false
        timedOut = false
        syncCompleted()
        terminal = true
        return true
    }

    @Synchronized
    fun statusFailed(id: String?) {
        if (id != requestId || terminal) return
        syncFailed()
        terminal = true
    }

    @Synchronized
    fun syncCompleted() {
        if (attemptFailed) return
        completedSync = true
        mutableState.value = WearCompanionSyncState.Ready
    }

    @Synchronized
    fun phoneUnavailable() {
        timedOut = false
        attemptFailed = true
        mutableState.value = WearCompanionSyncState.PhoneUnavailable
    }

    @Synchronized
    fun syncFailed() {
        timedOut = false
        attemptFailed = true
        mutableState.value = WearCompanionSyncState.SyncFailed
    }

    @Synchronized
    fun syncTimedOut() {
        if (
            mutableState.value != WearCompanionSyncState.Loading &&
            mutableState.value != WearCompanionSyncState.Retrying
        ) {
            return
        }
        timedOut = true
        attemptFailed = true
        mutableState.value =
            if (completedSync) WearCompanionSyncState.SyncFailed else WearCompanionSyncState.WaitingForFirstSync
    }
}

internal suspend fun awaitSyncResult(holder: WearCompanionSyncStateHolder, timeout: Duration) {
    val terminalState =
        withTimeoutOrNull(timeout) {
            holder.state.first { state ->
                state != WearCompanionSyncState.Loading && state != WearCompanionSyncState.Retrying
            }
        }
    if (terminalState == null) holder.syncTimedOut()
}

/** Companion-mode boundary for phone reachability and Wear Message API commands. */
interface WearDataLayerClient {
    val syncState: StateFlow<WearCompanionSyncState>

    suspend fun findReplyPhone(): String?

    suspend fun sendReply(nodeId: String, request: WearableSendRequest): WearableSendReceipt?

    suspend fun synchronize()

    suspend fun sendCommand(path: String, payload: ByteArray? = null): Boolean
}

/** Play Services implementation; it contains no radio, database, network, USB, or worker dependencies. */
class PlayServicesWearDataLayerClient(
    application: Application,
    private val syncStateHolder: WearCompanionSyncStateHolder,
) : WearDataLayerClient {
    private val nodeClient = Wearable.getNodeClient(application)
    private val messageClient = Wearable.getMessageClient(application)
    private val syncMutex = Mutex()

    override val syncState: StateFlow<WearCompanionSyncState> = syncStateHolder.state

    @Suppress("SuspendFunSwallowedCancellation")
    override suspend fun synchronize() {
        if (!syncMutex.tryLock()) return
        try {
            val requestId = UUID.randomUUID().toString()
            syncStateHolder.beginAttempt(requestId)
            val nodes = withTimeoutOrNull(CONNECTION_TIMEOUT) { nodeClient.connectedNodes.await() }
            if (nodes.isNullOrEmpty()) {
                syncStateHolder.phoneUnavailable()
            } else {
                val requestDelivered =
                    withTimeoutOrNull(COMMAND_TIMEOUT) {
                        val node = nodes.firstOrNull { it.isNearby } ?: nodes.first()
                        val path = WearableIncomingActionRouter.PATH_REQUEST_SYNC
                        messageClient.sendMessage(node.id, path, requestId.encodeToByteArray()).await()
                        true
                    } ?: false
                if (requestDelivered) {
                    awaitSyncResult(syncStateHolder, SYNC_TIMEOUT)
                } else {
                    syncStateHolder.syncFailed()
                }
            }
        } catch (cancellation: CancellationException) {
            if (
                syncState.value == WearCompanionSyncState.Loading || syncState.value == WearCompanionSyncState.Retrying
            ) {
                syncStateHolder.syncTimedOut()
            }
            throw cancellation
        } catch (_: Exception) {
            syncStateHolder.syncFailed()
        } finally {
            syncMutex.unlock()
        }
    }

    override suspend fun sendCommand(path: String, payload: ByteArray?): Boolean = try {
        // Deliver-only: a dropped command is not a disconnect, so leave the sync state to synchronize().
        val nodes = withTimeoutOrNull(CONNECTION_TIMEOUT) { nodeClient.connectedNodes.await() }.orEmpty()
        if (nodes.isEmpty()) {
            false
        } else {
            withTimeoutOrNull(COMMAND_TIMEOUT) {
                nodes.forEach { node -> messageClient.sendMessage(node.id, path, payload).await() }
                true
            } ?: false
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        false
    }

    override suspend fun findReplyPhone(): String? = safeCatching {
        withTimeoutOrNull(CONNECTION_TIMEOUT) {
            val nodes = nodeClient.connectedNodes.await()
            (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull())?.id
        }
    }
        .getOrNull()

    override suspend fun sendReply(nodeId: String, request: WearableSendRequest): WearableSendReceipt? = safeCatching {
        withTimeoutOrNull(REPLY_TIMEOUT) {
            val payload = Json.encodeToString(request).encodeToByteArray()
            val response = messageClient.sendRequest(nodeId, WearableSendReceipt.PATH, payload).await()
            val receipt =
                Json.decodeFromString<WearableSendReceipt>(response.decodeToString(throwOnInvalidSequence = true))
            receipt.takeIf {
                it.id == request.id && (it.result != WearableSendResult.ACCEPTED || it.messageUuid != null)
            }
        }
    }
        .getOrNull()

    private companion object {
        val CONNECTION_TIMEOUT = 5.seconds
        val COMMAND_TIMEOUT = 10.seconds
        val REPLY_TIMEOUT = 15.seconds

        // Phone bounds lock acquisition and work to 720 seconds, then has 10 seconds to send a failure.
        val SYNC_TIMEOUT = 750.seconds
    }
}
