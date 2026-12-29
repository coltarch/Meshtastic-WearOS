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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import kotlinx.coroutines.cancel
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.common.ContextServices
import org.meshtastic.core.model.WearableNode
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.getString
import org.meshtastic.core.resources.open_on_phone
import org.meshtastic.core.resources.retry
import org.meshtastic.core.resources.unknown
import org.meshtastic.core.resources.wear_open_on_phone_failed
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
@RunWith(WearComposeTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w320dp-h480dp")
class OpenOnPhoneScreenTest {
    private val client = OpenOnPhoneTestClient()

    @Before
    fun setUp() {
        ContextServices.app = ApplicationProvider.getApplicationContext()
        shadowOf(ContextServices.app.packageManager)
            .addActivityIfNotPresent(ComponentName(ContextServices.app, ComponentActivity::class.java))
    }

    @Test
    fun nodeDetailsWithUnknownConnectivityShowsFailureAndRetriesOnTheSameScreen() = runComposeUiTest {
        val viewModel = NodeDetailsViewModel(client)
        val nodes =
            WearableNodeRepository().apply {
                updateNodes(
                    listOf(
                        WearableNode(
                            num = 202,
                            name = "Phone node",
                            shortName = "PN",
                            online = false,
                            battery = null,
                            snr = null,
                            lastSeen = 0,
                        ),
                    ),
                )
            }
        try {
            setContent { MaterialTheme { AppScaffold { NodeDetailsRoute(202, viewModel, nodes) } } }
            onNodeWithText(getString(Res.string.unknown)).assertIsDisplayed()
            checkFailureAndRetry("/open_node_on_phone" to "202")
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun chatShowsFailureAndRetriesOnTheSameScreen() = runComposeUiTest {
        val viewModel = chatViewModel(client)
        try {
            setContent { MaterialTheme { AppScaffold { ChatScreen("3^all", viewModel) } } }
            checkFailureAndRetry("/open_on_phone" to "3^all")
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    private fun ComposeUiTest.checkFailureAndRetry(expectedCommand: Pair<String, String?>) {
        val action = onNodeWithText(getString(Res.string.open_on_phone))
        val failure = onNodeWithText(getString(Res.string.wear_open_on_phone_failed))
        action.performClick()

        failure
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        runOnIdle {
            assertEquals(listOf(expectedCommand), client.commands)
            client.result = { true }
        }
        onNodeWithText(getString(Res.string.retry)).performClick()

        action.assertIsDisplayed()
        failure.assertDoesNotExist()
        runOnIdle { assertEquals(List(2) { expectedCommand }, client.commands) }
    }
}
