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
internal class WatchPrivacyState(private val preferences: SharedPreferences) {
    private fun key(category: WatchSyncCategory, suffix: String) = "${category.name}.$suffix"

    private fun retiredPhones(): Set<String> = preferences.getStringSet("retiredPhones", emptySet()).orEmpty()

    fun canReplacePhone(source: String, epoch: String): Boolean = source.isNotBlank() &&
        epoch.isNotBlank() &&
        source == preferences.getString("phoneSource", null) &&
        epoch !in retiredPhones() &&
        (failedReplacement || epoch != preferences.getString("phoneEpoch", null))

    /** Caller clears repositories and previews under the receive lock before changing namespaces. */
    fun replacePhone(source: String, epoch: String, clear: () -> Unit): Boolean {
        if (!canReplacePhone(source, epoch)) return false
        clear()
        val retired = retiredPhones() + setOfNotNull(preferences.getString("phoneEpoch", null)).minus(epoch)
        val editor = preferences.edit().putString("phoneEpoch", epoch).putStringSet("retiredPhones", retired)
        for (category in WatchSyncCategory.entries) {
            editor.remove(key(category, "revoked"))
            editor.remove(key(category, "cleanupPending"))
            editor.remove(key(category, "accepted"))
            editor.remove(key(category, "sequence"))
            editor.remove(key(category, "fingerprint"))
        }
        return editor.removeMessageNotificationCursor().commit().also { failedReplacement = !it }
    }

    fun phoneSource(): String? = preferences.getString("phoneSource", null)

    fun hasPhone(): Boolean = preferences.contains("phoneEpoch")

    fun bindsPhone(source: String, epoch: String): Boolean {
        val canBind = !hasPhone() || matchesPhone(source, epoch)
        if (!canBind || source.isBlank() || epoch.isBlank() || failedReplacement) return false
        return preferences.edit().putString("phoneSource", source).putString("phoneEpoch", epoch).commit()
    }

    fun matchesPhone(source: String, epoch: String?): Boolean = if (failedReplacement) {
        false
    } else if (hasPhone()) {
        epoch == preferences.getString("phoneEpoch", null) && source == preferences.getString("phoneSource", null)
    } else {
        // Legacy revocation records can protect upgraded watches before they receive a confirmation.
        epoch == null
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
        if (version < 0) return false
        val current = watermark(category)
        val needsCleanup = version > current
        val editor = preferences.edit()
        if (version >= accepted(category)) {
            editor.remove(key(category, "fingerprint"))
            if (category == WatchSyncCategory.RecentMessages) editor.removeMessageNotificationCursor()
        }
        return editor
            // Retry the disk write even for duplicates: commit() can fail after updating the in-memory map.
            .putLong(key(category, "revoked"), maxOf(current, version))
            .putBoolean(key(category, "cleanupPending"), cleanupPending(category) || needsCleanup)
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
    }
}
