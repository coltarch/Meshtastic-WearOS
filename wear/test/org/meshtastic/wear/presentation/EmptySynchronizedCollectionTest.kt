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
package org.meshtastic.wear.presentation

import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.MaterialTheme
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.common.ContextServices
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WatchSyncPayload
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.getString
import org.meshtastic.core.resources.node_unavailable
import org.meshtastic.core.resources.retry
import org.meshtastic.core.resources.wear_phone_sync_unavailable
import org.meshtastic.core.resources.wear_sync_in_progress
import org.meshtastic.wear.WearRecoveryClient
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
@RunWith(WearComposeTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "en-rUS")
class EmptySynchronizedCollectionTest {
    @Before
    fun setUp() {
        ContextServices.app = ApplicationProvider.getApplicationContext()
        shadowOf(ContextServices.app.packageManager)
            .addActivityIfNotPresent(ComponentName(ContextServices.app, ComponentActivity::class.java))
        WearRecoveryClient.clear()
    }

    @After
    fun tearDown() = WearRecoveryClient.clear()

    @Test
    fun missingNodeShowsSyncProgressAndPhoneRetryBeforeUnavailable() = runComposeUiTest {
        val repository = WearableNodeRepository()
        val state = mutableStateOf<WearCompanionSyncState>(WearCompanionSyncState.Loading)
        var retries = 0
        setContent {
            MaterialTheme {
                NodeDetailsScreen(
                    nodeNum = 404,
                    onOpenOnPhone = {},
                    repository = repository,
                    syncState = state.value,
                    onRetry = { retries++ },
                )
            }
        }

        onNodeWithText(getString(Res.string.wear_sync_in_progress)).assertIsDisplayed()
        onNodeWithText(getString(Res.string.node_unavailable)).assertDoesNotExist()
        runOnIdle { state.value = WearCompanionSyncState.PhoneUnavailable }
        onNodeWithText(getString(Res.string.wear_phone_sync_unavailable)).assertIsDisplayed()
        onNodeWithText(getString(Res.string.node_unavailable)).assertDoesNotExist()
        onNodeWithText(getString(Res.string.retry)).performClick()
        runOnIdle {
            assertEquals(1, retries)
            state.value = WearCompanionSyncState.Ready
        }
        onNodeWithText(getString(Res.string.node_unavailable)).assertIsDisplayed()
    }

    @Test
    fun onlyAMatchingClearReplacesTheEmptyListUntilTheNextSnapshot() = runComposeUiTest {
        val category = WatchSyncCategory.RecentMessages
        val hint = "Check Recent messages in Watch settings on your phone."
        val cleared = "Your phone cleared this data from the watch."
        var retries = 0
        setContent {
            MaterialTheme {
                EmptySynchronizedCollection(category, title = "No recent messages", onRetry = { retries++ })
            }
        }

        onNodeWithText(hint).assertIsDisplayed()
        runOnIdle { WearRecoveryClient.cleared(WatchSyncCategory.Nodes) }
        onNodeWithText(cleared).assertDoesNotExist()
        runOnIdle { WearRecoveryClient.cleared(category) }
        onNodeWithText(cleared)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .assertIsDisplayed()
        onNodeWithText("Sync now").performClick()
        runOnIdle {
            assertEquals(1, retries)
            WearRecoveryClient.applied(WatchSyncPayload(category, 5, "[]", 12L, "test-epoch"))
        }
        onNodeWithText("No recent messages").assertIsDisplayed()
        onNodeWithText(hint).assertDoesNotExist()
        onNodeWithText(cleared).assertDoesNotExist()
        runOnIdle { WearRecoveryClient.clear() }
        onNodeWithText(hint).assertIsDisplayed()
    }
}
