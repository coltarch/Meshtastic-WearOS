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

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.jetbrains.compose.resources.StringResource
import org.meshtastic.core.model.WearableNode
import org.meshtastic.core.model.util.ONLINE_WINDOW_SECONDS
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.offline
import org.meshtastic.core.resources.online
import org.meshtastic.core.resources.unknown
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeMark

internal enum class NodeConnectivity(val label: StringResource) {
    Online(Res.string.online),
    Offline(Res.string.offline),
    Unknown(Res.string.unknown),
}

internal data class NodeWithConnectivity(val node: WearableNode, val connectivity: NodeConnectivity) {
    val isOnline: Boolean
        get() = connectivity == NodeConnectivity.Online
}

internal class NodeSnapshot(
    val nodes: List<WearableNode>,
    private val receivedAt: Instant,
    private val receipt: TimeMark,
) {
    fun observeConnectivity(clock: Clock): Flow<List<NodeWithConnectivity>> = flow {
        val expiries = nodes.map { node ->
            // Bound a future last-heard time by receipt so phone/watch clock skew cannot prolong this snapshot.
            if (node.online && node.lastSeen > 0) {
                minOf(Instant.fromEpochMilliseconds(node.lastSeen), receivedAt) + ONLINE_WINDOW_SECONDS.seconds
            } else {
                null
            }
        }
        while (true) {
            val now = currentTime(clock)
            emit(
                nodes
                    .mapIndexed { index, node ->
                        val expiry = expiries[index]
                        val connectivity =
                            when {
                                // Redacted and older payloads without a last-heard time have no evidence to age.
                                node.lastSeen <= 0 -> NodeConnectivity.Unknown

                                expiry != null && now < expiry -> NodeConnectivity.Online

                                else -> NodeConnectivity.Offline
                            }
                        NodeWithConnectivity(node, connectivity)
                    }
                    .sortedByDescending { it.isOnline },
            )
            val nextExpiry = expiries.asSequence().filterNotNull().filter { it > now }.minOrNull() ?: break
            delay(nextExpiry - currentTime(clock))
        }
    }

    // Elapsed time keeps a watch clock correction backwards from postponing expiry.
    private fun currentTime(clock: Clock): Instant = maxOf(clock.now(), receivedAt + receipt.elapsedNow())
}

internal data class NodeConnectivityCounts(val online: Int, val known: Int, val unknown: Int)

internal fun List<NodeWithConnectivity>.connectivityCounts(): NodeConnectivityCounts {
    val online = count { it.isOnline }
    val unknown = count { it.connectivity == NodeConnectivity.Unknown }
    return NodeConnectivityCounts(online, size - unknown, unknown)
}
