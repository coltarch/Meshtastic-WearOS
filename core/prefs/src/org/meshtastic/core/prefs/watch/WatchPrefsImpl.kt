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
@file:Suppress("TooManyFunctions")

package org.meshtastic.core.prefs.watch

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.meshtastic.core.common.util.safeCatching
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.prefs.di.WatchDataStore
import org.meshtastic.core.prefs.store.PrefsSnapshot
import org.meshtastic.core.prefs.store.booleanPrefsKey
import org.meshtastic.core.prefs.store.longPrefsKey
import org.meshtastic.core.prefs.store.stringPrefsKey
import org.meshtastic.core.repository.RecentMessageLimit
import org.meshtastic.core.repository.WatchPrefs
import org.meshtastic.core.repository.WatchPrivacySaveState
import org.meshtastic.core.repository.WatchSyncPreferences
import org.meshtastic.core.repository.WatchSyncPrivacy
import org.meshtastic.core.repository.WearOperatingMode
import org.meshtastic.core.repository.toSyncPlan
import kotlin.time.Duration.Companion.seconds

class WatchPrefsImpl(private val dataStore: WatchDataStore, private val scope: CoroutineScope) : WatchPrefs {
    private val privacyMutex = Mutex()
    private val submissionLock = SynchronizedObject()

    // Keep unsaved edits in submission order, including the failed head, until DataStore commits them.
    // The queue is process-local. After process death, only the last committed privacy snapshot is available.
    private val privacyEdits = ArrayDeque<(PrefsSnapshot.Editor) -> Unit>()
    private val privacySaveStateMutable = MutableStateFlow(WatchPrivacySaveState.Idle)
    override val privacySaveState = privacySaveStateMutable.asStateFlow()

    override suspend fun <T> withSyncPrivacy(block: (WatchSyncPrivacy) -> T): T = privacyMutex.withLock {
        val settings = syncPrivacy.first()
        synchronized(submissionLock) {
            block(if (privacyEdits.isEmpty()) settings else settings.copy(connectivityEnabled = false))
        }
    }

    private fun editPrivacy(transform: (PrefsSnapshot.Editor) -> Unit) {
        val startSaving =
            synchronized(submissionLock) {
                privacyEdits.addLast(transform)
                startPrivacySaveIf(WatchPrivacySaveState.Idle)
            }
        if (startSaving) savePrivacyEdits()
    }

    override fun retryPrivacySave() {
        val startSaving = synchronized(submissionLock) { startPrivacySaveIf(WatchPrivacySaveState.Failed) }
        if (startSaving) savePrivacyEdits()
    }

    // Called with submissionLock held.
    private fun startPrivacySaveIf(expected: WatchPrivacySaveState): Boolean {
        if (privacySaveStateMutable.value != expected) return false
        privacySaveStateMutable.value = WatchPrivacySaveState.Saving
        return true
    }

    private fun savePrivacyEdits() {
        var writeFailed = false
        scope
            .launch {
                while (!writeFailed) {
                    val edit = synchronized(submissionLock) { privacyEdits.firstOrNull() } ?: break
                    privacyMutex.withLock {
                        ensureActive()
                        if (safeCatching { persistPrivacyEdit(edit) }.isSuccess) {
                            synchronized(submissionLock) { privacyEdits.removeFirst() }
                        } else {
                            writeFailed = true
                        }
                    }
                }
            }
            .invokeOnCompletion { cause ->
                // This also handles cancellation before the coroutine starts or while it waits for the mutex.
                val resumeSaving =
                    synchronized(submissionLock) {
                        when {
                            privacyEdits.isEmpty() -> {
                                privacySaveStateMutable.value = WatchPrivacySaveState.Idle
                                false
                            }

                            writeFailed || cause != null -> {
                                privacySaveStateMutable.value = WatchPrivacySaveState.Failed
                                false
                            }

                            // A submission arrived after the worker saw an empty queue.
                            else -> true
                        }
                    }
                if (resumeSaving) savePrivacyEdits()
            }
    }

    private suspend fun persistPrivacyEdit(transform: (PrefsSnapshot.Editor) -> Unit) {
        dataStore.edit { editor ->
            val before = parsePrivacy(editor)
            transform(editor)
            val after = parsePrivacy(editor)
            val beforeEnabled = enabledCategories(before)
            val afterEnabled = enabledCategories(after)
            for (category in WatchSyncCategory.entries) {
                val changed = (category in beforeEnabled) != (category in afterEnabled)
                // Node payloads also contain radio telemetry when radio status is enabled.
                val nodeTelemetryChanged =
                    category == WatchSyncCategory.Nodes &&
                        before.preferences.syncRadioStatus != after.preferences.syncRadioStatus
                val messageLimitChanged =
                    category == WatchSyncCategory.RecentMessages &&
                        before.preferences.recentMessageLimit != after.preferences.recentMessageLimit
                if (changed || nodeTelemetryChanged || messageLimitChanged) {
                    val versionKey = versionKey(category)
                    val version = editor[versionKey] ?: 0L
                    check(version < Long.MAX_VALUE) { "Watch privacy version exhausted" }
                    editor[versionKey] = version + 1
                    if (
                        category in beforeEnabled &&
                        (category !in afterEnabled || nodeTelemetryChanged || messageLimitChanged)
                    ) {
                        editor[pendingKey(category)] = version
                    }
                }
            }
        }
    }

    override val operatingMode: StateFlow<WearOperatingMode> =
        dataStore.data
            .map { preferences -> parseOperatingMode(preferences[KEY_OPERATING_MODE]) }
            .retryRead()
            .stateIn(scope, SharingStarted.Eagerly, DEFAULT_OPERATING_MODE)

    private fun <T> Flow<T>.retryRead(): Flow<T> = retryWhen { _, _ ->
        delay(1.seconds)
        true
    }

    override fun setOperatingMode(mode: WearOperatingMode) {
        scope.launch { dataStore.edit { it[KEY_OPERATING_MODE] = mode.name } }
    }

    override suspend fun readOperatingMode(): WearOperatingMode =
        parseOperatingMode(dataStore.data.first()[KEY_OPERATING_MODE])

    override suspend fun setOperatingModeAndWait(mode: WearOperatingMode) {
        dataStore.edit { it[KEY_OPERATING_MODE] = mode.name }
    }

    override val watchConnectivityEnabled: StateFlow<Boolean> =
        dataStore.data
            .map { it[KEY_WATCH_CONNECTIVITY] ?: DEFAULT_WATCH_CONNECTIVITY_ENABLED }
            .retryRead()
            .stateIn(scope, SharingStarted.Eagerly, DEFAULT_WATCH_CONNECTIVITY_ENABLED)

    override fun setWatchConnectivityEnabled(enabled: Boolean) {
        editPrivacy { it[KEY_WATCH_CONNECTIVITY] = enabled }
    }

    override val syncPreferences: StateFlow<WatchSyncPreferences> =
        dataStore.data
            .map(::parseSyncPreferences)
            .retryRead()
            .stateIn(scope, SharingStarted.Eagerly, DEFAULT_SYNC_PREFERENCES)

    override val syncPrivacy = dataStore.data.map(::parsePrivacy)

    private fun parsePrivacy(preferences: PrefsSnapshot): WatchSyncPrivacy = WatchSyncPrivacy(
        connectivityEnabled = preferences[KEY_WATCH_CONNECTIVITY] ?: DEFAULT_WATCH_CONNECTIVITY_ENABLED,
        preferences = parseSyncPreferences(preferences),
        versions = WatchSyncCategory.entries.associateWith { preferences[versionKey(it)] ?: 0L },
        pendingRevocations =
        WatchSyncCategory.entries
            .mapNotNull { category ->
                preferences[pendingKey(category)]?.let { category to it }
            }
            .toMap(),
    )

    private fun enabledCategories(privacy: WatchSyncPrivacy): Set<WatchSyncCategory> =
        if (privacy.connectivityEnabled) privacy.preferences.toSyncPlan().enabledCategories.toSet() else emptySet()

    private fun parseSyncPreferences(preferences: PrefsSnapshot): WatchSyncPreferences = WatchSyncPreferences(
        syncNodes = preferences[KEY_SYNC_NODES] ?: DEFAULT_SYNC_PREFERENCES.syncNodes,
        syncChannels = preferences[KEY_SYNC_CHANNELS] ?: DEFAULT_SYNC_PREFERENCES.syncChannels,
        syncRecentMessages = preferences[KEY_SYNC_MESSAGES] ?: DEFAULT_SYNC_PREFERENCES.syncRecentMessages,
        recentMessageLimit = RecentMessageLimit.fromStoredValue(preferences[KEY_MESSAGE_LIMIT]),
        syncQuickReplies = preferences[KEY_SYNC_QUICK_REPLIES] ?: DEFAULT_SYNC_PREFERENCES.syncQuickReplies,
        syncRadioStatus = preferences[KEY_SYNC_RADIO_STATUS] ?: DEFAULT_SYNC_PREFERENCES.syncRadioStatus,
    )

    override fun setSyncNodesEnabled(enabled: Boolean) {
        editPrivacy { it[KEY_SYNC_NODES] = enabled }
    }

    override fun setSyncChannelsEnabled(enabled: Boolean) {
        editPrivacy { it[KEY_SYNC_CHANNELS] = enabled }
    }

    override fun setSyncRecentMessagesEnabled(enabled: Boolean) {
        editPrivacy { it[KEY_SYNC_MESSAGES] = enabled }
    }

    override fun setRecentMessageLimit(limit: RecentMessageLimit) {
        editPrivacy { it[KEY_MESSAGE_LIMIT] = limit.count.toString() }
    }

    override fun setSyncQuickRepliesEnabled(enabled: Boolean) {
        editPrivacy { it[KEY_SYNC_QUICK_REPLIES] = enabled }
    }

    override fun setSyncRadioStatusEnabled(enabled: Boolean) {
        editPrivacy { it[KEY_SYNC_RADIO_STATUS] = enabled }
    }

    override val highContrastModeEnabled: StateFlow<Boolean> =
        dataStore.data
            .map { it[KEY_HIGH_CONTRAST_MODE] ?: DEFAULT_HIGH_CONTRAST_MODE_ENABLED }
            .retryRead()
            .stateIn(scope, SharingStarted.Eagerly, DEFAULT_HIGH_CONTRAST_MODE_ENABLED)

    override fun setHighContrastModeEnabled(enabled: Boolean) {
        scope.launch { dataStore.edit { it[KEY_HIGH_CONTRAST_MODE] = enabled } }
    }

    override val syncRequest: StateFlow<Long> =
        dataStore.data
            .map { it[KEY_SYNC_REQUEST] ?: INITIAL_SYNC_REQUEST }
            .retryRead()
            .stateIn(scope, SharingStarted.Eagerly, INITIAL_SYNC_REQUEST)

    override fun requestSync() {
        scope.launch {
            dataStore.edit { preferences ->
                preferences[KEY_SYNC_REQUEST] = (preferences[KEY_SYNC_REQUEST] ?: INITIAL_SYNC_REQUEST) + 1
            }
        }
    }

    override val lastSuccessfulSyncMillis: StateFlow<Long?> =
        dataStore.data.map { it[KEY_LAST_SUCCESSFUL_SYNC] }.retryRead().stateIn(scope, SharingStarted.Eagerly, null)

    override suspend fun setLastSuccessfulSyncMillis(timestampMillis: Long) {
        dataStore.edit { it[KEY_LAST_SUCCESSFUL_SYNC] = timestampMillis }
    }

    companion object {
        private fun versionKey(category: WatchSyncCategory) = longPrefsKey("watch_privacy_version_${category.name}")

        private fun pendingKey(category: WatchSyncCategory) = longPrefsKey("watch_privacy_pending_${category.name}")

        internal val DEFAULT_OPERATING_MODE = WearOperatingMode.COMPANION
        const val DEFAULT_WATCH_CONNECTIVITY_ENABLED = true
        internal val DEFAULT_SYNC_PREFERENCES = WatchSyncPreferences()
        const val DEFAULT_HIGH_CONTRAST_MODE_ENABLED = false
        const val INITIAL_SYNC_REQUEST = 0L

        internal val KEY_OPERATING_MODE = stringPrefsKey("wear_operating_mode")

        // Keep the existing key so users retain their preference after the setting becomes a connectivity control.
        internal val KEY_WATCH_CONNECTIVITY = booleanPrefsKey("watch_push_enabled")
        internal val KEY_SYNC_NODES = booleanPrefsKey("watch_sync_nodes")
        internal val KEY_SYNC_CHANNELS = booleanPrefsKey("watch_sync_channels")
        internal val KEY_SYNC_MESSAGES = booleanPrefsKey("watch_sync_messages")
        internal val KEY_MESSAGE_LIMIT = stringPrefsKey("watch_message_limit")
        internal val KEY_SYNC_QUICK_REPLIES = booleanPrefsKey("watch_sync_quick_replies")
        internal val KEY_SYNC_RADIO_STATUS = booleanPrefsKey("watch_sync_radio_status")
        internal val KEY_HIGH_CONTRAST_MODE = booleanPrefsKey("watch_high_contrast_mode")
        internal val KEY_SYNC_REQUEST = longPrefsKey("watch_sync_request")
        internal val KEY_LAST_SUCCESSFUL_SYNC = longPrefsKey("watch_last_successful_sync")

        internal fun parseOperatingMode(storedValue: String?): WearOperatingMode =
            WearOperatingMode.entries.firstOrNull { it.name == storedValue } ?: DEFAULT_OPERATING_MODE
    }
}
