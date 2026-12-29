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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import org.meshtastic.core.service.WearableIncomingActionRouter
import org.meshtastic.wear.data.WearDataLayerClient

class NodeDetailsViewModel(private val dataLayerClient: WearDataLayerClient) : ViewModel() {
    private val openOnPhone = OpenOnPhoneAction(dataLayerClient)
    internal val openOnPhoneState = openOnPhone.state
    val syncState = dataLayerClient.syncState

    fun retrySync() {
        viewModelScope.launch { dataLayerClient.synchronize() }
    }

    fun openOnPhone(nodeNum: Int) {
        viewModelScope.launch {
            openOnPhone.send(WearableIncomingActionRouter.PATH_OPEN_NODE_ON_PHONE, nodeNum.toString())
        }
    }
}
