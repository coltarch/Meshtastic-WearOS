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

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.model.WatchSyncCategory
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WatchPrivacyStateTest {
    private val category = WatchSyncCategory.RecentMessages
    private val preferences by lazy {
        ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("privacy-state-test", Context.MODE_PRIVATE)
    }

    @Before
    fun reset() {
        preferences.edit().clear().commit()
    }

    @Test
    fun sequenceRejectsOlderAndUnsequencedSnapshotsAcrossRestart() {
        val state = WatchPrivacyState(preferences)
        assertTrue(state.acceptSnapshot(category, 4, 100))
        assertTrue(state.acceptSnapshot(category, 4, 100))
        assertTrue(state.acceptSnapshot(category, 4, 102))
        val restarted = WatchPrivacyState(preferences)
        assertFalse(restarted.acceptSnapshot(category, 4, 101))
        assertFalse(restarted.acceptSnapshot(category, 4, null))
        assertTrue(restarted.beginRevocation(category, 4))
        assertTrue(restarted.finishCleanup(category))
        assertFalse(restarted.acceptSnapshot(category, 4, 103))
        assertTrue(restarted.acceptSnapshot(category, 5, 103))
        assertFalse(restarted.acceptSnapshot(category, 4, 104))
    }

    @Test
    fun revocationSurvivesRestartAndRejectsStaleData() {
        val state = WatchPrivacyState(preferences)
        assertTrue(state.recordAccepted(category, 2))
        assertTrue(state.beginRevocation(category, 2))
        val restarted = WatchPrivacyState(preferences)
        assertFalse(restarted.allows(category, 2))
        assertFalse(restarted.allows(category, 3))
        assertTrue(restarted.finishCleanup(category))
        assertFalse(restarted.allows(category, 1))
        assertTrue(restarted.allows(category, 3))
    }

    @Test
    fun duplicateOrOlderRevocationDoesNotClearNewerGeneration() {
        val state = WatchPrivacyState(preferences)
        assertTrue(state.beginRevocation(category, 1))
        assertTrue(state.finishCleanup(category))
        assertTrue(state.recordAccepted(category, 3))
        assertTrue(state.beginRevocation(category, 1))
        assertTrue(state.beginRevocation(category, 2))
        assertTrue(state.finishCleanup(category))
        assertTrue(state.allows(category, 3))
        assertFalse(state.allows(category, 2))
    }

    @Test
    fun failedCleanupStaysPendingAcrossRestartAndDuplicates() {
        val state = WatchPrivacyState(preferences)
        assertTrue(state.recordAccepted(category, 4))
        assertTrue(state.beginRevocation(category, 4))
        // A cleanup exception leaves finishCleanup uncalled.
        val restarted = WatchPrivacyState(preferences)
        assertTrue(restarted.beginRevocation(category, 4))
        assertTrue(restarted.cleanupPending(category))
        assertFalse(restarted.allows(category, 5))
        assertTrue(restarted.finishCleanup(category))
        assertTrue(restarted.allows(category, 5))
    }

    @Test
    fun reorderedGenerationsAndCategoriesStayIndependent() {
        val state = WatchPrivacyState(preferences)
        assertTrue(state.recordAccepted(category, 7))
        assertFalse(state.allows(category, 6))
        assertTrue(state.beginRevocation(category, 5))
        assertTrue(state.finishCleanup(category))
        assertTrue(state.allows(category, 7))
        assertTrue(state.allows(WatchSyncCategory.QuickReplies, 0))
        assertTrue(state.beginRevocation(category, 7))
        assertFalse(state.allows(category, 7))
        assertTrue(state.finishCleanup(category))
        assertTrue(state.allows(category, 8))
    }
}
