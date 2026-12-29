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
package org.meshtastic.core.data.repository

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import app.cash.turbine.test
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.encodeUtf8
import org.meshtastic.core.database.entity.MergeMarkerEntity
import org.meshtastic.core.database.entity.MyNodeEntity
import org.meshtastic.core.database.getInMemoryDatabaseBuilder
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.model.DataPacket
import org.meshtastic.core.model.MessageStatus
import org.meshtastic.core.model.Node
import org.meshtastic.core.testing.database.FakeDatabaseProvider
import org.meshtastic.proto.PortNum
import org.meshtastic.proto.User
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WatchRecentMessageInvalidationTest {

    @Test
    fun watchInvalidationsTrackChangesWithoutSelectingPacketRows() = runTest {
        val packetSelects = ConcurrentLinkedQueue<String>()
        val packetSelect =
            Regex("""^\s*SELECT\b.*\bFROM\s+packet\b""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val bundledDriver = BundledSQLiteDriver()
        val driver =
            object : SQLiteDriver by bundledDriver {
                override fun open(fileName: String): SQLiteConnection {
                    val connection = bundledDriver.open(fileName)
                    return object : SQLiteConnection by connection {
                        override fun prepare(sql: String): SQLiteStatement {
                            if (packetSelect.containsMatchIn(sql)) packetSelects.add(sql)
                            return connection.prepare(sql)
                        }
                    }
                }
            }
        val provider = FakeDatabaseProvider { getInMemoryDatabaseBuilder().setDriver(driver).build() }
        try {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            val packets = PacketRepositoryImpl(provider, CoroutineDispatchers(dispatcher, dispatcher, dispatcher))
            val db = provider.currentDb.value
            suspend fun selectRadio(num: Int) = db.nodeInfoDao().setMyNodeInfo(MyNodeEntity(num, null, null, 0, false))
            suspend fun save(radio: Int, sender: String, text: String, time: Long) = packets.savePacket(
                radio,
                "0!ffffffff",
                DataPacket(from = sender, bytes = text.encodeUtf8(), dataType = PortNum.TEXT_MESSAGE_APP.value),
                time,
            )

            suspend fun recent() = packets.getRecentMessages(limit = 2) { id ->
                Node(num = 0, user = User.Builder().also { it.id = id.orEmpty() }.build())
            }

            selectRadio(1)
            repeat(128) { save(1, "!00000003", "history", 1_000L + it) }
            val older = save(1, "!00000003", "older", 100L)
            val newer = save(1, "!00000004", "newer", 50L)
            val otherRadio = save(2, "!00000003", "other radio", 200L)
            val original = recent()
            assertEquals(listOf(newer.uuid, older.uuid), original.messages.map { it.second.uuid })
            assertTrue(packetSelects.any { it.contains("LIMIT", ignoreCase = true) }, "record the bounded read")
            packetSelects.clear()

            packets.observeRecentMessageInvalidations().test {
                awaitItem()
                assertTrue(packetSelects.isEmpty(), "subscription must not query packet rows")

                db.mergeMarkerDao().updateWatchMergeFence(MergeMarkerEntity(":watch-merge-fence:", 10L))
                awaitItem()
                db.mergeMarkerDao().updateWatchMergeFence(MergeMarkerEntity(":watch-merge-fence:", 11L))
                awaitItem()
                assertTrue(packetSelects.isEmpty(), "namespace invalidations must not query packet rows")
                val merged = recent()
                assertNotEquals(original.namespace, merged.namespace)
                assertTrue(merged.namespace.endsWith("/11"))
                assertEquals(original.messages, merged.messages)
                packetSelects.clear()

                val inserted = save(1, "!00000005", "inserted", 10L)
                awaitItem()
                assertTrue(packetSelects.isEmpty(), "an insert invalidation must not query packet rows")
                assertEquals(listOf(inserted.uuid, newer.uuid), recent().messages.map { it.second.uuid })

                packets.updateMessageStatus(newer, MessageStatus.DELIVERED)
                awaitItem()
                assertEquals(MessageStatus.DELIVERED, recent().messages.last().second.status)

                packets.updateFilteredBySender("!00000005", true)
                awaitItem()
                assertEquals(listOf(newer.uuid, older.uuid), recent().messages.map { it.second.uuid })

                packets.deleteMessages(listOf(newer.uuid))
                awaitItem()
                assertEquals(older.uuid, recent().messages.first().second.uuid)

                db.nodeInfoDao().clearMyNodeInfo()
                awaitItem()
                selectRadio(2)
                awaitItem()
                assertEquals(listOf(otherRadio.uuid), recent().messages.map { it.second.uuid })

                provider.switchToNewDatabase()
                awaitItem()
            }
            val switched = recent()
            assertNotEquals(original.namespace, switched.namespace)
            assertTrue(switched.messages.isEmpty())
        } finally {
            provider.close()
        }
    }
}
