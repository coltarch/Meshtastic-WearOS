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
package org.meshtastic.wear.di

import android.app.Application
import android.content.Context
import kotlinx.serialization.json.Json
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.meshtastic.core.common.util.safeCatching
import org.meshtastic.core.repository.WatchPrefs
import org.meshtastic.wear.data.WearCompanionSyncStateHolder
import org.meshtastic.wear.presentation.SettingsViewModel
import org.meshtastic.wear.presentation.model.PendingWatchReply
import org.meshtastic.wear.presentation.model.WearableChannelRepository
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
import org.meshtastic.wear.presentation.model.WearableRadioStatusRepository

/** Small graph shared by modes: startup state, settings, and synchronized-data stores. */
internal fun wearCommonModule(): Module = module {
    single { WearStartupState() }
    single { WearableNodeRepository() }
    single {
        val preferences = get<Application>().getSharedPreferences("watch_outbox", Context.MODE_PRIVATE)
        val json = Json { ignoreUnknownKeys = true }
        val replies = safeCatching {
            preferences.getString("replies", null)?.let { json.decodeFromString<List<PendingWatchReply>>(it) }
        }
            .getOrNull()
            .orEmpty()
        WearableMessageRepository(replies) { pending ->
            preferences.edit().putString("replies", json.encodeToString(pending)).apply()
        }
    }
    single { WearableChannelRepository() }
    single { WearableQuickReplyRepository() }
    single { WearableRadioStatusRepository() }
    single { WearCompanionSyncStateHolder() }
    viewModel { SettingsViewModel(get<WatchPrefs>()) }
}
