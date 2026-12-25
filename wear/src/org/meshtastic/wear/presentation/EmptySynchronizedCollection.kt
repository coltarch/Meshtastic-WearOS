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

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import org.jetbrains.compose.resources.stringResource
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.watch_sync_channels_label
import org.meshtastic.core.resources.watch_sync_messages_label
import org.meshtastic.core.resources.watch_sync_nodes_label
import org.meshtastic.core.resources.watch_sync_quick_replies_label
import org.meshtastic.core.resources.watch_sync_radio_status_label
import org.meshtastic.core.resources.wear_check_sharing
import org.meshtastic.core.resources.wear_sharing_cleared
import org.meshtastic.core.resources.wear_sync_now
import org.meshtastic.wear.SnapshotState
import org.meshtastic.wear.WearRecoveryClient

@Composable
internal fun EmptySynchronizedCollection(
    category: WatchSyncCategory,
    title: String,
    description: String? = null,
    onRetry: () -> Unit,
) {
    val state = snapshotState(category)
    val heading = if (state == SnapshotState.Cleared) stringResource(Res.string.wear_sharing_cleared) else title
    val hint = if (state == SnapshotState.Applied) description else sharingHint(category)

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(text = heading, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
            if (hint != null) {
                Spacer(Modifier.height(4.dp))
                Text(text = hint, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
            }
        }
        Spacer(Modifier.height(8.dp))
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(stringResource(Res.string.wear_sync_now)) }
    }
}

@Composable
internal fun snapshotState(category: WatchSyncCategory): SnapshotState? {
    val states by
        WearRecoveryClient.snapshotStates.collectAsStateWithLifecycle(
            initialValue = WearRecoveryClient.currentSnapshotStates(),
        )
    return states[category]
}

@Composable
internal fun sharingHint(category: WatchSyncCategory): String {
    val label =
        when (category) {
            WatchSyncCategory.Nodes -> Res.string.watch_sync_nodes_label
            WatchSyncCategory.Channels -> Res.string.watch_sync_channels_label
            WatchSyncCategory.RecentMessages -> Res.string.watch_sync_messages_label
            WatchSyncCategory.QuickReplies -> Res.string.watch_sync_quick_replies_label
            WatchSyncCategory.RadioStatus -> Res.string.watch_sync_radio_status_label
        }
    return stringResource(Res.string.wear_check_sharing, stringResource(label))
}
