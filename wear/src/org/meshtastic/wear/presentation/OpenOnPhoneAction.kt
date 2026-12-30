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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.meshtastic.core.common.util.safeCatching
import org.meshtastic.wear.data.WearDataLayerClient

internal enum class OpenOnPhoneState {
    Idle,
    Sending,
    Failed,
}

internal class OpenOnPhoneAction(private val client: WearDataLayerClient) {
    private val _state = MutableStateFlow(OpenOnPhoneState.Idle)
    val state = _state.asStateFlow()

    // Called from the destination's viewModelScope on Main.
    suspend fun send(path: String, payload: String) {
        if (_state.value == OpenOnPhoneState.Sending) return
        _state.value = OpenOnPhoneState.Sending

        var result = OpenOnPhoneState.Idle
        try {
            // A successful submission only means the command was queued for delivery.
            if (!safeCatching { client.sendOpenOnPhone(path, payload.encodeToByteArray()) }.getOrDefault(false)) {
                result = OpenOnPhoneState.Failed
            }
        } finally {
            _state.value = result
        }
    }
}
