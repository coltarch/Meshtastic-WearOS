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
@file:Suppress("MagicNumber", "ModifierMissing")

package org.meshtastic.wear.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.compose.resources.vectorResource
import org.koin.compose.viewmodel.koinViewModel
import org.meshtastic.core.model.WatchSyncCategory
import org.meshtastic.core.model.WearableNode
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.ic_power
import org.meshtastic.core.resources.ic_star
import org.meshtastic.core.resources.unknown
import org.meshtastic.core.resources.wear_no_nodes
import org.meshtastic.core.resources.wear_no_nodes_description
import org.meshtastic.core.resources.wear_node_snr
import org.meshtastic.core.resources.wear_nodes_empty_favorites
import org.meshtastic.core.resources.wear_nodes_online_with_unknown
import org.meshtastic.core.resources.wear_nodes_tab_all
import org.meshtastic.core.resources.wear_nodes_tab_favorites
import org.meshtastic.core.resources.wear_nodes_title
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.presentation.components.CompanionSyncStatus
import org.meshtastic.wear.presentation.components.MiniPill
import org.meshtastic.wear.presentation.components.PulsingDot
import org.meshtastic.wear.presentation.components.TabChip

@Composable
fun NodesScreen(onNodeSelect: (Int) -> Unit, viewModel: NodesViewModel = koinViewModel()) {
    val allNodes by viewModel.nodes.collectNodeConnectivity()
    val syncState by viewModel.syncState.collectAsStateWithLifecycle()
    var showFavs by remember { mutableStateOf(false) }

    val displayed = if (showFavs) allNodes.filter { it.node.favorite } else allNodes
    val listState = rememberTransformingLazyColumnState()

    ScreenScaffold(scrollState = listState) { padding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = padding,
            modifier = Modifier.fillMaxSize().background(COLOR_BG_DEEP),
        ) {
            item {
                NodesHeader(counts = allNodes.connectivityCounts(), syncState = syncState)
            }

            if (syncState != WearCompanionSyncState.Ready) {
                item { CompanionSyncStatus(state = syncState, onRetry = viewModel::retrySync) }
            }

            if (allNodes.isNotEmpty()) {
                item { NodesTabSelection(showFavs = showFavs, onTabSelect = { showFavs = it }) }
            }

            if (allNodes.isEmpty() && syncState == WearCompanionSyncState.Ready) {
                item {
                    EmptySynchronizedCollection(
                        category = WatchSyncCategory.Nodes,
                        title = stringResource(Res.string.wear_no_nodes),
                        description = stringResource(Res.string.wear_no_nodes_description),
                        onRetry = viewModel::retrySync,
                    )
                }
            } else if (displayed.isEmpty() && allNodes.isNotEmpty()) {
                item { EmptyFavourites() }
            } else {
                items(displayed) { entry -> NodeCard(entry = entry, onNodeSelect = onNodeSelect) }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
internal fun Flow<List<NodeWithConnectivity>>.collectNodeConnectivity(): State<List<NodeWithConnectivity>> {
    val lifecycleOwner = LocalLifecycleOwner.current
    val connectivity =
        remember(this, lifecycleOwner) {
            // Keep updating while visible, and read the current time again when the screen resumes.
            lifecycleOwner.lifecycle.currentStateFlow.flatMapLatest { this }
        }
    return connectivity.collectAsStateWithLifecycle(initialValue = emptyList(), lifecycleOwner = lifecycleOwner)
}

@Composable
private fun NodesHeader(counts: NodeConnectivityCounts, syncState: WearCompanionSyncState) {
    val statusColor =
        when (syncState) {
            WearCompanionSyncState.Ready -> COLOR_NEON_GREEN

            WearCompanionSyncState.Loading,
            WearCompanionSyncState.Retrying,
            -> COLOR_AMBER

            else -> COLOR_OFFLINE_GRAY
        }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PulsingDot(color = statusColor, sizeDp = 7)
        Spacer(Modifier.width(6.dp))
        Text(
            text = stringResource(Res.string.wear_nodes_title),
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 2.sp,
            color = COLOR_TEAL,
        )
        Spacer(Modifier.weight(1f))
        val countText =
            when {
                counts.unknown == 0 -> "${counts.online}/${counts.known}"

                counts.known == 0 -> stringResource(Res.string.unknown)

                else ->
                    stringResource(
                        Res.string.wear_nodes_online_with_unknown,
                        counts.online,
                        counts.known,
                        counts.unknown,
                    )
            }
        Text(text = countText, fontSize = 10.sp, color = COLOR_TEXT_SECONDARY)
    }
}

@Composable
internal fun NodesTabSelection(showFavs: Boolean, onTabSelect: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp).padding(bottom = 4.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        TabChip(
            label = stringResource(Res.string.wear_nodes_tab_all),
            selected = !showFavs,
            onClick = { onTabSelect(false) },
            modifier = Modifier.weight(1f),
        )
        TabChip(
            label = stringResource(Res.string.wear_nodes_tab_favorites),
            selected = showFavs,
            onClick = { onTabSelect(true) },
            modifier = Modifier.weight(1f),
            icon = vectorResource(Res.drawable.ic_star),
        )
    }
}

@Composable
private fun EmptyFavourites() {
    Box(modifier = Modifier.fillMaxWidth().padding(top = 24.dp), contentAlignment = Alignment.Center) {
        Text(
            text = stringResource(Res.string.wear_nodes_empty_favorites),
            fontSize = 12.sp,
            color = COLOR_TEXT_SECONDARY,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
internal fun NodeCard(entry: NodeWithConnectivity, onNodeSelect: (Int) -> Unit) {
    val node = entry.node
    val statusColor =
        when (entry.connectivity) {
            NodeConnectivity.Online -> COLOR_NEON_GREEN
            NodeConnectivity.Offline -> COLOR_OFFLINE_GRAY
            NodeConnectivity.Unknown -> COLOR_SURFACE2
        }

    Card(
        onClick = { onNodeSelect(node.num) },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp).semantics { role = Role.Button },
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = COLOR_SURFACE1),
        contentPadding = PaddingValues(0.dp),
    ) {
        Box(
            modifier =
            Modifier.fillMaxWidth()
                .drawBehind { drawRect(color = statusColor, size = Size(3.dp.toPx(), size.height)) }
                .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NodeAvatar(entry = entry)

                Spacer(Modifier.width(8.dp))

                NodeInfo(entry = entry, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun NodeAvatar(entry: NodeWithConnectivity) {
    Box(
        modifier =
        Modifier.size(34.dp)
            .clip(CircleShape)
            .background(
                if (entry.isOnline) {
                    Brush.radialGradient(listOf(COLOR_TEAL_DIM, Color(COLOR_NODES_BG)))
                } else {
                    Brush.radialGradient(listOf(COLOR_SURFACE2, COLOR_SURFACE1))
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = entry.node.shortName,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            color = if (entry.isOnline) COLOR_TEAL else COLOR_TEXT_SECONDARY,
        )
    }
}

@Composable
private fun NodeInfo(entry: NodeWithConnectivity, modifier: Modifier = Modifier) {
    val node = entry.node
    Column(modifier = modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = node.name,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = COLOR_TEXT_PRIMARY,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (node.favorite) {
                    Text(" *", fontSize = 11.sp, color = COLOR_AMBER)
                }
            }
            Text(
                text = stringResource(entry.connectivity.label),
                fontSize = 9.sp,
                color = if (entry.isOnline) COLOR_TEAL else COLOR_TEXT_SECONDARY,
                modifier = Modifier.padding(start = 4.dp),
            )
        }

        Spacer(Modifier.height(2.dp))

        NodeStatusPills(node = node)
    }
}

@Composable
private fun NodeStatusPills(node: WearableNode) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        node.battery?.let { batt ->
            val isPowered = batt >= 101
            val battColor =
                when {
                    isPowered -> COLOR_TEAL
                    batt > BATTERY_HIGH_THRESHOLD -> COLOR_NEON_GREEN
                    batt > BATTERY_LOW_THRESHOLD -> COLOR_AMBER
                    else -> COLOR_ERROR_RED
                }

            if (isPowered) {
                MiniPill(text = "PWR", tint = battColor, icon = vectorResource(Res.drawable.ic_power))
            } else {
                MiniPill(text = "$batt%", tint = battColor)
            }
        }
        node.snr?.let { snr ->
            MiniPill(text = stringResource(Res.string.wear_node_snr, snr.toInt()), tint = COLOR_TEAL)
        }
    }
}
