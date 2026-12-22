package com.nuvio.tv.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.HomeLayout
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeLayoutSnapshotTest {
    private val active = MutableStateFlow(1)
    private val profiles = mockk<ProfileManager> {
        every { activeProfileId } returns active
        every { this@mockk.profiles } returns MutableStateFlow(emptyList())
    }
    private val first = MutableStateFlow(emptyPreferences())
    private val second = MutableStateFlow(emptyPreferences())
    private val factory = mockk<ProfileDataStoreFactory> {
        every { get(1, "layout_settings") } returns mockk<DataStore<Preferences>> {
            every { data } returns first
        }
        every { get(2, "layout_settings") } returns mockk<DataStore<Preferences>> {
            every { data } returns second
        }
    }

    @Test
    fun `a profile switch delivers layout and sidebar together without a mixed frame`() = runTest {
        first.value = preferencesOf(
            stringPreferencesKey("selected_layout") to "CLASSIC",
            booleanPreferencesKey("glass_sidepanel_enabled") to true
        )
        val settings = LayoutPreferenceDataStore(factory, profiles)
        val seen = mutableListOf<Pair<HomeLayout, Boolean>>()
        backgroundScope.launch {
            settings.observeLayout { it.selectedLayout to it.modernSidebarEnabled }.toList(seen)
        }
        runCurrent()
        active.value = 2
        runCurrent()
        first.value = emptyPreferences()
        second.value = preferencesOf(
            stringPreferencesKey("selected_layout") to "GRID",
            booleanPreferencesKey("modern_sidebar_enabled") to true
        )
        runCurrent()
        assertEquals(
            listOf(HomeLayout.CLASSIC to true, HomeLayout.MODERN to false, HomeLayout.GRID to true),
            seen
        )
    }

    @Test
    fun `each profile signals its initial layout even when both use the same defaults`() = runTest {
        val settings = LayoutPreferenceDataStore(factory, profiles)
        val seen = mutableListOf<HomeLayout>()
        backgroundScope.launch { settings.observeLayout { it.selectedLayout }.toList(seen) }
        runCurrent()
        first.value = preferencesOf(booleanPreferencesKey("modern_sidebar_enabled") to true)
        runCurrent()
        active.value = 2
        runCurrent()
        active.value = 1
        runCurrent()
        assertEquals(listOf(HomeLayout.MODERN, HomeLayout.MODERN, HomeLayout.MODERN), seen)
    }

    @Test
    fun `first layout keeps the legacy hero choice and validates saved sizes`() = runTest {
        first.value = preferencesOf(
            stringPreferencesKey("hero_catalog_key") to "  favorite  ",
            intPreferencesKey("poster_card_width_dp") to -8,
            stringPreferencesKey("selected_layout") to "retired"
        )
        val settings = LayoutPreferenceDataStore(factory, profiles)
        val layout = settings.observeLayout {
            Triple(it.selectedLayout, it.heroCatalogSelections, it.posterCardWidthDp)
        }.first()
        assertEquals(Triple(HomeLayout.MODERN, listOf("favorite"), 126), layout)
        assertEquals(layout.second, settings.heroCatalogSelections.first())
        assertEquals(layout.third, settings.posterCardWidthDp.first())
    }

    @Test
    fun `a late profile update keeps the catalog in sync with shared addons`() = runTest {
        active.value = 2
        val profile = UserProfile(2, "TV", "#123456")
        val available = MutableStateFlow(listOf(profile))
        every { profiles.profiles } returns available
        val order = stringPreferencesKey("home_catalog_order_keys")
        first.value = preferencesOf(order to """["shared"]""")
        second.value = preferencesOf(order to """["local"]""")
        val settings = LayoutPreferenceDataStore(factory, profiles)
        val seen = mutableListOf<List<String>>()
        backgroundScope.launch { settings.homeCatalogSettings.collect { seen.add(it.orderKeys) } }
        runCurrent()
        available.value = listOf(profile.copy(usesPrimaryAddons = true))
        runCurrent()
        second.value = preferencesOf(order to """["hidden"]""")
        runCurrent()
        available.value = listOf(profile)
        runCurrent()
        assertEquals(listOf(listOf("local"), listOf("shared"), listOf("hidden")), seen)
    }

    @Test
    fun `a shared catalog starts with primary order exclusions and titles but local layout`() = runTest {
        every { profiles.profiles } returns MutableStateFlow(
            listOf(UserProfile(2, "TV", "#123456", usesPrimaryAddons = true))
        )
        first.value = preferencesOf(
            stringPreferencesKey("home_catalog_order_keys") to """["b", "a", "b"]""",
            stringPreferencesKey("disabled_home_catalog_keys") to """["a"]""",
            stringPreferencesKey("custom_catalog_titles") to """{"b":"Films"}"""
        )
        second.value = preferencesOf(
            stringPreferencesKey("selected_layout") to "CLASSIC",
            stringPreferencesKey("home_catalog_order_keys") to """["other"]""",
            booleanPreferencesKey("follow_addons_order") to true
        )
        active.value = 2
        val settings = LayoutPreferenceDataStore(factory, profiles)
        val catalog = settings.homeCatalogSettings.first()
        assertEquals(listOf("b", "a"), catalog.orderKeys)
        assertEquals(setOf("a"), catalog.disabledKeys)
        assertEquals(mapOf("b" to "Films"), catalog.customTitles)
        assertEquals(settings.homeCatalogOrderKeys.first(), catalog.orderKeys)
        assertEquals(settings.disabledHomeCatalogKeys.first().toSet(), catalog.disabledKeys)
        assertEquals(settings.customCatalogTitles.first(), catalog.customTitles)
        assertEquals(true, settings.followAddonsOrder.first())
        assertEquals(HomeLayout.CLASSIC, settings.selectedLayout.first())
    }
}
