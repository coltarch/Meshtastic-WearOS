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
@file:Suppress("ModifierMissing")

package org.meshtastic.wear.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.SwitchButtonDefaults
import androidx.wear.compose.material3.Text
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.meshtastic.core.resources.Res
import org.meshtastic.core.resources.cancel
import org.meshtastic.core.resources.display
import org.meshtastic.core.resources.watch_settings_title
import org.meshtastic.core.resources.wear_alternate_colors
import org.meshtastic.core.resources.wear_phone_connection
import org.meshtastic.core.resources.wear_phone_linked
import org.meshtastic.core.resources.wear_phone_linked_description
import org.meshtastic.core.resources.wear_relink_confirm
import org.meshtastic.core.resources.wear_relink_description
import org.meshtastic.core.resources.wear_relink_phone
import org.meshtastic.core.resources.wear_relink_unavailable
import org.meshtastic.core.resources.wear_sync_now
import org.meshtastic.wear.data.WearCompanionSyncState
import org.meshtastic.wear.presentation.components.CompanionSyncStatus
import org.meshtastic.wear.presentation.components.SectionHeader

@Composable
fun SettingsScreen(viewModel: SettingsViewModel = koinViewModel()) {
    val highContrastMode by viewModel.highContrastModeEnabled.collectAsStateWithLifecycle()

    val listState = rememberTransformingLazyColumnState()

    ScreenScaffold(scrollState = listState) { padding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = padding,
            modifier = Modifier.fillMaxSize().background(COLOR_BG_DEEP),
        ) {
            item { SectionHeader(stringResource(Res.string.watch_settings_title)) }

            item { CompanionConnectionSection() }

            item { PhoneRelinkSection() }

            item {
                DisplaySection(
                    highContrastMode = highContrastMode,
                    onHighContrastModeChange = { viewModel.setHighContrastModeEnabled(it) },
                )
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@Composable
private fun CompanionConnectionSection(viewModel: CompanionConnectionViewModel = koinViewModel()) {
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    PhoneConnectionSection(state = connectionState, onRefreshClick = viewModel::refreshPhoneLink)
}

@Composable
private fun PhoneRelinkSection(viewModel: CompanionConnectionViewModel = koinViewModel()) {
    val phone by viewModel.relinkCandidate.collectAsStateWithLifecycle()
    val failed by viewModel.relinkFailed.collectAsStateWithLifecycle()
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        val candidate = phone
        if (candidate == null) {
            Button(onClick = viewModel::lookForResetPhone, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.wear_relink_phone))
            }
            if (failed) {
                Text(stringResource(Res.string.wear_relink_unavailable), style = MaterialTheme.typography.bodySmall)
            }
        } else {
            Text(
                stringResource(Res.string.wear_relink_description, candidate.name),
                style = MaterialTheme.typography.bodySmall,
            )
            Button(onClick = viewModel::confirmRelink, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.wear_relink_confirm))
            }
            Button(onClick = viewModel::cancelRelink, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.cancel))
            }
        }
    }
}

@Composable
private fun PhoneConnectionSection(state: WearCompanionSyncState, onRefreshClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        Text(
            text = stringResource(Res.string.wear_phone_connection),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = COLOR_TEXT_SECONDARY,
            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
        )

        if (state == WearCompanionSyncState.Ready) {
            Text(
                text = stringResource(Res.string.wear_phone_linked),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            )
            Text(
                text = stringResource(Res.string.wear_phone_linked_description),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            )
            Button(onClick = onRefreshClick, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(Res.string.wear_sync_now))
            }
        } else {
            CompanionSyncStatus(state = state, onRetry = onRefreshClick)
        }
    }
}

@Composable
private fun DisplaySection(highContrastMode: Boolean, onHighContrastModeChange: (Boolean) -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp)) {
        Text(
            text = stringResource(Res.string.display),
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = COLOR_TEXT_SECONDARY,
            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
        )

        SwitchButton(
            checked = highContrastMode,
            onCheckedChange = onHighContrastModeChange,
            modifier = Modifier.fillMaxWidth(),
            colors = SwitchButtonDefaults.switchButtonColors(uncheckedContainerColor = COLOR_SURFACE2),
            label = {
                Text(
                    text = stringResource(Res.string.wear_alternate_colors),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = COLOR_TEXT_PRIMARY,
                )
            },
            secondaryLabel = {
                Text(
                    text = if (highContrastMode) "Grey theme enabled" else "OLED mode enabled",
                    fontSize = 9.sp,
                    color = COLOR_TEXT_SECONDARY,
                )
            },
        )
    }
}
