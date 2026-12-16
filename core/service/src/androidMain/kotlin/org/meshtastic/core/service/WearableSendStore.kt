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
package org.meshtastic.core.service

import android.content.Context
import kotlinx.coroutines.sync.Mutex
import org.meshtastic.core.repository.PersistedPacketId

/** The phone's durable request ledger and reverse lookup for synchronized history. */
internal class WearableSendStore(context: Context) {
    private val preferences = context.getSharedPreferences("wearable_send_requests", Context.MODE_PRIVATE)

    @Suppress("ReturnCount")
    fun read(id: String): WearableSendRecord? {
        val value = preferences.getString(id, null) ?: return null
        if (value == RESERVED) return WearableSendRecord.Reserved
        val (node, uuid, accepted) = value.split('/')
        return WearableSendRecord.Saved(PersistedPacketId(node.toInt(), uuid.toLong()), accepted.toBooleanStrict())
    }

    fun write(id: String, record: WearableSendRecord?) {
        val editor = preferences.edit()
        when (record) {
            null -> editor.remove(id)

            WearableSendRecord.Reserved -> editor.putString(id, RESERVED)

            is WearableSendRecord.Saved -> {
                val row = rowKey(record.packet.myNodeNum, record.packet.uuid)
                val accepted = record.accepted
                editor.putString(id, "$row/$accepted")
                editor.putString(row, id)
            }
        }
        check(editor.commit())
    }

    @Suppress("ReturnCount")
    fun requestForRow(myNodeNum: Int, uuid: Long): Pair<String, Boolean>? {
        val id = preferences.getString(rowKey(myNodeNum, uuid), null) ?: return null
        val record = read(id) as? WearableSendRecord.Saved ?: return null
        return id to record.accepted
    }

    private fun rowKey(myNodeNum: Int, uuid: Long): String = "$myNodeNum/$uuid"

    companion object {
        val mutex = Mutex()
        private const val RESERVED = "reserved"
    }
}
