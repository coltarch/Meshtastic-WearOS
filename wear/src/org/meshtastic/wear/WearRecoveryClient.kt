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
package org.meshtastic.wear

import android.content.Context
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncConfirmation
import org.meshtastic.core.model.WatchSyncPaths
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.model.WatchSyncPublication
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

internal enum class SnapshotState {
    Applied,
    Cleared,
}

/** Tracks only data applied in this process. No private payload is persisted by the watch. */
internal object WearRecoveryClient {
    private data class Applied(val epoch: String?, val version: Long, val sequence: Long)

    // Absent means unknown. A clear still counts as missing for recovery, but the UI can explain it.
    private val applied = MutableStateFlow<Map<WatchSyncCategory, Applied?>>(emptyMap())
    val snapshotStates = applied.map { it.states() }.distinctUntilChanged()

    fun currentSnapshotStates() = applied.value.states()

    private fun Map<WatchSyncCategory, Applied?>.states() = mapValues {
        if (it.value == null) SnapshotState.Cleared else SnapshotState.Applied
    }

    private val json = Json { ignoreUnknownKeys = true }

    fun applied(snapshot: WatchSyncPayload) {
        val sequence = requireNotNull(snapshot.sequence)
        applied.update { it + (snapshot.category to Applied(snapshot.phoneEpoch, snapshot.version, sequence)) }
    }

    fun covers(epoch: String, publications: Map<WatchSyncCategory, WatchSyncPublication>): Boolean {
        val current = applied.value
        return publications.all { (category, publication) ->
            val snapshot = current[category]
            snapshot != null &&
                snapshot.epoch == epoch &&
                snapshot.version == publication.version &&
                snapshot.sequence >= publication.sequence
        }
    }

    fun clear() {
        applied.value = emptyMap()
    }

    fun cleared(category: WatchSyncCategory) {
        applied.update { it + (category to null) }
    }

    suspend fun recover(
        findPhone: suspend () -> String?,
        confirm: suspend (String) -> WatchSyncConfirmation?,
        synchronize: suspend () -> Unit,
        unavailable: () -> Unit = {},
        syncVerified: () -> Boolean = { false },
    ) {
        var epoch: String? = null
        var sequenceFloor = 0L
        while (currentCoroutineContext().isActive) {
            val source = findPhone()
            val grant = source?.let { confirm(it) }
            if (grant?.connectivityEnabled == true && grant.enabledVersions.isEmpty()) {
                synchronize()
                if (syncVerified()) return
            } else if (grant != null && grant.enabledVersions.isNotEmpty()) {
                if (epoch != grant.phoneEpoch) {
                    epoch = grant.phoneEpoch
                    sequenceFloor = grant.lastSequence
                }
                val hydrated =
                    grant.enabledVersions.all { (category, version) ->
                        val snapshot = applied.value[category]
                        snapshot != null &&
                            snapshot.epoch == epoch &&
                            snapshot.version == version &&
                            snapshot.sequence > sequenceFloor
                    }
                if (hydrated && (grant.connectivityEnabled == null || syncVerified())) return
                synchronize()
            } else {
                unavailable()
            }
            delay(RETRY_DELAY)
        }
    }

    suspend fun confirm(context: Context, source: String): WatchSyncConfirmation? = try {
        withTimeoutOrNull(CONFIRM_TIMEOUT) {
            val id = UUID.randomUUID().toString()
            val bytes =
                Wearable.getMessageClient(context)
                    .sendRequest(source, WatchSyncPaths.CONFIRM_PRIVACY, id.encodeToByteArray())
                    .await()
            json
                .decodeFromString<WatchSyncConfirmation>(bytes.decodeToString(throwOnInvalidSequence = true))
                .takeIf { it.requestId == id }
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (@Suppress("TooGenericExceptionCaught") _: Exception) {
        null
    }

    private val CONFIRM_TIMEOUT = 5.seconds
    private val RETRY_DELAY = 30.seconds
}
