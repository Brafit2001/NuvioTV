package com.nuvio.tv.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerSettingsSubscriptionTest {
    private class Store(initial: Preferences) : DataStore<Preferences> {
        override val data = MutableStateFlow(initial)
        private val mutex = Mutex()
        var writes = 0

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
            mutex.withLock {
                writes++
                transform(data.value).also { data.value = it }
            }
    }

    @Test
    fun `reading migrated settings across profiles does not schedule more writes`() = runBlocking {
        val active = MutableStateFlow(1)
        val profiles = mockk<ProfileManager>()
        every { profiles.activeProfileId } returns active
        val factory = mockk<ProfileDataStoreFactory>()
        val first = Store(preferencesOf(
            booleanPreferencesKey("use_libass") to false,
            stringPreferencesKey("subtitle_preferred_language") to "es"
        ))
        val second = Store(emptyPreferences())
        every { factory.get(1, "player_settings") } returns first
        every { factory.get(2, "player_settings") } returns second
        val settings = PlayerSettingsDataStore(factory, profiles, mockk())

        assertEquals(false, settings.playerSettings.first().useLibass)
        settings.libassRenderType.first()
        active.value = 2
        assertEquals(true, settings.useLibass.first())
        active.value = 1
        assertEquals(false, settings.useLibass.first())
        assertEquals(1, first.writes)
        assertEquals(1, second.writes)
        first.data.value = emptyPreferences()
        assertEquals(true, settings.useLibass.first())
        assertEquals(2, first.writes)
    }
}
