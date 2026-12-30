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

import android.content.SharedPreferences
import org.meshtastic.core.model.WatchSyncCategory

/** Durable generation and cleanup state. Callers serialize access with payload processing. */
@Suppress("TooManyFunctions") // A phone identity and its category watermarks are committed together.
internal class WatchPrivacyState(
    private val preferences: SharedPreferences,
    private val hasLegacyClears: () -> Boolean = { false },
) {
    private fun namespace(source: String, epoch: String): String = "phone:${source.length}:$source:$epoch:"

    private fun key(category: WatchSyncCategory, suffix: String) =
        preferences.getString("phoneNamespace", null).orEmpty() + "${category.name}.$suffix"

    private fun retiredPhones(): Set<String> = preferences.getStringSet("retiredPhones", emptySet()).orEmpty()

    private fun hasLegacyState(): Boolean = hasLegacyClears() ||
        WatchSyncCategory.entries.any {
            watermark(it) >= 0 || accepted(it) >= 0 || cleanupPending(it)
        }

    fun canReplacePhone(source: String, epoch: String): Boolean {
        if (source.isBlank() || epoch.isBlank() || epoch in retiredPhones()) return false
        val currentSource = phoneSource()
        return if (currentSource == null) {
            hasLegacyState()
        } else {
            currentSource == source && (failedReplacement || epoch != preferences.getString("phoneEpoch", null))
        }
    }

    /** Caller clears repositories and previews under the receive lock before switching namespaces. */
    fun replacePhone(source: String, epoch: String, clear: () -> Unit): Boolean {
        if (!canReplacePhone(source, epoch)) return false
        clear()
        val previousEpoch = preferences.getString("phoneEpoch", null)
        val retired = retiredPhones() + setOfNotNull(previousEpoch).minus(epoch)
        val editor = binding(source, epoch).putStringSet("retiredPhones", retired)
        if (previousEpoch != epoch) {
            for (category in WatchSyncCategory.entries) {
                editor.remove(key(category, "accepted"))
                editor.remove(key(category, "sequence"))
                editor.remove(key(category, "fingerprint"))
            }
        }
        // Preserve legacy and retired watermarks; a new binding starts a fresh notification baseline.
        return editor.removeMessageNotificationCursor().commit().also { failedReplacement = !it }
    }

    fun phoneSource(): String? = preferences.getString("phoneSource", null)

    /** Failed commits may have changed the in-memory preferences without persisting the binding. */
    fun canUsePhoneBinding(): Boolean = !failedReplacement && !failedInitialBinding

    fun bindsPhone(source: String, epoch: String): Boolean {
        if (source.isBlank() || epoch.isBlank() || failedReplacement) return false
        return if (phoneSource() != null) {
            matchesPhone(source, epoch) &&
                (!failedInitialBinding || binding(source, epoch).commit().also { failedInitialBinding = !it })
        } else {
            !hasLegacyState() && binding(source, epoch).commit().also { failedInitialBinding = !it }
        }
    }

    private fun binding(source: String, epoch: String): SharedPreferences.Editor = preferences
        .edit()
        .putString("phoneSource", source)
        .putString("phoneEpoch", epoch)
        .putString("phoneNamespace", namespace(source, epoch))

    fun matchesPhone(source: String, epoch: String?): Boolean = !failedReplacement &&
        epoch != null &&
        source == phoneSource() &&
        epoch == preferences.getString("phoneEpoch", null)

    /** A tagged clear can arrive before the user confirms this installation or before its first snapshot. */
    fun rememberRevocation(source: String, epoch: String, category: WatchSyncCategory, version: Long): Boolean {
        val paired = phoneSource()
        val otherPeer = paired != null && paired != source
        if (source.isBlank() || epoch.isBlank() || epoch in retiredPhones() || otherPeer) {
            return true
        }
        val prefix = namespace(source, epoch) + category.name
        return persistRevocation(version, "$prefix.revoked", "$prefix.cleanupPending")
    }

    fun watermark(category: WatchSyncCategory): Long = preferences.getLong(key(category, "revoked"), -1L)

    fun accepted(category: WatchSyncCategory): Long = preferences.getLong(key(category, "accepted"), -1L)

    fun cleanupPending(category: WatchSyncCategory): Boolean =
        preferences.getBoolean(key(category, "cleanupPending"), false)

    fun allows(category: WatchSyncCategory, version: Long): Boolean =
        version >= 0 && version > watermark(category) && version >= accepted(category) && !cleanupPending(category)

    fun recordAccepted(category: WatchSyncCategory, version: Long): Boolean {
        if (!allows(category, version)) return false
        return preferences.edit().putLong(key(category, "accepted"), version).commit()
    }

    fun messageNotificationState(): MessageNotificationState? {
        if (!preferences.contains(MESSAGE_CURSOR_ID)) return null
        return MessageNotificationState(
            preferences.getString(MESSAGE_NAMESPACE, null),
            MessageNotificationCursor(
                preferences.getLong(MESSAGE_CURSOR_TIME, Long.MIN_VALUE),
                preferences.getLong(MESSAGE_CURSOR_ID, Long.MIN_VALUE),
            ),
            pendingNotificationIds().mapNotNull(String::toLongOrNull).toSet(),
        )
    }

    fun messageNotificationScope(namespace: String?): String = "${preferences.getString(
        "phoneEpoch",
        null,
    )}/${accepted(WatchSyncCategory.RecentMessages)}/${namespace.orEmpty()}"

    fun completeMessageNotifications(ids: Set<Long>) {
        val pending = pendingNotificationIds()
        val remaining = pending - ids.map(Long::toString).toSet()
        if (remaining != pending) preferences.edit().putStringSet(MESSAGE_PENDING_IDS, remaining).commit()
    }

    private fun pendingNotificationIds() = preferences.getStringSet(MESSAGE_PENDING_IDS, emptySet()).orEmpty()

    fun resetMessageNotificationCursor() {
        preferences.edit().removeMessageNotificationCursor().commit()
    }

    /** Persist before applying; equal sequences may replay to restore volatile repositories after restart. */
    fun acceptSnapshot(
        category: WatchSyncCategory,
        version: Long,
        sequence: Long?,
        fingerprint: String? = null,
        messageState: MessageNotificationState? = null,
    ): Boolean {
        val previous = preferences.getLong(key(category, "sequence"), -1L)
        val previousFingerprint = preferences.getString(key(category, "fingerprint"), null)
        val invalidSequence = sequence != null && sequence < 0
        val staleSequence = version == accepted(category) && previous >= 0 && (sequence == null || sequence < previous)
        val conflictingReplay =
            version == accepted(category) &&
                sequence != null &&
                sequence == previous &&
                previousFingerprint != null &&
                fingerprint != previousFingerprint
        if (!allows(category, version) || invalidSequence || staleSequence || conflictingReplay) return false
        val editor =
            preferences
                .edit()
                .putLong(key(category, "accepted"), version)
                .putLong(key(category, "sequence"), sequence ?: -1L)
                .putString(key(category, "fingerprint"), fingerprint)
        if (messageState != null) {
            editor
                .putLong(MESSAGE_CURSOR_TIME, messageState.cursor.timestamp)
                .putLong(MESSAGE_CURSOR_ID, messageState.cursor.uuid)
                .putString(MESSAGE_NAMESPACE, messageState.namespace)
                .putStringSet(MESSAGE_PENDING_IDS, messageState.pendingIds.map(Long::toString).toSet())
        }
        return editor.commit()
    }

    /** Persist before clearing so a crash cannot make old payloads acceptable again. */
    fun beginRevocation(category: WatchSyncCategory, version: Long): Boolean {
        val editor = preferences.edit()
        if (version >= accepted(category)) {
            editor.remove(key(category, "fingerprint"))
            if (category == WatchSyncCategory.RecentMessages) editor.removeMessageNotificationCursor()
        }
        return persistRevocation(version, key(category, "revoked"), key(category, "cleanupPending"), editor)
    }

    private fun persistRevocation(
        version: Long,
        watermarkKey: String,
        cleanupKey: String,
        editor: SharedPreferences.Editor = preferences.edit(),
    ): Boolean {
        if (version < 0) return false
        val current = preferences.getLong(watermarkKey, -1L)
        // Retry the disk write even for duplicates: commit() can fail after updating the in-memory map.
        return editor
            .putLong(watermarkKey, maxOf(current, version))
            .putBoolean(cleanupKey, preferences.getBoolean(cleanupKey, false) || version > current)
            .commit()
    }

    fun finishCleanup(category: WatchSyncCategory): Boolean =
        preferences.edit().putBoolean(key(category, "cleanupPending"), false).commit()

    private fun SharedPreferences.Editor.removeMessageNotificationCursor() =
        remove(MESSAGE_CURSOR_TIME).remove(MESSAGE_CURSOR_ID).remove(MESSAGE_NAMESPACE).remove(MESSAGE_PENDING_IDS)

    private companion object {
        const val MESSAGE_CURSOR_TIME = "RecentMessages.notificationTime"
        const val MESSAGE_CURSOR_ID = "RecentMessages.notificationId"
        const val MESSAGE_NAMESPACE = "RecentMessages.notificationNamespace"
        const val MESSAGE_PENDING_IDS = "RecentMessages.pendingNotificationIds"

        // commit() can update the in-memory preferences even when the disk write fails.
        var failedReplacement = false
        var failedInitialBinding = false
    }
}
