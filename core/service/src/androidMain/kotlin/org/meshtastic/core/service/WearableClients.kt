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
import android.net.Uri
import com.google.android.gms.tasks.Task
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.DataItem
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/** Task-based Data Layer boundary; tests can supply results without constructing GoogleApi clients. */
interface WearableClients {
    fun getCapability(name: String, filter: Int): Task<CapabilityInfo>

    fun addListener(listener: CapabilityClient.OnCapabilityChangedListener, capability: String): Task<*>

    fun removeListener(listener: CapabilityClient.OnCapabilityChangedListener, capability: String): Task<Boolean>

    fun deleteDataItems(uri: Uri): Task<Int>

    fun getDataItemUris(uri: Uri): Task<List<Uri>>

    fun putDataItem(request: PutDataRequest): Task<DataItem>

    fun sendMessage(nodeId: String, path: String, data: ByteArray?): Task<Int>
}

/** Production implementation backed by Google Play Services. */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class GmsWearableClients(context: Context) : WearableClients {
    private val dataClient = Wearable.getDataClient(context.applicationContext)
    private val messageClient = Wearable.getMessageClient(context.applicationContext)
    private val capabilityClient = Wearable.getCapabilityClient(context.applicationContext)

    override fun getCapability(name: String, filter: Int): Task<CapabilityInfo> =
        capabilityClient.getCapability(name, filter)

    override fun addListener(listener: CapabilityClient.OnCapabilityChangedListener, capability: String): Task<*> =
        capabilityClient.addListener(listener, capability)

    override fun removeListener(
        listener: CapabilityClient.OnCapabilityChangedListener,
        capability: String,
    ): Task<Boolean> = capabilityClient.removeListener(listener, capability)

    override fun deleteDataItems(uri: Uri): Task<Int> = dataClient.deleteDataItems(uri, DataClient.FILTER_LITERAL)

    override fun getDataItemUris(uri: Uri): Task<List<Uri>> =
        dataClient.getDataItems(uri, DataClient.FILTER_PREFIX).continueWith { task ->
            val buffer = task.getResult(Exception::class.java)
            try {
                buffer.map { it.uri }
            } finally {
                buffer.release()
            }
        }

    override fun putDataItem(request: PutDataRequest): Task<DataItem> = dataClient.putDataItem(request)

    override fun sendMessage(nodeId: String, path: String, data: ByteArray?): Task<Int> =
        messageClient.sendMessage(nodeId, path, data)
}
