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
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.Wearable
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn

/** Injectable seam for the Wearable Data Layer clients so synchronization can be tested without Play Services. */
interface WearableClients {
    val dataClient: DataClient
    val messageClient: MessageClient
    val capabilityClient: CapabilityClient
}

/** Production implementation backed by the Google Play Services Wearable clients. */
@ContributesBinding(AppScope::class)
@SingleIn(AppScope::class)
@Inject
class GmsWearableClients(private val context: Context) : WearableClients {
    override val dataClient: DataClient = Wearable.getDataClient(context.applicationContext)
    override val messageClient: MessageClient = Wearable.getMessageClient(context.applicationContext)
    override val capabilityClient: CapabilityClient = Wearable.getCapabilityClient(context.applicationContext)
}
