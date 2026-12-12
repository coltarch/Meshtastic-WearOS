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

import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module
import org.meshtastic.core.repository.WatchPrefs
import org.meshtastic.wear.data.WearCompanionSyncStateHolder
import org.meshtastic.wear.presentation.SettingsViewModel
import org.meshtastic.wear.presentation.model.WearableChannelRepository
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
import org.meshtastic.wear.presentation.model.WearableRadioStatusRepository

/** Small graph shared by modes: startup state, settings, and synchronized-data stores. */
internal fun wearCommonModule(): Module = module {
    single { WearStartupState() }
    single { WearableNodeRepository() }
    single { WearableMessageRepository() }
    single { WearableChannelRepository() }
    single { WearableQuickReplyRepository() }
    single { WearableRadioStatusRepository() }
    single { WearCompanionSyncStateHolder() }
    viewModel { SettingsViewModel(get<WatchPrefs>()) }
}
