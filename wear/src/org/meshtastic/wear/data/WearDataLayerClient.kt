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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.common.util.safeCatching
import org.meshtastic.core.model.WatchSyncCompletion
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WearableSendReceipt
import org.meshtastic.core.model.WearableSendRequest
import org.meshtastic.core.model.WearableSendResult
import org.meshtastic.core.service.WearableIncomingActionRouter
import org.meshtastic.wear.WearRecoveryClient
import org.meshtastic.wear.processingMutex
import org.meshtastic.wear.watchPrivacyState
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed interface WearCompanionSyncState {
    data object Loading : WearCompanionSyncState

    data object Ready : WearCompanionSyncState

    data object Unverified : WearCompanionSyncState

    data object PhoneUnavailable : WearCompanionSyncState

    data object WaitingForFirstSync : WearCompanionSyncState

    data object SyncFailed : WearCompanionSyncState

    data object Retrying : WearCompanionSyncState
}

/** Process-local source of truth for the Companion-mode transport and synchronization lifecycle. */
class WearCompanionSyncStateHolder {
    private val mutableState = MutableStateFlow<WearCompanionSyncState>(WearCompanionSyncState.Loading)

    private data class Request(val id: String, val source: String, val epoch: String?)

    private var completedSync = false
    private var attemptId: String? = null
    private var request: Request? = null
    private var completion: WatchSyncCompletion? = null

    val state: StateFlow<WearCompanionSyncState> = mutableState.asStateFlow()

    @Synchronized
    fun beginAttempt(id: String) {
        attemptId = id
        request = null
        completion = null
        mutableState.value = if (completedSync) WearCompanionSyncState.Retrying else WearCompanionSyncState.Loading
    }

    @Synchronized
    internal fun prepareRequest(id: String, source: String, epoch: String?): Boolean {
        if (attemptId != id) return false
        request = Request(id, source, epoch)
        return true
    }

    @Synchronized
    internal fun legacyCompleted(source: String, id: String) {
        if (request != Request(id, source, epoch = null)) return
        request = null
        attemptId = null
        mutableState.value = WearCompanionSyncState.Unverified
    }

    @Synchronized
    internal fun recordCompletion(source: String, result: WatchSyncCompletion): Boolean {
        if (request != Request(result.requestId, source, result.phoneEpoch)) return false
        if (completion == null) completion = result
        return completion == result
    }

    @Synchronized
    internal fun pendingCompletion(source: String): WatchSyncCompletion? = completion?.takeIf {
        request?.source == source
    }

    @Synchronized
    internal fun verifiedCompletion(source: String, result: WatchSyncCompletion): Boolean {
        if (pendingCompletion(source) != result) return false
        request = null
        completion = null
        attemptId = null
        completedSync = true
        mutableState.value = WearCompanionSyncState.Ready
        return true
    }

    @Synchronized
    fun recoveryUnavailable() {
        if (attemptId == null && mutableState.value == WearCompanionSyncState.Loading) {
            phoneUnavailable()
        }
    }

    @Synchronized
    internal fun resetPhone() {
        completedSync = false
        phoneUnavailable()
    }

    @Synchronized
    fun phoneUnavailable() {
        attemptId = null
        request = null
        completion = null
        mutableState.value = WearCompanionSyncState.PhoneUnavailable
    }

    @Synchronized
    internal fun syncFailed(id: String, source: String? = null) {
        if (attemptId != id || (source != null && request?.source != source)) return
        attemptId = null
        request = null
        completion = null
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

data class WearPhoneRelink(val name: String, val source: String, val epoch: String)

/** Companion-mode boundary for phone reachability and Wear Message API commands. */
interface WearDataLayerClient {
    val syncState: StateFlow<WearCompanionSyncState>

    suspend fun findReplyPhone(): String?

    suspend fun sendReply(nodeId: String, request: WearableSendRequest): WearableSendReceipt?

    suspend fun synchronize()

    suspend fun recover() = Unit

    suspend fun findResetPhone(): WearPhoneRelink? = null

    suspend fun relinkPhone(phone: WearPhoneRelink): Boolean = false

    suspend fun sendOpenOnPhone(path: String, payload: ByteArray): Boolean
}

/** Play Services implementation; it contains no radio, database, network, USB, or worker dependencies. */
class PlayServicesWearDataLayerClient(
    private val application: Application,
    private val syncStateHolder: WearCompanionSyncStateHolder,
    private val applicationScope: ApplicationCoroutineScope,
    private val clearPairedData: () -> Unit,
) : WearDataLayerClient {
    private val nodeClient = Wearable.getNodeClient(application)
    private val messageClient = Wearable.getMessageClient(application)
    private val syncMutex = Mutex()
    private val recoveryMutex = Mutex()

    override val syncState: StateFlow<WearCompanionSyncState> = syncStateHolder.state

    @Suppress("SuspendFunSwallowedCancellation")
    override suspend fun synchronize() {
        if (!syncMutex.tryLock()) return
        val requestId = UUID.randomUUID().toString()
        try {
            syncStateHolder.beginAttempt(requestId)
            val source = findSyncPhone()
            if (source == null) {
                syncStateHolder.phoneUnavailable()
            } else {
                val grant = WearRecoveryClient.confirm(application, source)
                val epoch = grant?.phoneEpoch?.takeIf { grant.connectivityEnabled != null }
                val path =
                    if (epoch != null) {
                        WatchSyncPaths.REQUEST_WITH_COMPLETION
                    } else {
                        WearableIncomingActionRouter.PATH_REQUEST_SYNC
                    }
                if (!syncStateHolder.prepareRequest(requestId, source, epoch)) return
                val requestDelivered =
                    withTimeoutOrNull(COMMAND_TIMEOUT) {
                        messageClient.sendMessage(source, path, requestId.encodeToByteArray()).await()
                        true
                    } ?: false
                if (requestDelivered) {
                    awaitSyncResult(syncStateHolder, SYNC_TIMEOUT)
                } else {
                    syncStateHolder.syncFailed(requestId)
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
            syncStateHolder.syncFailed(requestId)
        } finally {
            syncMutex.unlock()
        }
    }

    override suspend fun sendOpenOnPhone(path: String, payload: ByteArray): Boolean = try {
        // Queueing is the only confirmation available for this action.
        val nodes = withTimeoutOrNull(CONNECTION_TIMEOUT) { nodeClient.connectedNodes.await() }.orEmpty()
        withTimeoutOrNull(COMMAND_TIMEOUT) {
            sendOpenOnPhoneCommand(
                connected = nodes.map { it.id },
                binding = {
                    processingMutex.withLock {
                        val privacy = watchPrivacyState(application)
                        check(privacy.canUsePhoneBinding())
                        privacy.phoneSource()
                    }
                },
                confirmPhone = { source ->
                    !WearRecoveryClient.confirm(application, source)?.phoneEpoch.isNullOrBlank()
                },
                submit = { target, bound ->
                    // A relink may have happened while we queried the connected nodes or confirmed a phone.
                    val submission =
                        processingMutex.withLock {
                            val privacy = watchPrivacyState(application)
                            if (!privacy.canUsePhoneBinding() || privacy.phoneSource() != bound) {
                                null
                            } else {
                                messageClient.sendMessage(target, path, payload)
                            }
                        }
                    submission?.await() != null
                },
            )
        } ?: false
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: Exception) {
        false
    }

    override suspend fun recover() = recoveryMutex.withLock {
        WearRecoveryClient.recover(
            ::findSyncPhone,
            { source -> WearRecoveryClient.confirm(application, source) },
            ::synchronize,
            syncStateHolder::recoveryUnavailable,
            { syncState.value == WearCompanionSyncState.Ready },
        )
    }

    private suspend fun findSyncPhone(): String? = safeCatching {
        val nodes = withTimeoutOrNull(CONNECTION_TIMEOUT) { nodeClient.connectedNodes.await() }.orEmpty()
        val paired = processingMutex.withLock { watchPrivacyState(application).phoneSource() }
        if (paired == null) {
            (nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull())?.id
        } else {
            nodes.firstOrNull { it.id == paired }?.id
        }
    }
        .getOrNull()

    override suspend fun findResetPhone(): WearPhoneRelink? = safeCatching {
        val nearby =
            withTimeoutOrNull(CONNECTION_TIMEOUT) { nodeClient.connectedNodes.await() }?.singleOrNull { it.isNearby }
                ?: return null
        val grant = WearRecoveryClient.confirm(application, nearby.id) ?: return null
        processingMutex.withLock {
            if (watchPrivacyState(application).canReplacePhone(nearby.id, grant.phoneEpoch)) {
                WearPhoneRelink(nearby.displayName, nearby.id, grant.phoneEpoch)
            } else {
                null
            }
        }
    }
        .getOrNull()

    override suspend fun relinkPhone(phone: WearPhoneRelink): Boolean = safeCatching {
        // Resolve the same nearby OS-paired peer and epoch again after the user confirms.
        if (findResetPhone() != phone) return false
        val replaced = processingMutex.withLock {
            watchPrivacyState(application).replacePhone(phone.source, phone.epoch) {
                clearPairedData()
                WearRecoveryClient.clear()
                syncStateHolder.resetPhone()
            }
        }
        if (replaced) applicationScope.launch { recover() }
        replaced
    }
        .getOrDefault(false)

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
