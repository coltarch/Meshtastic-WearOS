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
internal class WatchPrivacyState(private val preferences: SharedPreferences) {
    private fun key(category: WatchSyncCategory, suffix: String) = "${category.name}.$suffix"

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

    /** Persist before applying; equal sequences may replay to restore volatile repositories after restart. */
    fun acceptSnapshot(
        category: WatchSyncCategory,
        version: Long,
        sequence: Long?,
        fingerprint: String? = null,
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
        return preferences
            .edit()
            .putLong(key(category, "accepted"), version)
            .putLong(key(category, "sequence"), sequence ?: -1L)
            .putString(key(category, "fingerprint"), fingerprint)
            .commit()
    }

    /** Persist before clearing so a crash cannot make old payloads acceptable again. */
    fun beginRevocation(category: WatchSyncCategory, version: Long): Boolean {
        if (version < 0) return false
        val current = watermark(category)
        val needsCleanup = version > current
        val editor = preferences.edit()
        if (version >= accepted(category)) editor.remove(key(category, "fingerprint"))
        return editor
            // Retry the disk write even for duplicates: commit() can fail after updating the in-memory map.
            .putLong(key(category, "revoked"), maxOf(current, version))
            .putBoolean(key(category, "cleanupPending"), cleanupPending(category) || needsCleanup)
            .commit()
    }

    fun finishCleanup(category: WatchSyncCategory): Boolean =
        preferences.edit().putBoolean(key(category, "cleanupPending"), false).commit()
}
