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

import org.jetbrains.compose.resources.StringResource
import org.meshtastic.core.model.WearableNode
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.offline
import org.meshtastic.core.resources.online
import org.meshtastic.core.resources.unknown

internal enum class NodeConnectivity(val label: StringResource) {
    Online(Res.string.online),
    Offline(Res.string.offline),
    Unknown(Res.string.unknown),
}

internal val WearableNode.connectivity: NodeConnectivity
    get() =
        when {
            online -> NodeConnectivity.Online

            // Redacted snapshots also encode online=false and lastSeen=0.
            lastSeen > 0 -> NodeConnectivity.Offline

            else -> NodeConnectivity.Unknown
        }

internal data class NodeConnectivityCounts(val online: Int, val known: Int, val unknown: Int)

internal fun List<WearableNode>.connectivityCounts(): NodeConnectivityCounts {
    val online = count { it.connectivity == NodeConnectivity.Online }
    val unknown = count { it.connectivity == NodeConnectivity.Unknown }
    return NodeConnectivityCounts(online, size - unknown, unknown)
}
