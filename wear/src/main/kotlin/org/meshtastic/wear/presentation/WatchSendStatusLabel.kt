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
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.wear_send_accepted
import org.meshtastic.core.resources.wear_send_failed
import org.meshtastic.core.resources.wear_send_no_phone
import org.meshtastic.core.resources.wear_send_refused
import org.meshtastic.core.resources.wear_send_sending
import org.meshtastic.core.resources.wear_send_unconfirmed
import org.meshtastic.wear.presentation.model.WatchSendStatus

internal val WatchSendStatus.label: StringResource
    get() =
        when (this) {
            WatchSendStatus.SENDING -> Res.string.wear_send_sending
            WatchSendStatus.ACCEPTED -> Res.string.wear_send_accepted
            WatchSendStatus.PHONE_UNAVAILABLE -> Res.string.wear_send_no_phone
            WatchSendStatus.UNCONFIRMED -> Res.string.wear_send_unconfirmed
            WatchSendStatus.REFUSED -> Res.string.wear_send_refused
            WatchSendStatus.FAILED -> Res.string.wear_send_failed
        }
