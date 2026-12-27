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
package org.meshtastic.wear

import org.meshtastic.core.model.WearableMessage

/** Older phones omit the database namespace and still use receive time as the primary order. */
internal data class MessageNotificationCursor(val timestamp: Long, val uuid: Long) :
    Comparable<MessageNotificationCursor> {
    override fun compareTo(other: MessageNotificationCursor): Int =
        compareValuesBy(this, other, MessageNotificationCursor::timestamp, MessageNotificationCursor::uuid)

    companion object {
        val Empty = MessageNotificationCursor(Long.MIN_VALUE, Long.MIN_VALUE)
    }
}

internal fun notificationCursor(message: WearableMessage, namespace: String?) =
    MessageNotificationCursor(if (namespace == null) message.timestamp else 0, message.uuid)

/** A merge fence applies only to a previously observed incarnation of the same database. */
@Suppress("ReturnCount") // Invalid or older namespace formats must keep the silent baseline.
internal fun mergeFence(previous: String?, current: String?): Long? {
    val before = previous?.split('/') ?: return null
    val after = current?.split('/') ?: return null
    if (
        before.size !in BASE_NAMESPACE_PARTS..FENCED_NAMESPACE_PARTS ||
        after.size != FENCED_NAMESPACE_PARTS ||
        before.take(2) != after.take(2)
    ) {
        return null
    }
    val previousCount = before[2].toLongOrNull() ?: return null
    val currentCount = after[2].toLongOrNull() ?: return null
    val fence = after[BASE_NAMESPACE_PARTS].toLongOrNull() ?: return null
    return fence.takeIf { currentCount > previousCount && it >= 0 }
}

private const val BASE_NAMESPACE_PARTS = 3
private const val FENCED_NAMESPACE_PARTS = 4

internal data class MessageNotificationState(
    val namespace: String?,
    val cursor: MessageNotificationCursor,
    val pendingIds: Set<Long>,
)
