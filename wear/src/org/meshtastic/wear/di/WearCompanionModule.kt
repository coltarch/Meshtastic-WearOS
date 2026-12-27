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
import org.meshtastic.wear.data.PlayServicesWearDataLayerClient
import org.meshtastic.wear.data.WearCompanionSyncStateHolder
import org.meshtastic.wear.data.WearDataLayerClient
import org.meshtastic.wear.notifications.WatchNotificationManager
import org.meshtastic.wear.presentation.ChannelsViewModel
import org.meshtastic.wear.presentation.ChatViewModel
import org.meshtastic.wear.presentation.CompanionConnectionViewModel
import org.meshtastic.wear.presentation.MessagesViewModel
import org.meshtastic.wear.presentation.NodeDetailsViewModel
import org.meshtastic.wear.presentation.NodesViewModel
import org.meshtastic.wear.presentation.model.WearableChannelRepository
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.meshtastic.wear.presentation.model.WearableQuickReplyRepository
import org.meshtastic.wear.presentation.model.WearableRadioStatusRepository

/** Phone-synchronized graph. No direct-radio, database, network, USB, or worker definitions are included. */
internal fun wearCompanionModule(): Module = module {
    single { CompanionGraphMarker }
    single<WearDataLayerClient> {
        PlayServicesWearDataLayerClient(get(), get<WearCompanionSyncStateHolder>(), get()) {
            get<WearableNodeRepository>().updateNodes(emptyList())
            get<WearableChannelRepository>().updateChannels(emptyList())
            get<WearableMessageRepository>().updateMessages(emptyList())
            get<WearableQuickReplyRepository>().clear()
            get<WearableRadioStatusRepository>().updateStatus(null)
            WatchNotificationManager(get<android.app.Application>()).cancelSyncedMessages()
        }
    }
    viewModel { ChannelsViewModel(get<WearableChannelRepository>(), get<WearDataLayerClient>()) }
    viewModel {
        MessagesViewModel(
            get<WearableMessageRepository>(),
            get<WearableChannelRepository>(),
            get<WearDataLayerClient>(),
        )
    }
    viewModel {
        ChatViewModel(
            get<WearableMessageRepository>(),
            get<WearableChannelRepository>(),
            get<WearableQuickReplyRepository>(),
            get<WearDataLayerClient>(),
            get(),
        )
    }
    viewModel { NodesViewModel(get<WearableNodeRepository>(), get<WearDataLayerClient>()) }
    viewModel { NodeDetailsViewModel(get<WearDataLayerClient>()) }
    viewModel { CompanionConnectionViewModel(get<WearDataLayerClient>()) }
}

internal data object CompanionGraphMarker
