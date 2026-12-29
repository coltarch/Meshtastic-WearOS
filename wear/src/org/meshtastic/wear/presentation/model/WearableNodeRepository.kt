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
package org.meshtastic.wear.presentation.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import org.meshtastic.core.model.WearableNode
import org.meshtastic.wear.presentation.NodeSnapshot
import kotlin.time.Clock
import kotlin.time.TimeSource

class WearableNodeRepository(
    private val clock: Clock = Clock.System,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private val snapshot = MutableStateFlow(NodeSnapshot(emptyList(), clock.now(), timeSource.markNow()))
    internal val nodesWithConnectivity = snapshot.flatMapLatest { it.observeConnectivity(clock) }
    internal val syncedNodes: List<WearableNode>
        get() = snapshot.value.nodes

    fun updateNodes(nodes: List<WearableNode>) {
        snapshot.update { current ->
            if (nodes == current.nodes) current else NodeSnapshot(nodes, clock.now(), timeSource.markNow())
        }
    }
}
