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

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Test
import org.meshtastic.core.model.WearableNode
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class NodeConnectivityTest {
    private val redacted = WearableNode(1, "Hidden", "H", online = false, battery = null, snr = null, lastSeen = 0)
    private val start = Instant.fromEpochMilliseconds(1_700_000_000_000)
    private val fresh = redacted.copy(num = 2, online = true, lastSeen = start.toEpochMilliseconds())

    @Test
    fun offlineAndUnknownKeepTheirSnapshotSemantics() = runTest {
        val repository = WearableNodeRepository(FakeClock { start }, testScheduler.timeSource)
        val offline = fresh.copy(online = false)
        val unknownWithTelemetry = redacted.copy(battery = 80, snr = 2f)
        val legacyOnlineWithoutLastSeen = redacted.copy(online = true)
        repository.updateNodes(listOf(fresh, offline, redacted, unknownWithTelemetry, legacyOnlineWithoutLastSeen))

        val states = repository.nodesWithConnectivity.first()

        assertEquals(
            listOf(
                NodeConnectivity.Online,
                NodeConnectivity.Offline,
                NodeConnectivity.Unknown,
                NodeConnectivity.Unknown,
                NodeConnectivity.Unknown,
            ),
            states.map { it.connectivity },
        )
        assertEquals(NodeConnectivityCounts(1, 2, 3), states.connectivityCounts())
    }

    @Test
    fun activeCollectionExpiresNodesAtTheirBoundariesAndAcceptsFreshSnapshot() = runTest {
        val clock = FakeClock { start + testScheduler.currentTime.milliseconds }
        val repository = WearableNodeRepository(clock, testScheduler.timeSource)
        val older = fresh.copy(num = 3, lastSeen = (start - 1.hours).toEpochMilliseconds())
        val rendered = mutableListOf<List<NodeWithConnectivity>>()
        repository.updateNodes(listOf(older, fresh, redacted))
        backgroundScope.launch { repository.nodesWithConnectivity.collect { rendered.add(it) } }
        runCurrent()

        advanceTimeBy(1.hours - 1.milliseconds)
        runCurrent()
        assertEquals(NodeConnectivityCounts(2, 2, 1), rendered.single().connectivityCounts())

        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(NodeConnectivity.Offline, rendered.last().first { it.node == older }.connectivity)
        assertEquals(NodeConnectivityCounts(1, 2, 1), rendered.last().connectivityCounts())
        assertEquals(fresh, rendered.last().first().node)

        advanceTimeBy(1.hours)
        runCurrent()
        assertEquals(NodeConnectivityCounts(0, 2, 1), rendered.last().connectivityCounts())
        assertEquals(3, rendered.size)

        val updated = fresh.copy(lastSeen = clock.now().toEpochMilliseconds())
        repository.updateNodes(listOf(older, updated, redacted))
        runCurrent()
        assertEquals(NodeConnectivityCounts(1, 2, 1), rendered.last().connectivityCounts())
        assertEquals(updated, rendered.last().first().node)
    }

    @Test
    fun collectingAgainExpiresFutureTimestampsEvenIfWatchClockMovedBackwards() = runTest {
        var now = start
        val repository = WearableNodeRepository(FakeClock { now }, testScheduler.timeSource)
        val future = fresh.copy(lastSeen = (start + 24.hours).toEpochMilliseconds())
        repository.updateNodes(listOf(future))

        val collection = backgroundScope.launch {
            repository.nodesWithConnectivity.collect { assertEquals(NodeConnectivity.Online, it.single().connectivity) }
        }
        runCurrent()
        collection.cancelAndJoin()

        now -= 1.hours
        advanceTimeBy(2.hours)
        repository.updateNodes(listOf(future))
        assertEquals(NodeConnectivity.Offline, repository.nodesWithConnectivity.first().single().connectivity)
    }

    @Test
    fun olderNodeJsonWithoutLastSeenEvidenceRemainsUnknown() = runTest {
        val repository = WearableNodeRepository(FakeClock { start }, testScheduler.timeSource)
        val node =
            Json.decodeFromString<WearableNode>(
                """{"num":1,"name":"Old","shortName":"O","online":false,"battery":null,"snr":null,"lastSeen":0}""",
            )

        repository.updateNodes(listOf(node))
        assertEquals(NodeConnectivity.Unknown, repository.nodesWithConnectivity.first().single().connectivity)
    }
}

private class FakeClock(private val readTime: () -> Instant) : Clock {
    override fun now(): Instant = readTime()
}
