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

import kotlinx.coroutines.Dispatchers
import org.koin.core.module.Module
import org.koin.dsl.module
import org.meshtastic.core.common.di.ApplicationCoroutineScope
import org.meshtastic.core.common.di.ApplicationCoroutineScopeImpl
import org.meshtastic.core.di.CoroutineDispatchers
import org.meshtastic.core.prefs.di.WatchDataStore
import org.meshtastic.core.prefs.di.createWatchDataStore
import org.meshtastic.core.prefs.watch.WatchPrefsImpl
import org.meshtastic.core.repository.WatchPrefs

/** Platform bindings needed by the companion-only Wear application. */
@Suppress("InjectDispatcher") // Composition root: creates the dispatchers that consumers inject.
internal fun wearPlatformModule(): Module = module {
    single { CoroutineDispatchers(io = Dispatchers.IO, main = Dispatchers.Main, default = Dispatchers.Default) }
    single<WatchDataStore> { createWatchDataStore(get(), get()) }
    single<WatchPrefs> { WatchPrefsImpl(get(), get<ApplicationCoroutineScope>()) }
    single<ApplicationCoroutineScope> { ApplicationCoroutineScopeImpl() }
}
