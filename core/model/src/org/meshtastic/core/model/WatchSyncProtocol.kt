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
package org.meshtastic.core.model

import kotlinx.serialization.Serializable

/** Stable Data Layer paths shared by the phone and watch synchronization endpoints. */
object WatchSyncPaths {
    const val NODES = "/nodes"
    const val CHANNELS = "/channels"
    const val MESSAGES = "/messages"
    const val QUICK_REPLIES = "/quick_replies"
    const val RADIO_STATUS = "/radio_status"
    const val CLEAR_CATEGORY = "/clear_sync_category"
    const val CATEGORY_REVOCATION = "/watch_sync_revoked/"
    const val SNAPSHOT_PREFIX = "/watch_sync/v1/snapshot/"
    const val VERSIONED_PAYLOAD = "/watch_sync/v1/payload"
    const val VERSIONED_CLEAR = "/watch_sync/v1/clear"
    const val VERSIONED_ACK = "/watch_sync/v1/ack"
    const val VERSIONED_REVOCATION_PREFIX = "/watch_sync/v1/revocation/"
    const val SYNC_STARTED = "/sync_started"
    const val SYNC_COMPLETED = "/sync_completed"
    const val SYNC_FAILED = "/sync_failed"
    const val CONFIRM_PRIVACY = "/watch_sync/v2/confirm_privacy"
    const val REQUEST_WITH_COMPLETION = "/request_sync/v3"
    const val VERSIONED_COMPLETION = "/watch_sync/v3/completed"
    const val PHONE_EPOCH_KEY = "phone_epoch"
    const val RADIO_VERSION_KEY = "radio_version"
    const val TIMESTAMP_KEY = "timestamp"
    const val SNAPSHOT_SEQUENCE_KEY = "snapshot_sequence"
    const val MESSAGE_ROW_NAMESPACE_KEY = "message_row_namespace"

    /** Per-category privacy generation on both snapshots and revocation DataItems. */
    const val PRIVACY_VERSION_KEY = "privacy_version"
}

/** Independently clearable phone-to-watch synchronization categories. */
@Serializable
enum class WatchSyncCategory(val dataPath: String) {
    Nodes(WatchSyncPaths.NODES),
    Channels(WatchSyncPaths.CHANNELS),
    RecentMessages(WatchSyncPaths.MESSAGES),
    QuickReplies(WatchSyncPaths.QUICK_REPLIES),
    RadioStatus(WatchSyncPaths.RADIO_STATUS),
    ;

    val revocationPath: String
        get() = WatchSyncPaths.CATEGORY_REVOCATION + dataPath.removePrefix("/")

    val snapshotPrefix: String
        get() = WatchSyncPaths.SNAPSHOT_PREFIX + dataPath.removePrefix("/") + "/"

    fun snapshotPath(version: Long): String = snapshotPrefix + version

    fun versionedRevocationPath(version: Long): String =
        WatchSyncPaths.VERSIONED_REVOCATION_PREFIX + dataPath.removePrefix("/") + "/" + version
}

/** Versioned live payload; receivers must compare [version] with their persisted revocation watermark. */
@Serializable
data class WatchSyncPayload(
    val category: WatchSyncCategory,
    val version: Long,
    val payload: String,
    val sequence: Long? = null,
    val phoneEpoch: String? = null,
    val radioVersion: Long? = null,
    val messageRowNamespace: String? = null,
)

@Serializable
data class WatchSyncRevocation(val category: WatchSyncCategory, val version: Long, val phoneEpoch: String? = null)

/** Reply to a Data Layer request addressed to one phone. Never sent as an unsolicited message. */
@Serializable
data class WatchSyncConfirmation(
    val requestId: String,
    val phoneEpoch: String,
    val enabledVersions: Map<WatchSyncCategory, Long>,
    val pendingRevocations: Map<WatchSyncCategory, Long>,
    val lastSequence: Long = 0L,
    /** Present on phones that support the versioned completion request. */
    val connectivityEnabled: Boolean? = null,
)

@Serializable data class WatchSyncPublication(val version: Long, val sequence: Long)

/** Phone publication result. The receiver must verify privacy and local application separately. */
@Serializable
data class WatchSyncCompletion(
    val requestId: String,
    val phoneEpoch: String,
    val publications: Map<WatchSyncCategory, WatchSyncPublication>,
    val revocations: Map<WatchSyncCategory, Long>,
)

/** Privacy-bounded snapshot of the connected radio and its locally reported telemetry. */
@Serializable
data class WearableRadioStatus(
    val connected: Boolean,
    val batteryLevel: Int? = null,
    val voltage: Float? = null,
    val snr: Float? = null,
    val lastSeen: Long? = null,
    val temperature: Float? = null,
    val relativeHumidity: Float? = null,
)
