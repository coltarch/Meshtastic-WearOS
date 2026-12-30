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
package org.meshtastic.wear.data

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OpenOnPhoneTransportTest {
    private var bound: String? = "phone-a"
    private val submissions = mutableListOf<String>()

    private suspend fun send(
        connected: List<String>,
        confirm: suspend (String) -> Boolean = { error("Bound phones need no fallback") },
    ): Boolean = sendOpenOnPhoneCommand(
        connected = connected,
        binding = { bound },
        confirmPhone = confirm,
        submit = { target, expected ->
            assertEquals(bound, expected)
            submissions += target
            true
        },
    )

    @Test
    fun boundPhoneReceivesOneSubmissionAlongsideUnrelatedPeer() = runTest {
        assertTrue(send(listOf("watch-b", "phone-a")))
        assertEquals(listOf("phone-a"), submissions)
        assertEquals(1, submissions.size)
    }

    @Test
    fun missingBoundPhoneDoesNotSendToAnotherPeer() = runTest {
        assertFalse(send(listOf("watch-b", "phone-b")))
        assertEquals(emptyList(), submissions)
        assertEquals(0, submissions.size)
    }

    @Test
    fun relinkingUsesOnlyTheNewBindingForSubsequentActions() = runTest {
        val connected = listOf("phone-a", "phone-b", "watch-c")
        assertTrue(send(connected))
        bound = "phone-b"
        assertTrue(send(connected))
        assertEquals(listOf("phone-a", "phone-b"), submissions)
        assertEquals(2, submissions.size)
    }

    @Test
    fun unboundFallbackRequiresExactlyOneConfirmedPhone() = runTest {
        bound = null
        val connected = listOf("watch", "phone-a", "phone-b")
        assertFalse(send(connected) { false })
        assertFalse(send(connected) { it.startsWith("phone") })
        assertEquals(0, submissions.size)
        assertTrue(send(connected) { it == "phone-b" })
        assertEquals(listOf("phone-b"), submissions)
        assertEquals(1, submissions.size)
    }

    @Test
    fun relinkDuringFallbackConfirmationDoesNotSubmitStaleTarget() = runTest {
        bound = null
        assertFalse(
            send(listOf("phone-a")) {
                bound = "phone-b"
                true
            },
        )
        assertEquals(emptyList(), submissions)
        assertEquals(0, submissions.size)
    }
}
