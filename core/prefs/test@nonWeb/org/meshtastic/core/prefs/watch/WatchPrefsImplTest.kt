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
package org.meshtastic.core.prefs.watch

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.plus
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.prefs.di.WatchDataStore
import org.meshtastic.core.prefs.di.asWatchDataStore
import org.meshtastic.core.prefs.store.asPrefsStore
import org.meshtastic.core.repository.RecentMessageLimit
import org.meshtastic.core.repository.WatchSyncPreferences
import org.meshtastic.core.repository.WearOperatingMode
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class WatchPrefsImplTest {
    private lateinit var tmpDir: Path
    private lateinit var dataStore: WatchDataStore
    private lateinit var prefs: WatchPrefsImpl
    private lateinit var testScope: TestScope

    @BeforeTest
    fun setup() {
        val testDispatcher = UnconfinedTestDispatcher()
        testScope = TestScope(testDispatcher)
        tmpDir = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "watchPrefsTest-${Uuid.random()}"
        FileSystem.SYSTEM.createDirectories(tmpDir)
        dataStore =
            PreferenceDataStoreFactory.createWithPath(
                scope = testScope,
                produceFile = { tmpDir / "test.preferences_pb" },
            )
                .asPrefsStore()
                .asWatchDataStore()
        prefs =
            WatchPrefsImpl(
                dataStore,
                testScope.backgroundScope,
            )
    }

    @AfterTest
    fun tearDown() {
        testScope.cancel()
        FileSystem.SYSTEM.deleteRecursively(tmpDir)
    }

    @Test
    fun `synchronization is enabled by default`() = testScope.runTest {
        assertEquals(WearOperatingMode.COMPANION, prefs.operatingMode.value)
        assertEquals(WearOperatingMode.COMPANION, prefs.readOperatingMode())
        assertTrue(prefs.watchConnectivityEnabled.value)
        assertEquals(WatchSyncPreferences(), prefs.syncPreferences.value)
        assertFalse(prefs.highContrastModeEnabled.value)
        assertEquals(0L, prefs.syncRequest.value)
    }

    @Test
    fun `privacy snapshot reads persisted connectivity and categories together`() = testScope.runTest {
        dataStore.edit {
            it[WatchPrefsImpl.KEY_WATCH_CONNECTIVITY] = false
            it[WatchPrefsImpl.KEY_SYNC_NODES] = false
            it[WatchPrefsImpl.KEY_SYNC_MESSAGES] = false
        }
        val privacy = prefs.syncPrivacy.first()
        assertFalse(privacy.connectivityEnabled)
        assertFalse(privacy.preferences.syncNodes)
        assertFalse(privacy.preferences.syncRecentMessages)
        assertTrue(privacy.preferences.syncChannels)
    }

    @Test
    fun `revocation and versions survive preference instance recreation and re-enabling`() = testScope.runTest {
        val category = WatchSyncCategory.RecentMessages
        prefs.setSyncRecentMessagesEnabled(false)
        runCurrent()
        val revoked = prefs.syncPrivacy.first()
        assertEquals(1L, revoked.versions[category])
        assertEquals(0L, revoked.pendingRevocations[category])

        val restarted = WatchPrefsImpl(dataStore, backgroundScope)
        assertEquals(revoked, restarted.syncPrivacy.first())
        restarted.setSyncRecentMessagesEnabled(true)
        runCurrent()
        val reenabled = restarted.syncPrivacy.first()
        assertEquals(2L, reenabled.versions[category])
        assertEquals(0L, reenabled.pendingRevocations[category])

        restarted.setSyncRecentMessagesEnabled(false)
        runCurrent()
        val revokedAgain = restarted.syncPrivacy.first()
        assertEquals(3L, revokedAgain.versions[category])
        assertEquals(2L, revokedAgain.pendingRevocations[category])
    }

    @Test
    fun `changing the message limit invalidates the previous message snapshot`() = testScope.runTest {
        prefs.setRecentMessageLimit(RecentMessageLimit.FIFTY)
        runCurrent()
        val privacy = prefs.syncPrivacy.first()
        assertEquals(1L, privacy.versions[WatchSyncCategory.RecentMessages])
        assertEquals(0L, privacy.pendingRevocations[WatchSyncCategory.RecentMessages])
    }

    @Test
    fun `read failures do not escape eager collectors and privacy recovers`() = testScope.runTest {
        var failing = true
        val failingStore =
            object : WatchDataStore by dataStore {
                override val data = flow {
                    if (failing) throw IllegalStateException("read failed")
                    emitAll(dataStore.data)
                }
            }
        val recoveringPrefs = WatchPrefsImpl(failingStore, backgroundScope)
        runCurrent()
        assertFailsWith<IllegalStateException> { recoveringPrefs.syncPrivacy.first() }
        failing = false
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(recoveringPrefs.syncPrivacy.first().connectivityEnabled)
        assertEquals(WatchSyncPreferences(), recoveringPrefs.syncPreferences.value)
    }

    @Test
    fun `privacy edits wait until publication submission finishes`() = testScope.runTest {
        var editStarted = false
        val recordingStore =
            object : WatchDataStore by dataStore {
                override suspend fun edit(transform: (org.meshtastic.core.prefs.store.PrefsSnapshot.Editor) -> Unit) {
                    editStarted = true
                    dataStore.edit(transform)
                }
            }
        val guardedPrefs = WatchPrefsImpl(recordingStore, backgroundScope)
        guardedPrefs.withSyncPrivacy { privacy ->
            assertTrue(privacy.connectivityEnabled)
            guardedPrefs.setWatchConnectivityEnabled(false)
            assertFalse(editStarted)
        }
        runCurrent()
        assertTrue(editStarted)
        assertFalse(guardedPrefs.syncPrivacy.first().connectivityEnabled)
    }

    @Test
    fun `a queued privacy edit blocks publication before the edit starts`() = testScope.runTest {
        val pausedScope = backgroundScope + StandardTestDispatcher(testScheduler)
        val guardedPrefs = WatchPrefsImpl(dataStore, pausedScope)
        guardedPrefs.setWatchConnectivityEnabled(false)
        val allowed = guardedPrefs.withSyncPrivacy { it.connectivityEnabled }
        assertFalse(allowed)
        runCurrent()
        assertFalse(guardedPrefs.syncPrivacy.first().connectivityEnabled)
    }

    @Test
    fun `stored operating modes are restored`() = testScope.runTest {
        WearOperatingMode.entries.forEach { mode ->
            prefs.setOperatingModeAndWait(mode)

            assertEquals(
                mode.name,
                dataStore.data
                    .first {
                        it[WatchPrefsImpl.KEY_OPERATING_MODE] == mode.name
                    }[WatchPrefsImpl.KEY_OPERATING_MODE],
            )
            assertEquals(mode, prefs.operatingMode.first { it == mode })
            assertEquals(mode, prefs.readOperatingMode())
        }
    }

    @Test
    fun `unknown stored operating mode falls back to companion`() = testScope.runTest {
        prefs.setOperatingMode(WearOperatingMode.STANDALONE_RADIO)
        prefs.operatingMode.first { it == WearOperatingMode.STANDALONE_RADIO }

        dataStore.edit { it[WatchPrefsImpl.KEY_OPERATING_MODE] = "FUTURE_MODE" }
        dataStore.data.first { it[WatchPrefsImpl.KEY_OPERATING_MODE] == "FUTURE_MODE" }

        assertEquals(WearOperatingMode.COMPANION, WatchPrefsImpl.parseOperatingMode("FUTURE_MODE"))
        assertEquals(WearOperatingMode.COMPANION, prefs.readOperatingMode())
        assertEquals(WearOperatingMode.COMPANION, prefs.operatingMode.first { it == WearOperatingMode.COMPANION })
    }

    @Test
    fun `synchronization preferences persist updates`() = testScope.runTest {
        prefs.setWatchConnectivityEnabled(false)
        prefs.setSyncNodesEnabled(false)
        prefs.setSyncChannelsEnabled(false)
        prefs.setSyncRecentMessagesEnabled(false)
        prefs.setRecentMessageLimit(RecentMessageLimit.ONE_HUNDRED)
        prefs.setSyncQuickRepliesEnabled(false)
        prefs.setSyncRadioStatusEnabled(false)
        prefs.setHighContrastModeEnabled(true)

        assertEquals(
            false,
            dataStore.data
                .first {
                    it[WatchPrefsImpl.KEY_WATCH_CONNECTIVITY] == false
                }[WatchPrefsImpl.KEY_WATCH_CONNECTIVITY],
        )
        assertEquals(
            false,
            dataStore.data.first { it[WatchPrefsImpl.KEY_SYNC_NODES] == false }[WatchPrefsImpl.KEY_SYNC_NODES],
        )
        assertEquals(
            false,
            dataStore.data
                .first {
                    it[WatchPrefsImpl.KEY_SYNC_MESSAGES] == false
                }[WatchPrefsImpl.KEY_SYNC_MESSAGES],
        )
        dataStore.data.first { it[WatchPrefsImpl.KEY_SYNC_RADIO_STATUS] == false }

        assertEquals(
            WatchSyncPreferences(
                syncNodes = false,
                syncChannels = false,
                syncRecentMessages = false,
                recentMessageLimit = RecentMessageLimit.ONE_HUNDRED,
                syncQuickReplies = false,
                syncRadioStatus = false,
            ),
            prefs.syncPreferences.first { !it.hasEnabledCategory },
        )
        val restored =
            WatchPrefsImpl(
                dataStore,
                testScope.backgroundScope,
            )
        assertEquals(prefs.syncPreferences.value, restored.syncPreferences.first { !it.hasEnabledCategory })
        assertEquals(
            true,
            dataStore.data
                .first { it[WatchPrefsImpl.KEY_HIGH_CONTRAST_MODE] == true }[WatchPrefsImpl.KEY_HIGH_CONTRAST_MODE],
        )
    }

    @Test
    fun `invalid message limit falls back to twenty five`() = testScope.runTest {
        dataStore.edit { it[WatchPrefsImpl.KEY_MESSAGE_LIMIT] = "100" }
        assertEquals(
            RecentMessageLimit.ONE_HUNDRED,
            prefs.syncPreferences.first { it.recentMessageLimit == RecentMessageLimit.ONE_HUNDRED }.recentMessageLimit,
        )

        dataStore.edit { it[WatchPrefsImpl.KEY_MESSAGE_LIMIT] = "FUTURE_LIMIT" }
        dataStore.data.first { it[WatchPrefsImpl.KEY_MESSAGE_LIMIT] == "FUTURE_LIMIT" }

        assertEquals(
            RecentMessageLimit.TWENTY_FIVE,
            prefs.syncPreferences.first { it.recentMessageLimit == RecentMessageLimit.TWENTY_FIVE }.recentMessageLimit,
        )
    }

    @Test
    fun `each synchronization request advances the persisted generation`() = testScope.runTest {
        prefs.requestSync()
        prefs.requestSync()

        val stored = dataStore.data.first { it[WatchPrefsImpl.KEY_SYNC_REQUEST] == 2L }

        assertEquals(2L, stored[WatchPrefsImpl.KEY_SYNC_REQUEST])
        assertEquals(2L, prefs.syncRequest.first { it == 2L })
    }
}
