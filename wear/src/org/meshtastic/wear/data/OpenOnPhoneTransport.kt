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

/** Resolve a single destination before submitting any private action payload. */
internal suspend fun sendOpenOnPhoneCommand(
    connected: List<String>,
    binding: suspend () -> String?,
    confirmPhone: suspend (String) -> Boolean,
    submit: suspend (target: String, expectedBinding: String?) -> Boolean,
): Boolean {
    val boundPhone = binding()
    val target =
        if (boundPhone != null) {
            boundPhone.takeIf { it in connected }
        } else {
            // Older watches may have no binding. Only a responding phone can be a fallback.
            connected.distinct().filter { confirmPhone(it) }.singleOrNull()
        }
    if (target == null || binding() != boundPhone) return false
    return submit(target, boundPhone)
}
