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

import kotlinx.serialization.json.Json
import org.junit.Test
import org.meshtastic.core.model.WearableNode
import kotlin.test.assertEquals

class NodeConnectivityTest {
    private val redacted = WearableNode(1, "Hidden", "H", online = false, battery = null, snr = null, lastSeen = 0)

    @Test
    fun nodeConnectivityUsesOnlineAndLastSeenIndependentlyOfOtherTelemetry() {
        val offline = redacted.copy(lastSeen = 1_700_000_000_000)
        val online = offline.copy(online = true)
        val unknownWithTelemetry = redacted.copy(battery = 80, snr = 2f)

        assertEquals(NodeConnectivity.Online, online.connectivity)
        assertEquals(NodeConnectivity.Offline, offline.connectivity)
        assertEquals(NodeConnectivity.Unknown, redacted.connectivity)
        assertEquals(NodeConnectivity.Unknown, unknownWithTelemetry.connectivity)
    }

    @Test
    fun onlineCountsExcludeUnknownConnectivityFromTheDenominator() {
        val online = redacted.copy(num = 2, online = true, lastSeen = 1_700_000_000_000)
        val offline = redacted.copy(num = 3, lastSeen = 1_600_000_000_000)

        assertEquals(NodeConnectivityCounts(1, 2, 1), listOf(online, offline, redacted).connectivityCounts())
        assertEquals(NodeConnectivityCounts(0, 0, 1), listOf(redacted).connectivityCounts())
        assertEquals(NodeConnectivityCounts(0, 1, 0), listOf(offline).connectivityCounts())
    }

    @Test
    fun olderNodeJsonWithoutLastSeenEvidenceRemainsUnknown() {
        val node =
            Json.decodeFromString<WearableNode>(
                """{"num":1,"name":"Old","shortName":"O","online":false,"battery":null,"snr":null,"lastSeen":0}""",
            )

        assertEquals(NodeConnectivity.Unknown, node.connectivity)
    }
}
