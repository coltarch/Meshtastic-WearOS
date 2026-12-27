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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.MaterialTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Before
import org.junit.runner.RunWith
import org.meshtastic.core.common.ContextServices
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.data.WearCompanionSyncStateHolder
import org.meshtastic.wear.presentation.components.CompanionSyncStatus
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalTestApi::class)
@RunWith(WearComposeTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "en-rUS")
class CompanionSyncStatusTest {

    @Before
    fun setUp() {
        ContextServices.app = ApplicationProvider.getApplicationContext()
        shadowOf(ContextServices.app.packageManager)
            .addActivityIfNotPresent(
                ComponentName(ContextServices.app, ComponentActivity::class.java)
            )
    }

    @Test
    fun `phone completion explains that watch data can still be pending`() = runComposeUiTest {
        val holder = WearCompanionSyncStateHolder()
        holder.beginAttempt("request")
        var retries = 0
        setContent {
            val state by holder.state.collectAsState()
            MaterialTheme { CompanionSyncStatus(state = state, onRetry = { retries++ }) }
        }

        onNodeWithText("Synchronizing…").assertIsDisplayed()
        runOnIdle { assertTrue(holder.statusCompleted("request")) }

        onNode(
                hasText("Phone sync complete") and
                    hasText("The watch may still be waiting for data or checking permissions.")
            )
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            )
            .assertIsDisplayed()
        onNodeWithText("Sync now").performClick()
        runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun `unavailable sync points to phone sharing and offers retry`() = runComposeUiTest {
        var retries = 0
        setContent {
            MaterialTheme {
                CompanionSyncStatus(
                    state = WearCompanionSyncState.PhoneUnavailable,
                    onRetry = { retries++ },
                )
            }
        }

        onNode(
                hasText("Phone sync unavailable") and
                    hasText("Open the phone app and check watch sharing.")
            )
            .assertIsDisplayed()
        onNodeWithText("Retry").performClick()
        runOnIdle { assertEquals(1, retries) }
    }
}
