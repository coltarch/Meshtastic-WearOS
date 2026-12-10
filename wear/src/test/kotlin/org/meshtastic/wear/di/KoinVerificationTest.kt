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
import androidx.test.core.app.ApplicationProvider
import org.junit.runner.RunWith
import org.koin.android.ext.koin.androidContext
import org.koin.core.KoinApplication
import org.koin.dsl.koinApplication
import org.meshtastic.core.repository.WatchPrefs
import org.meshtastic.wear.data.WearDataLayerClient
import org.meshtastic.wear.presentation.model.WearableChannelRepository
import org.meshtastic.wear.presentation.model.WearableMessageRepository
import org.meshtastic.wear.presentation.model.WearableNodeRepository
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class KoinVerificationTest {
    private var application: KoinApplication? = null

    @AfterTest
    fun tearDown() {
        application?.close()
    }

    @Test
    fun `companion startup resolves watch preferences and synchronized repositories`() {
        application = koinApplication {
            androidContext(ApplicationProvider.getApplicationContext())
            modules(wearCommonModule(), wearPlatformModule(), wearCompanionModule())
        }

        val koin = checkNotNull(application).koin
        assertNotNull(koin.get<WatchPrefs>())
        assertNotNull(koin.get<WearableNodeRepository>())
        assertNotNull(koin.get<WearableMessageRepository>())
        assertNotNull(koin.get<WearableChannelRepository>())
        assertNotNull(koin.get<WearDataLayerClient>())
    }
}
