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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.input.RemoteInputIntentHelper
import kotlinx.coroutines.cancel
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.meshtastic.core.common.ContextServices
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.model.WearableMessage
import org.meshtastic.core.model.WearableNode
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.getString
import org.meshtastic.core.resources.message_status_delivered
import org.meshtastic.core.resources.message_status_queued
import org.meshtastic.core.resources.message_status_relayed_not_confirmed
import org.meshtastic.core.resources.offline
import org.meshtastic.core.resources.online
import org.meshtastic.core.resources.wear_nodes_tab_all
import org.meshtastic.core.resources.wear_nodes_tab_favorites
import org.meshtastic.core.resources.wear_reply_mic_keys
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@RunWith(WearComposeTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class WearAccessibilityTest {
    @Before
    fun setUp() {
        ContextServices.app = ApplicationProvider.getApplicationContext()
        shadowOf(ContextServices.app.packageManager)
            .addActivityIfNotPresent(ComponentName(ContextServices.app, ComponentActivity::class.java))
    }

    @Test
    fun `node cards expose online and offline as text`() = runComposeUiTest {
        val onlineNode =
            WearableNode(
                num = 101,
                name = "Alpha",
                shortName = "AL",
                online = true,
                battery = 82,
                snr = null,
                lastSeen = 1_700_000_000_000,
            )
        val offlineNode = onlineNode.copy(num = 202, name = "Bravo", shortName = "BR", online = false)
        setContent {
            MaterialTheme {
                Column {
                    NodeCard(entry = NodeWithConnectivity(onlineNode, NodeConnectivity.Online), onNodeSelect = {})
                    NodeCard(entry = NodeWithConnectivity(offlineNode, NodeConnectivity.Offline), onNodeSelect = {})
                }
            }
        }

        onNode(hasText(onlineNode.name) and hasText(getString(Res.string.online))).assertIsDisplayed()
        onNode(hasText(offlineNode.name) and hasText(getString(Res.string.offline))).assertIsDisplayed()
    }

    @Test
    fun `node filters expose the selected tab`() = runComposeUiTest {
        setContent {
            MaterialTheme {
                var showFavorites by remember { mutableStateOf(false) }
                NodesTabSelection(showFavs = showFavorites, onTabSelect = { showFavorites = it })
            }
        }

        val all = onNodeWithText(getString(Res.string.wear_nodes_tab_all))
        val favorites = onNodeWithText(getString(Res.string.wear_nodes_tab_favorites))
        all.assertIsSelected()
        favorites.assertIsNotSelected().performClick()
        all.assertIsNotSelected()
        favorites.assertIsSelected()
    }

    @Test
    fun `delivery descriptions distinguish queued messages and direct relays`() = runComposeUiTest {
        val channelMessage =
            WearableMessage(
                uuid = 1,
                contactKey = "0^all",
                senderName = "Channel 0",
                senderShortName = "CH",
                text = "Hello",
                isMe = true,
                timestamp = 0,
                status = MessageStatus.DELIVERED,
            )
        setContent {
            MaterialTheme {
                Column {
                    MessageBubble(channelMessage)
                    MessageBubble(channelMessage.copy(address = "!000000ca"))
                    MessageBubble(channelMessage.copy(status = MessageStatus.QUEUED))
                }
            }
        }

        onNodeWithContentDescription(getString(Res.string.message_status_delivered)).assertIsDisplayed()
        onNodeWithContentDescription(getString(Res.string.message_status_relayed_not_confirmed)).assertIsDisplayed()
        onNodeWithContentDescription(getString(Res.string.message_status_queued)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "de-w320dp-h480dp")
    fun replyInputLaunchesWithLocalizedConversationLabel() = runComposeUiTest {
        val message =
            WearableMessage(
                uuid = 1,
                contactKey = "!000000ca",
                senderName = "Alpha",
                senderShortName = "AL",
                text = "Hello",
                isMe = false,
                timestamp = 0,
            )
        val repository = WearableMessageRepository().apply { updateMessages(listOf(message)) }
        val viewModel = chatViewModel(OpenOnPhoneTestClient(), repository)
        try {
            setContent { MaterialTheme { AppScaffold { ChatScreen(message.contactKey, viewModel) } } }

            onNodeWithText(getString(Res.string.wear_reply_mic_keys)).performClick()

            val intent = checkNotNull(shadowOf(ContextServices.app).nextStartedActivity)
            assertTrue(RemoteInputIntentHelper.isActionRemoteInput(intent))
            val input = checkNotNull(RemoteInputIntentHelper.getRemoteInputsExtra(intent)).single()
            assertEquals("Antworten auf Alpha", input.label)
            assertEquals("extra_voice_reply", input.resultKey)
            assertTrue(input.allowFreeFormInput)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun `three quick replies keep wide touch targets on a narrow screen`() = runComposeUiTest {
        val replies = listOf("Yes", "No", "On my way")
        var sentReply: String? = null
        setContent {
            MaterialTheme {
                Box(Modifier.width(152.dp)) {
                    QuickReplySection(
                        replies = replies,
                        onReply = { sentReply = it },
                        enabled = true,
                    )
                }
            }
        }

        replies.forEach { reply ->
            onNode(hasText(reply) and hasClickAction()).assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        }
        onNode(hasText(replies.last()) and hasClickAction()).performClick()
        runOnIdle { assertEquals(replies.last(), sentReply) }
    }
}
