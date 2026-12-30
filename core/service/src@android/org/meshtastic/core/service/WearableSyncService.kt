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
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.FlowPreview::class)
@file:Suppress("LongMethod")

package org.meshtastic.core.service

import android.content.Context
import android.net.Uri
import co.touchlab.kermit.Logger
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.WearableStatusCodes
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.common.util.nowMillis
import org.meshtastic.core.common.util.safeCatching
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.ContactKey
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.model.Node
import org.meshtastic.core.model.NodeAddress
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncCompletion
import org.meshtastic.core.model.WatchSyncConfirmation
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.model.WatchSyncPublication
import org.meshtastic.core.model.WatchSyncRevocation
import org.meshtastic.core.model.WearableChannel
import org.meshtastic.core.model.WearableMessage
import org.meshtastic.core.repository.NodeRepository
import org.meshtastic.core.repository.PacketRepository
import org.meshtastic.core.repository.QuickChatActionRepository
import org.meshtastic.core.repository.RadioConfigRepository
import org.meshtastic.core.repository.ServiceRepository
import org.meshtastic.core.repository.WATCH_COMPANION_SYNC_CAPABILITY
import org.meshtastic.core.repository.WatchConnectionError
import org.meshtastic.core.repository.WatchConnectionState
import org.meshtastic.core.repository.WatchPrefs
import org.meshtastic.core.repository.WatchSyncPrivacy
import org.meshtastic.core.repository.WatchSyncStage
import org.meshtastic.core.repository.WatchSyncStateHolder
import org.meshtastic.core.repository.toSyncPlan
import java.util.UUID
import java.util.concurrent.Executor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.google.android.gms.wearable.Node as DataLayerNode
import kotlinx.coroutines.channels.Channel as CoroutineChannel
import org.meshtastic.core.model.Channel as MeshChannel

/** Synchronizes phone repositories with connected Wear OS nodes through the Wearable Data Layer. */
@Inject
@SingleIn(AppScope::class)
@Suppress("TooManyFunctions", "LongParameterList", "SpreadOperator")
class WearableSyncService(
    private val clients: WearableClients,
    private val watchPrefs: WatchPrefs,
    private val nodeRepository: NodeRepository,
    private val packetRepository: PacketRepository,
    private val quickChatActionRepository: QuickChatActionRepository,
    private val radioConfigRepository: RadioConfigRepository,
    private val serviceRepository: ServiceRepository,
    private val watchSyncStateHolder: WatchSyncStateHolder,
    dispatchers: CoroutineDispatchers,
    applicationScope: ApplicationCoroutineScope,
    context: Context,
) {
    private val sendStore by lazy { WearableSendStore(context) }
    private val sequencePreferences = context.getSharedPreferences("watch_snapshot_sequences", Context.MODE_PRIVATE)

    // App backup is disabled. Keep the identity with the sequence counter for this installation.
    private val phoneEpoch by lazy {
        synchronized(sequencePreferences) {
            val epoch =
                sequencePreferences.getString(WatchSyncPaths.PHONE_EPOCH_KEY, null) ?: UUID.randomUUID().toString()
            check(sequencePreferences.edit().putString(WatchSyncPaths.PHONE_EPOCH_KEY, epoch).commit()) {
                "Unable to save watch sync phone identity"
            }
            epoch
        }
    }
    private val failureLogger = WearableFailureLogger(Logger.withTag("WearableSyncService"))
    private val serviceJob: Job = SupervisorJob(applicationScope.coroutineContext[Job])
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        failureLogger.log(WearableFailureLog.UnexpectedSynchronization, throwable)
    }
    private val scope = applicationScope + serviceJob + dispatchers.io + exceptionHandler
    private val privacy =
        watchPrefs.syncPrivacy
            .map<WatchSyncPrivacy, WatchSyncPrivacy?> { it }
            .retryWhen { _, _ ->
                emit(null)
                delay(1.seconds)
                true
            }
            .stateIn(scope, SharingStarted.Eagerly, null)
    internal val connectivityAllowed: Boolean
        get() = privacy.value?.connectivityEnabled == true

    private val json = Json { ignoreUnknownKeys = true }
    private val started = atomic(false)
    private val stopped = atomic(false)
    private val syncMutex = Mutex()
    private val repositoryInvalidations = CoroutineChannel<Unit>(CoroutineChannel.CONFLATED)
    private val manualSyncRequests = CoroutineChannel<Unit>(CoroutineChannel.CONFLATED)
    private val capabilityListener = CapabilityClient.OnCapabilityChangedListener { onCapabilityChanged(it) }

    /** Starts the process-lifetime collectors once. Repeated calls never create duplicate collectors. */
    fun start() {
        if (stopped.value) return
        if (!started.compareAndSet(expect = false, update = true)) return

        Logger.d { "Wearable synchronization started" }

        scope.launch {
            val listenerRegistration = safeCatching {
                clients
                    .addListener(capabilityListener, WATCH_COMPANION_SYNC_CAPABILITY)
                    .awaitOrThrow(CONNECTION_TIMEOUT, "Capability listener registration timed out")
            }
                .onFailure { failureLogger.log(WearableFailureLog.ConnectedNodeQuery, it) }
            if (listenerRegistration.isFailure) {
                if (connectivityAllowed) {
                    watchSyncStateHolder.reportWearServicesUnavailableUnlessActive()
                }
                return@launch
            }

            safeCatching {
                clients
                    .getCapability(WATCH_COMPANION_SYNC_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                    .awaitOrThrow(CONNECTION_TIMEOUT, "Capability query timed out")
            }
                .onSuccess(::onCapabilityChanged)
                .onFailure {
                    failureLogger.log(WearableFailureLog.ConnectedNodeQuery, it)
                    if (connectivityAllowed) {
                        watchSyncStateHolder.reportWearServicesUnavailableUnlessActive()
                    }
                }
        }

        scope.launch {
            repositoryInvalidations.receiveAsFlow().collect {
                when (privacy.value?.connectivityEnabled) {
                    true -> syncMutex.withLock { synchronizeConnectedWatch(reportDisconnectedAsError = false) }

                    false ->
                        safeCatching { clearWatchDataOnDisconnect() }
                            .onFailure { failure ->
                                failureLogger.log(WearableFailureLog.UnexpectedSynchronization, failure)
                            }

                    null -> Unit
                }
            }
        }

        scope.launch {
            manualSyncRequests.receiveAsFlow().collect {
                when (privacy.value?.connectivityEnabled) {
                    true -> syncMutex.withLock { synchronizeConnectedWatch(reportDisconnectedAsError = true) }

                    false ->
                        safeCatching { clearWatchDataOnDisconnect() }
                            .onFailure { failure ->
                                failureLogger.log(WearableFailureLog.UnexpectedSynchronization, failure)
                            }

                    null -> Unit
                }
            }
        }

        scope.launch {
            privacy.collect { if (it != null) repositoryInvalidations.trySend(Unit) }
        }

        scope.launch { watchPrefs.syncRequest.drop(1).collect { manualSyncRequests.trySend(Unit) } }

        scope.launch {
            privacy
                .flatMapLatest { settings ->
                    if (settings?.connectivityEnabled != true) return@flatMapLatest emptyFlow()
                    val preferences = settings.preferences
                    val invalidations = buildList {
                        val needsNodes =
                            preferences.syncNodes || preferences.syncRecentMessages || preferences.syncRadioStatus
                        if (needsNodes) {
                            add(nodeRepository.nodeDBbyNum.drop(1).map { Unit })
                        }
                        if (preferences.syncRecentMessages) {
                            // Catch writes between the settings sync and observer registration.
                            add(packetRepository.observeRecentMessageInvalidations())
                        }
                        if (preferences.syncChannels) {
                            add(radioConfigRepository.channelSetFlow.drop(1).map { Unit })
                        }
                        if (preferences.syncQuickReplies) {
                            add(quickChatActionRepository.getAllActions().drop(1).map { Unit })
                        }
                        if (preferences.syncRadioStatus) {
                            add(serviceRepository.connectionState.drop(1).map { Unit })
                        }
                    }
                    if (invalidations.isEmpty()) {
                        emptyFlow()
                    } else {
                        merge(*invalidations.toTypedArray()).debounceWithMaxWait()
                    }
                }
                .collect { if (connectivityAllowed) repositoryInvalidations.trySend(Unit) }
        }
    }

    internal fun onWatchSendAccepted() {
        start()
        repositoryInvalidations.trySend(Unit)
    }

    /** Requests a full sync, optionally targeted to the Wear node that requested it. */
    fun forceSync(targetNodeId: String? = null, requestId: String? = null, versionedCompletion: Boolean = false) {
        start()
        scope.launch {
            val finished =
                withTimeoutOrNull(REQUEST_SYNC_TIMEOUT) {
                    syncMutex.withLock {
                        synchronizeConnectedWatch(
                            targetNodeId = targetNodeId,
                            reportDisconnectedAsError = false,
                            requestId = requestId,
                            versionedCompletion = versionedCompletion,
                        )
                    }
                    true
                } ?: false
            if (!finished && targetNodeId != null && requestId != null) {
                sendSyncStatus(WatchSyncPaths.SYNC_FAILED, listOf(targetNodeId), requestId)
            }
        }
    }

    internal suspend fun confirmPrivacy(requestId: String, send: (ByteArray) -> Unit) {
        val epoch = phoneEpoch
        watchPrefs.withSyncPrivacy { settings ->
            val enabled =
                if (settings.connectivityEnabled) settings.preferences.toSyncPlan().enabledCategories else emptyList()
            val confirmation =
                WatchSyncConfirmation(
                    requestId,
                    epoch,
                    enabled.associateWith { settings.versions[it] ?: 0L },
                    settings.pendingRevocations,
                    sequencePreferences.getLong("sequence", 0L),
                    connectivityEnabled = settings.connectivityEnabled,
                )
            send(json.encodeToString(confirmation).encodeToByteArray())
        }
    }

    internal fun matchesRevocationEpoch(epoch: String?): Boolean = epoch == null || epoch == phoneEpoch

    /** Records a successfully validated command without retaining its Data Layer node identifier. */
    fun recordSuccessfulWatchCommunication() {
        watchSyncStateHolder.communicationSucceeded(nowMillis)
    }

    /** Cancels all synchronization observers and pending work owned by this service. */
    fun stop() {
        if (stopped.compareAndSet(expect = false, update = true)) {
            clients.removeListener(capabilityListener, WATCH_COMPANION_SYNC_CAPABILITY)
            scope.cancel()
            Logger.d { "Wearable synchronization stopped" }
        }
    }

    @Suppress("SuspendFunSwallowedCancellation")
    private suspend fun synchronizeConnectedWatch(
        targetNodeId: String? = null,
        reportDisconnectedAsError: Boolean,
        requestId: String? = null,
        versionedCompletion: Boolean = false,
    ) {
        try {
            performSynchronization(targetNodeId, reportDisconnectedAsError, requestId, versionedCompletion)
        } catch (cancellation: CancellationException) {
            if (reportDisconnectedAsError && watchSyncStateHolder.state.value.connectionState.isSynchronizationActive) {
                watchSyncStateHolder.syncFailed(WatchConnectionError.SynchronizationInterrupted)
            }
            throw cancellation
        } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
            failureLogger.log(WearableFailureLog.UnexpectedSynchronization, failure)
            targetNodeId?.let { sendSyncStatus(WatchSyncPaths.SYNC_FAILED, listOf(it), requestId) }
            watchSyncStateHolder.syncFailed(WatchConnectionError.SynchronizationFailed)
        }
    }

    @Suppress("ReturnCount")
    internal suspend fun performSynchronization(
        targetNodeId: String?,
        reportDisconnectedAsError: Boolean,
        requestId: String? = null,
        versionedCompletion: Boolean = false,
    ) {
        val settings = watchPrefs.syncPrivacy.first()
        if (!settings.connectivityEnabled) {
            targetNodeId?.let { sendSyncStatus(WatchSyncPaths.SYNC_FAILED, listOf(it), requestId) }
            return
        }

        val preferences = settings.preferences
        val syncPlan = preferences.toSyncPlan()
        watchSyncStateHolder.checkingConnection()
        val cleanupCategories = (syncPlan.disabledCategories + settings.pendingRevocations.keys).distinct()
        val revocations = cleanupCategories.associateWith {
            settings.pendingRevocations[it] ?: settings.versions[it] ?: 0L
        }
        val publications = mutableMapOf<WatchSyncCategory, WatchSyncPublication>()
        val categoriesCleared = clearStoredCategories(cleanupCategories)
        // The node snapshot also carries radio telemetry when both categories are enabled.
        val sanitizationError =
            if (preferences.syncNodes && !preferences.syncRadioStatus) {
                val nodes =
                    createWearableNodes(nodeRepository.nodeDBbyNum.value, nodeRepository.ourNodeInfo.value?.num, false)
                val request = snapshot(WatchSyncCategory.Nodes, KEY_NODES, json.encodeToString(nodes), settings)
                putPrivateSnapshot(request.asPutDataRequest(), settings)
            } else {
                null
            }
        val oversizedNodes = sanitizationError == WatchConnectionError.SnapshotTooLarge
        val targetNodeIds =
            resolveSyncTargets(
                targetNodeId,
                reportDisconnectedAsError,
                requestId,
                cleanupCategories,
                cleanupFailed = !categoriesCleared || (sanitizationError != null && !oversizedNodes),
                oversizedNodes = oversizedNodes,
            ) ?: return

        suspend fun publishCompletion(): Boolean {
            if (!versionedCompletion) return sendSyncStatus(WatchSyncPaths.SYNC_COMPLETED, targetNodeIds, requestId)
            val completion = WatchSyncCompletion(requireNotNull(requestId), phoneEpoch, publications, revocations)
            return sendSyncMessage(
                WatchSyncPaths.VERSIONED_COMPLETION,
                targetNodeIds,
                json.encodeToString(completion).encodeToByteArray(),
            )
        }

        val startSent = sendSyncStatus(WatchSyncPaths.SYNC_STARTED, targetNodeIds, requestId)
        sendCategoryClears(cleanupCategories, targetNodeIds)
        if (!preferences.hasEnabledCategory) {
            val error = WatchConnectionError.SynchronizationFailed.takeUnless { startSent }
            finishPublication(targetNodeIds, requestId, error, ::publishCompletion)
            return
        }

        val totalStages = syncPlan.totalStages
        val nodesMap = nodeRepository.nodeDBbyNum.value
        val myNodeNum = nodeRepository.ourNodeInfo.value?.num
        var completedStages = 0
        var syncError =
            when {
                oversizedNodes -> WatchConnectionError.SnapshotTooLarge
                !startSent -> WatchConnectionError.SynchronizationFailed
                else -> null
            }

        suspend fun publish(category: WatchSyncCategory, key: String, payload: String, namespace: String? = null) {
            val request = snapshot(category, key, payload, settings)
            namespace?.let { request.dataMap.putString(WatchSyncPaths.MESSAGE_ROW_NAMESPACE_KEY, it) }
            val publication =
                WatchSyncPublication(
                    settings.versions[category] ?: 0L,
                    request.dataMap.getLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY),
                )
            val message =
                WatchSyncPayload(
                    category,
                    publication.version,
                    payload,
                    publication.sequence,
                    phoneEpoch,
                    radioVersionFor(category, settings),
                    namespace,
                )
            val error = sendPayload(request, targetNodeIds, settings, message)
            if (error == null) publications[category] = publication
            if (syncError == null || error == WatchConnectionError.SnapshotTooLarge) syncError = error
        }

        if (preferences.syncNodes) {
            watchSyncStateHolder.syncing(WatchSyncStage.Nodes, completedStages, totalStages)
            // Revocations succeeded above. Defer the oversized replacement and continue with the other categories.
            if (!oversizedNodes) {
                val wearableNodes = createWearableNodes(nodesMap, myNodeNum, preferences.syncRadioStatus)
                publish(WatchSyncCategory.Nodes, KEY_NODES, json.encodeToString(wearableNodes))
            }
            completedStages++
        }

        if (preferences.syncChannels) {
            val wearableChannels = createWearableChannels()
            watchSyncStateHolder.syncing(WatchSyncStage.Channels, completedStages, totalStages)
            publish(WatchSyncCategory.Channels, KEY_CHANNELS, json.encodeToString(wearableChannels))
            completedStages++
        }

        if (preferences.syncRecentMessages) {
            val (namespace, wearableMessages) =
                createWearableMessages(nodesMap, myNodeNum, preferences.recentMessageLimit.count)
            watchSyncStateHolder.syncing(WatchSyncStage.Messages, completedStages, totalStages)
            publish(WatchSyncCategory.RecentMessages, KEY_MESSAGES, json.encodeToString(wearableMessages), namespace)
            completedStages++
        }

        if (preferences.syncQuickReplies) {
            watchSyncStateHolder.syncing(WatchSyncStage.QuickReplies, completedStages, totalStages)
            val replies =
                quickChatActionRepository.getAllActions().first().map { it.message }.filter(String::isNotBlank)
            publish(WatchSyncCategory.QuickReplies, KEY_QUICK_REPLIES, json.encodeToString(replies))
            completedStages++
        }

        if (preferences.syncRadioStatus) {
            watchSyncStateHolder.syncing(WatchSyncStage.RadioStatus, completedStages, totalStages)
            publish(
                WatchSyncCategory.RadioStatus,
                KEY_RADIO_STATUS,
                json.encodeToString(
                    createWearableRadioStatus(
                        nodeRepository.ourNodeInfo.value,
                        serviceRepository.connectionState.value,
                    ),
                ),
            )
        }

        if (syncError == null) watchSyncStateHolder.payloadsSent()
        finishPublication(targetNodeIds, requestId, syncError, ::publishCompletion)
    }

    private suspend fun resolveSyncTargets(
        targetNodeId: String?,
        reportDisconnectedAsError: Boolean,
        requestId: String?,
        cleanupCategories: List<WatchSyncCategory>,
        cleanupFailed: Boolean,
        oversizedNodes: Boolean,
    ): List<String>? {
        val reachableNodes =
            clients
                .findReachableWatchNodes(targetNodeId, retryWhileSearching = reportDisconnectedAsError)
                .onFailure { failureLogger.log(WearableFailureLog.ConnectedNodeQuery, it) }
                .getOrNull()
        reachableNodes?.let { nodes -> watchSyncStateHolder.connectionVerified(nodes.map { it.displayName }) }
        val targetNodeIds =
            reachableNodes.orEmpty().filter { targetNodeId == null || it.id == targetNodeId }.map { it.id }
        if (cleanupFailed) {
            sendCategoryClears(cleanupCategories, targetNodeIds)
            val failureRecipients = targetNodeId?.let(::listOf) ?: targetNodeIds
            sendSyncStatus(WatchSyncPaths.SYNC_FAILED, failureRecipients, requestId)
            watchSyncStateHolder.syncFailed(WatchConnectionError.CleanupFailed)
        } else if (targetNodeIds.isNotEmpty()) {
            return targetNodeIds
        } else {
            val error =
                when {
                    reachableNodes == null -> WatchConnectionError.WearServicesUnavailable
                    oversizedNodes -> WatchConnectionError.SnapshotTooLarge
                    reachableNodes.isNotEmpty() -> WatchConnectionError.SynchronizationFailed
                    reportDisconnectedAsError -> WatchConnectionError.NotConnected
                    else -> null
                }
            if (error == null) watchSyncStateHolder.disconnected() else watchSyncStateHolder.syncFailed(error)
            targetNodeId?.let { sendSyncStatus(WatchSyncPaths.SYNC_FAILED, listOf(it), requestId) }
        }
        return null
    }

    private suspend fun finishPublication(
        targetNodeIds: List<String>,
        requestId: String?,
        failure: WatchConnectionError?,
        publishCompletion: suspend () -> Boolean,
    ) {
        val error = failure ?: WatchConnectionError.SynchronizationFailed.takeUnless { publishCompletion() }
        if (error == null) {
            // Data Layer accepted the publication. Capability observations still determine reachability.
            val completedAtMillis = nowMillis
            watchPrefs.setLastSuccessfulSyncMillis(completedAtMillis)
            watchSyncStateHolder.syncSucceeded(completedAtMillis)
        } else {
            sendSyncStatus(WatchSyncPaths.SYNC_FAILED, targetNodeIds, requestId)
            watchSyncStateHolder.syncFailed(error)
        }
    }

    private fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        val reachableNodes = capabilityInfo.nodes.toList()
        if (connectivityAllowed) {
            watchSyncStateHolder.reachableWatchesChanged(reachableNodes.map { it.displayName })
        }
        if (reachableNodes.isNotEmpty()) {
            repositoryInvalidations.trySend(Unit)
        }
    }

    private fun createWearableNodes(nodes: Map<Int, Node>, localNodeNum: Int?, includeRadioStatus: Boolean) =
        nodes.values.filter { it.num != localNodeNum }.map { it.toWearableNode(includeRadioStatus) }

    private suspend fun createWearableChannels(): List<WearableChannel> {
        val channelSet = radioConfigRepository.channelSetFlow.first()
        val loraConfig = channelSet.lora_config ?: MeshChannel.default.loraConfig
        return channelSet.settings.mapIndexed { index, settings ->
            WearableChannel(
                index = index,
                name = MeshChannel(settings, loraConfig).name,
                contactKey = ContactKey.broadcast(index).value,
            )
        }
    }

    private suspend fun createWearableMessages(
        nodesMap: Map<Int, Node>,
        myNodeNum: Int?,
        limit: Int,
    ): Pair<String, List<WearableMessage>> {
        val (namespace, rows) =
            packetRepository.getRecentMessages(limit) { id ->
                NodeAddress.idToNum(id)?.let(nodesMap::get) ?: nodeRepository.getNode(id.orEmpty())
            }
        return namespace to
            rows.mapNotNull { (contactKeyValue, message) ->
                val contactKey = ContactKey(contactKeyValue)
                val address = contactKey.addressString
                val isBroadcast = contactKey.address is NodeAddress.Broadcast
                val nodeNum = NodeAddress.idToNum(address)
                if (!isBroadcast && nodeNum == myNodeNum) return@mapNotNull null

                val threadInfo =
                    if (isBroadcast) {
                        val name = "Channel ${contactKey.channel}"
                        name to name.take(2).uppercase()
                    } else {
                        val contactNode = nodeNum?.let(nodesMap::get)
                        (contactNode?.user?.long_name ?: address) to
                            (contactNode?.user?.short_name ?: UNKNOWN_SHORT_NAME)
                    }

                val watchSend = if (message.fromLocal) sendStore.requestForRow(myNodeNum ?: 0, message.uuid) else null
                if (watchSend?.second == false && message.status == MessageStatus.QUEUED) return@mapNotNull null

                WearableMessage(
                    uuid = message.uuid,
                    contactKey = contactKeyValue,
                    senderName = threadInfo.first,
                    senderShortName = threadInfo.second,
                    text = message.text,
                    isMe = message.fromLocal,
                    timestamp = message.receivedTime,
                    address = address.takeUnless { isBroadcast },
                    channelIndex = contactKey.channel,
                    status = message.status ?: MessageStatus.RECEIVED,
                    sendRequestId = watchSend?.first,
                )
            }
    }

    /** Deletes stored snapshots and clears the cache on reachable watches when connectivity is turned off. */
    private suspend fun clearWatchDataOnDisconnect() {
        syncMutex.withLock {
            if (watchPrefs.syncPrivacy.first().connectivityEnabled) return
            val dataCleared = clearWatchDataWithRetry()
            val reachableNodes =
                clients.findReachableWatchNodes(null, retryWhileSearching = false).onFailure {
                    failureLogger.log(WearableFailureLog.ConnectedNodeQuery, it)
                }

            val targetNodeIds = reachableNodes.getOrNull()?.map { it.id }.orEmpty()
            sendCategoryClears(WatchSyncCategory.entries, targetNodeIds)
            if (targetNodeIds.isNotEmpty()) sendSyncStatus(WatchSyncPaths.SYNC_FAILED, targetNodeIds)
            if (dataCleared) {
                watchSyncStateHolder.disconnected()
            } else {
                watchSyncStateHolder.syncFailed(WatchConnectionError.CleanupFailed)
            }
        }
    }

    private suspend fun clearWatchDataWithRetry(): Boolean {
        val categories = WatchSyncCategory.entries
        if (clearStoredCategories(categories)) return true
        delay(CLEANUP_RETRY_DELAY)
        return clearStoredCategories(categories)
    }

    private suspend fun clearStoredCategories(disabledCategories: List<WatchSyncCategory>): Boolean = disabledCategories
        .map { category ->
            val settings = watchPrefs.syncPrivacy.first()
            val version = settings.pendingRevocations[category] ?: settings.versions[category] ?: 0L
            val revoked =
                putSnapshot(
                    PutDataMapRequest.create(category.revocationPath).apply {
                        dataMap.putLong(WatchSyncPaths.TIMESTAMP_KEY, nowMillis)
                        dataMap.putLong(
                            WatchSyncPaths.PRIVACY_VERSION_KEY,
                            version,
                        )
                    },
                )
            val versionedRevoked =
                putSnapshot(
                    PutDataMapRequest.create(category.versionedRevocationPath(version)).apply {
                        dataMap.putString(WatchSyncPaths.PHONE_EPOCH_KEY, phoneEpoch)
                        dataMap.putLong(WatchSyncPaths.PRIVACY_VERSION_KEY, version)
                    },
                )
            val uri =
                Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).authority("*").path(category.dataPath).build()
            val dataCleared = safeCatching {
                clients.deleteDataItems(uri).awaitOrThrow(COMMAND_TIMEOUT, "Data Layer delete timed out")
            }
                .onFailure { failureLogger.log(WearableFailureLog.DataSynchronization, it) }
                .isSuccess
            val oldGenerationsCleared =
                settings.pendingRevocations[category]?.let { cutoff ->
                    clearOldGenerations(category, cutoff)
                } ?: true
            revoked && versionedRevoked && dataCleared && oldGenerationsCleared
        }
        .all { it }

    private suspend fun clearOldGenerations(category: WatchSyncCategory, cutoff: Long): Boolean = safeCatching {
        val prefix =
            Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).authority("*").path(category.snapshotPrefix).build()
        val items = clients.getDataItemUris(prefix).awaitOrThrow(COMMAND_TIMEOUT, "Data Layer query timed out")
        val stale = items.mapNotNull { uri ->
            val path = uri.path.orEmpty()
            val version = path.removePrefix(category.snapshotPrefix).toLongOrNull()
            if (path.startsWith(category.snapshotPrefix) && version != null && version <= cutoff) uri else null
        }
        stale.forEach { uri ->
            clients.deleteDataItems(uri).awaitOrThrow(COMMAND_TIMEOUT, "Data Layer delete timed out")
        }
    }
        .onFailure { failureLogger.log(WearableFailureLog.DataSynchronization, it) }
        .isSuccess

    /**
     * Live commands support older watches. Queuing these messages does not confirm that the watch cleared its cache.
     */
    private suspend fun sendCategoryClears(categories: List<WatchSyncCategory>, targetNodeIds: List<String>) {
        for (category in categories) {
            val command = json.encodeToString(category).encodeToByteArray()
            val settings = watchPrefs.syncPrivacy.first()
            val version = settings.pendingRevocations[category] ?: settings.versions[category] ?: 0L
            val versionedCommand =
                json.encodeToString(WatchSyncRevocation(category, version, phoneEpoch)).encodeToByteArray()
            for (nodeId in targetNodeIds) {
                safeCatching {
                    clients
                        .sendMessage(nodeId, WatchSyncPaths.VERSIONED_CLEAR, versionedCommand)
                        .awaitOrThrow(COMMAND_TIMEOUT, "Versioned clear-category command timed out")
                }
                    .onFailure { failureLogger.log(WearableFailureLog.MessageSynchronization, it) }
                safeCatching {
                    clients
                        .sendMessage(nodeId, WatchSyncPaths.CLEAR_CATEGORY, command)
                        .awaitOrThrow(COMMAND_TIMEOUT, "Clear-category command timed out")
                }
                    .onFailure { failureLogger.log(WearableFailureLog.MessageSynchronization, it) }
            }
        }
    }

    private suspend fun sendPayload(
        request: PutDataMapRequest,
        targetNodeIds: List<String>,
        settings: WatchSyncPrivacy,
        message: WatchSyncPayload,
    ): WatchConnectionError? {
        // The JSON envelope escapes the category JSON again, so check the live encoding before putting the DataItem.
        val bytes = json.encodeToString(message).encodeToByteArray()
        if (bytes.size > MAX_SNAPSHOT_MESSAGE_BYTES) return WatchConnectionError.SnapshotTooLarge
        val dataError = putPrivateSnapshot(request.asPutDataRequest(), settings)
        return if (dataError == WatchConnectionError.SnapshotTooLarge) {
            dataError
        } else {
            val messagesSent =
                targetNodeIds
                    .map {
                        safeCatching {
                            val task =
                                watchPrefs.withSyncPrivacy { current ->
                                    if (current == settings) {
                                        clients.sendMessage(it, WatchSyncPaths.VERSIONED_PAYLOAD, bytes)
                                    } else {
                                        null
                                    }
                                } ?: return@map false
                            watchForLatePublication(task, settings)
                            task.awaitOrThrow(SYNC_TIMEOUT, "Payload message send timed out")
                        }
                            .onFailure { failure ->
                                failureLogger.log(WearableFailureLog.MessageSynchronization, failure)
                            }
                            .isSuccess
                    }
                    .all { it }
            dataError ?: WatchConnectionError.SynchronizationFailed.takeUnless { messagesSent }
        }
    }

    private suspend fun putPrivateSnapshot(request: PutDataRequest, settings: WatchSyncPrivacy): WatchConnectionError? {
        return if ((request.data?.size ?: 0) > MAX_SNAPSHOT_DATA_BYTES) {
            WatchConnectionError.SnapshotTooLarge
        } else {
            safeCatching {
                val task =
                    watchPrefs.withSyncPrivacy { current ->
                        if (current == settings) clients.putDataItem(request.setUrgent()) else null
                    } ?: return WatchConnectionError.SynchronizationFailed
                watchForLatePublication(task, settings)
                task.awaitOrThrow(SYNC_TIMEOUT, "Data item send timed out")
            }
                .onFailure { failureLogger.log(WearableFailureLog.DataSynchronization, it) }
                .exceptionOrNull()
                ?.let { failure ->
                    if (failure is ApiException && failure.statusCode == WearableStatusCodes.DATA_ITEM_TOO_LARGE) {
                        WatchConnectionError.SnapshotTooLarge
                    } else {
                        WatchConnectionError.SynchronizationFailed
                    }
                }
        }
    }

    private fun watchForLatePublication(task: Task<*>, settings: WatchSyncPrivacy) {
        task.addOnCompleteListener(Executor { it.run() }) {
            scope.launch {
                safeCatching {
                    if (watchPrefs.syncPrivacy.first() != settings) repositoryInvalidations.trySend(Unit)
                }
                    .onFailure { failure -> failureLogger.log(WearableFailureLog.UnexpectedSynchronization, failure) }
            }
        }
    }

    private fun snapshot(
        category: WatchSyncCategory,
        key: String,
        payload: String,
        settings: WatchSyncPrivacy,
    ): PutDataMapRequest = PutDataMapRequest.create(category.snapshotPath(settings.versions[category] ?: 0L)).apply {
        dataMap.putString(key, payload)
        dataMap.putLong(WatchSyncPaths.TIMESTAMP_KEY, nowMillis)
        dataMap.putLong(WatchSyncPaths.SNAPSHOT_SEQUENCE_KEY, nextSnapshotSequence())
        dataMap.putString(WatchSyncPaths.PHONE_EPOCH_KEY, phoneEpoch)
        dataMap.putLong(WatchSyncPaths.PRIVACY_VERSION_KEY, settings.versions[category] ?: 0L)
        radioVersionFor(category, settings)?.let { dataMap.putLong(WatchSyncPaths.RADIO_VERSION_KEY, it) }
    }

    private fun radioVersionFor(category: WatchSyncCategory, settings: WatchSyncPrivacy): Long? =
        if (category == WatchSyncCategory.Nodes && settings.preferences.syncRadioStatus) {
            settings.versions[WatchSyncCategory.RadioStatus] ?: 0L
        } else {
            null
        }

    // Publications are serialized by syncMutex; persist before sending so process restarts do not reuse a sequence.
    private fun nextSnapshotSequence(): Long = synchronized(sequencePreferences) {
        val previous = sequencePreferences.getLong("sequence", 0L)
        check(previous < Long.MAX_VALUE) { "Watch snapshot sequence exhausted" }
        val next = maxOf(previous + 1, nowMillis)
        check(sequencePreferences.edit().putLong("sequence", next).commit()) {
            "Unable to save watch snapshot sequence"
        }
        next
    }

    private suspend fun putSnapshot(request: PutDataMapRequest, timeout: Duration = COMMAND_TIMEOUT): Boolean =
        safeCatching {
            clients
                .putDataItem(request.asPutDataRequest().setUrgent())
                .awaitOrThrow(timeout, "Data item send timed out")
        }
            .onFailure { failureLogger.log(WearableFailureLog.DataSynchronization, it) }
            .isSuccess

    private suspend fun sendSyncStatus(path: String, targetNodeIds: List<String>, requestId: String? = null): Boolean =
        sendSyncMessage(path, targetNodeIds, requestId?.encodeToByteArray())

    private suspend fun sendSyncMessage(path: String, targetNodeIds: List<String>, bytes: ByteArray?): Boolean =
        targetNodeIds
            .map { nodeId ->
                safeCatching {
                    clients
                        .sendMessage(nodeId, path, bytes)
                        .awaitOrThrow(COMMAND_TIMEOUT, "Sync status message timed out")
                }
                    .onFailure { failure -> failureLogger.log(WearableFailureLog.MessageSynchronization, failure) }
                    .isSuccess
            }
            .all { it }

    companion object {
        private const val KEY_NODES = "nodes_json"
        private const val KEY_MESSAGES = "messages_json"
        private const val KEY_CHANNELS = "channels_json"
        private const val KEY_QUICK_REPLIES = "quick_replies_json"
        private const val KEY_RADIO_STATUS = "radio_status_json"
        private const val UNKNOWN_SHORT_NAME = "??"

        // Play services exposes the DataMap bytes but not its internal request framing. Leave 1 KB of headroom.
        private const val MAX_SNAPSHOT_DATA_BYTES = 99_000
        private const val MAX_SNAPSHOT_MESSAGE_BYTES = 100_000

        // Five categories can each need cleanup and payload operations with individual timeouts.
        private val REQUEST_SYNC_TIMEOUT = 720.seconds
        private val CLEANUP_RETRY_DELAY = 1.seconds
    }
}

// Flush after a quiet period or a fixed maximum wait, whichever comes first.
// The caller still serializes publication and rechecks privacy when it runs.
private fun Flow<Unit>.debounceWithMaxWait(): Flow<Unit> = flow {
    coroutineScope {
        val signals = this@debounceWithMaxWait.conflate().produceIn(this)
        try {
            while (signals.receiveCatching().isSuccess) {
                var closed = false
                withTimeoutOrNull(REPOSITORY_SYNC_MAX_WAIT) {
                    var next = withTimeoutOrNull(REPOSITORY_SYNC_DEBOUNCE) { signals.receiveCatching() }
                    while (next != null && !next.isClosed) {
                        next = withTimeoutOrNull(REPOSITORY_SYNC_DEBOUNCE) { signals.receiveCatching() }
                    }
                    next?.exceptionOrNull()?.let { throw it }
                    closed = next?.isClosed == true
                }
                emit(Unit)
                if (closed) break
            }
        } finally {
            signals.cancel()
        }
    }
}

private val REPOSITORY_SYNC_DEBOUNCE = 750.milliseconds
private val REPOSITORY_SYNC_MAX_WAIT = 3.seconds

private val WatchConnectionState.isSynchronizationActive: Boolean
    get() = this == WatchConnectionState.CheckingConnection || this == WatchConnectionState.Syncing

private fun WatchSyncStateHolder.reportWearServicesUnavailableUnlessActive() {
    if (!state.value.connectionState.isSynchronizationActive) {
        syncFailed(WatchConnectionError.WearServicesUnavailable)
    }
}

private suspend fun WearableClients.findReachableWatchNodes(
    targetNodeId: String?,
    retryWhileSearching: Boolean,
): Result<List<DataLayerNode>> {
    val attempts = if (retryWhileSearching) MANUAL_CONNECTION_SEARCH_ATTEMPTS else 1
    repeat(attempts) { attempt ->
        val result = safeCatching {
            getCapability(WATCH_COMPANION_SYNC_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                .awaitOrThrow(CONNECTION_TIMEOUT, "Capability query timed out")
                .nodes
                .toList()
        }
        if (
            result.isFailure ||
            attempt == attempts - 1 ||
            result.getOrThrow().any { targetNodeId == null || it.id == targetNodeId }
        ) {
            return result
        }
        delay(MANUAL_CONNECTION_SEARCH_INTERVAL)
    }
    return Result.success(emptyList())
}

private const val MANUAL_CONNECTION_SEARCH_ATTEMPTS = 4
private val MANUAL_CONNECTION_SEARCH_INTERVAL = 1_250.milliseconds
private val CONNECTION_TIMEOUT = 5.seconds
private val COMMAND_TIMEOUT = 10.seconds
private val SYNC_TIMEOUT = 30.seconds
