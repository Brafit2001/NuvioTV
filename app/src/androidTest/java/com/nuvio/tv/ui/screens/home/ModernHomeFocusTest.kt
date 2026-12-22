package com.nuvio.tv.ui.screens.home

import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.LocalContentFocusRequester
import com.nuvio.tv.LocalSidebarExpanded
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PLACEHOLDER_IMAGE_URL
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ModernHomeFocusTest {
    @get:Rule val compose = createComposeRule()

    private val remote = InstrumentationRegistry.getInstrumentation()
    private val actions = mutableListOf<String>()
    private val settled = mutableListOf<String>()
    private val activeRows = mutableListOf<String?>()
    private val content = FocusRequester()
    private val sidebar = FocusRequester()
    private val expanded = mutableStateOf(false)
    private val loading = mutableStateOf(false)

    private fun catalog(placeholder: Boolean): HomeUiState {
        val rows = listOf("Movies", "Popular", "Latest").map { title ->
            CatalogRow(
                addonId = "test", addonName = "Test", addonBaseUrl = "https://example.test",
                catalogId = title, catalogName = title, type = ContentType.MOVIE,
                items = List(10) { index ->
                    val movie = MetaPreview(
                        id = "$title-$index", name = "$title $index", type = ContentType.MOVIE,
                        poster = "android.resource://android/${android.R.drawable.ic_media_play}",
                        posterShape = PosterShape.POSTER, background = null, logo = null,
                        description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
                    )
                    if (placeholder) movie.copy(
                        id = "__placeholder_${title}_$index", name = " ", poster = PLACEHOLDER_IMAGE_URL
                    ) else movie
                },
                isLoading = placeholder, hasMore = false
            )
        }
        val presentation = buildModernHomePresentation(
            ModernHomePresentationInput(
                homeRows = emptyList(), catalogRows = rows, continueWatchingItems = emptyList(),
                upcomingItems = emptyList(), useLandscapePosters = false, showCatalogTypeSuffix = false,
                showFullReleaseDate = true, showImdbRatings = false, localeTag = "en"
            ),
            ModernCarouselRowBuildCache(),
            remote.targetContext
        )
        return HomeUiState(
            catalogRows = rows, isLoading = placeholder, posterLabelsEnabled = false,
            modernHomePresentation = presentation
        )
    }

    private fun showHome(saved: HomeScreenFocusState): ModernHomePresentationState {
        val loaded = catalog(placeholder = false)
        val placeholders = if (loading.value) catalog(placeholder = true) else loaded
        val enriching = mutableStateOf<String?>(null)
        val enriched = mutableStateOf(emptyMap<String, MetaPreview>())
        val failures = mutableStateOf(emptySet<String>())
        compose.setContent {
            NuvioTheme {
                CompositionLocalProvider(
                    LocalContentFocusRequester provides content,
                    LocalSidebarExpanded provides expanded.value
                ) {
                    val ui = if (loading.value) placeholders else loaded
                    ModernHomeContent(
                        uiState = ui, modernPresentation = ui.modernHomePresentation, focusState = saved,
                        enrichingItemId = enriching, enrichedPreviews = enriched, failedEnrichmentIds = failures,
                        onItemFocus = { settled.add(it.id) },
                        onFocusedRowKeyChanged = { activeRows.add(it) },
                        onNavigateToDetail = { id, _, _ -> actions.add("open $id") },
                        onCatalogItemLongPress = { item, _ -> actions.add("options ${item.id}") },
                        onContinueWatchingClick = {}, onRequestTrailerPreview = { _, _, _, _ -> },
                        onLoadMoreCatalog = { _, _, _ -> }, onRemoveContinueWatching = { _, _, _, _ -> },
                        onSaveFocusState = { _, _, _, _, _, _, _, _ -> }
                    )
                    Box(Modifier.size(1.dp).testTag("sidebar").focusRequester(sidebar).focusable())
                }
            }
        }
        return loaded.modernHomePresentation
    }

    @Test
    fun placeholderKeepsFocusButOnlyTheLoadedMovieCanOpen() {
        loading.value = true
        showHome(HomeScreenFocusState())
        compose.mainClock.advanceTimeBy(300)
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertEquals(emptyList<String>(), actions)
            assertEquals(emptyList<String>(), settled)
            loading.value = false
        }
        compose.onNodeWithContentDescription("Movies 0").assertIsFocused()
        compose.mainClock.advanceTimeBy(300)
        compose.runOnIdle { assertEquals(listOf("Movies-0"), settled) }
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals(listOf("open Movies-0"), actions) }
    }

    @Test
    fun releasingHeldDirectionsLandsOnTheVisibleRowAndRestoresItsMovie() {
        showHome(HomeScreenFocusState())
        compose.onNodeWithContentDescription("Movies 0").assertIsFocused()

        fun hold(key: Int, repeats: Int) {
            val down = SystemClock.uptimeMillis()
            remote.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, key, 0))
            compose.waitForIdle()
            repeat(repeats) { index ->
                // The remote's repeat gate uses the Android clock, independently of Compose.
                SystemClock.sleep(95)
                remote.sendKeySync(
                    KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, key, index + 1)
                )
                compose.mainClock.advanceTimeBy(96)
            }
            remote.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, key, 0))
            compose.mainClock.advanceTimeBy(300)
        }

        hold(KeyEvent.KEYCODE_DPAD_RIGHT, repeats = 3)
        compose.onNodeWithContentDescription("Movies 4").assertIsFocused()
        hold(KeyEvent.KEYCODE_DPAD_DOWN, repeats = 4)
        compose.onNodeWithContentDescription("Latest 0").assertIsFocused()
        hold(KeyEvent.KEYCODE_DPAD_UP, repeats = 4)
        compose.onNodeWithContentDescription("Movies 4").assertIsFocused()
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals(listOf("open Movies-4"), actions) }
    }

    @Test
    fun returningToARowRestoresTheMovieAndSelectOnlyOpensItOnce() {
        val presentation = showHome(HomeScreenFocusState(hasSavedFocus = true, focusedItemIndex = 1))
        compose.onNodeWithContentDescription("Movies 1").assertIsFocused()
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithContentDescription("Movies 2").assertIsFocused()
        val movies = presentation.rows[0].key
        val popular = presentation.rows[1].key
        compose.runOnIdle { assertEquals(listOf(movies), activeRows) }
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
        compose.onNodeWithContentDescription("Popular 0").assertIsFocused()
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_UP)
        compose.onNodeWithContentDescription("Movies 2").assertIsFocused()
        compose.mainClock.advanceTimeBy(300)
        compose.runOnIdle {
            assertEquals("Movies-2", settled.last())
            assertEquals(listOf(movies, popular, movies), activeRows)
            expanded.value = true
            sidebar.requestFocus()
        }
        compose.mainClock.advanceTimeBy(300)
        compose.onNodeWithTag("sidebar").assertIsFocused()
        compose.runOnIdle {
            expanded.value = false
            content.requestFocus()
        }
        compose.onNodeWithContentDescription("Movies 2").assertIsFocused()

        val down = SystemClock.uptimeMillis()
        val select = KeyEvent.KEYCODE_DPAD_CENTER
        remote.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, select, 0))
        remote.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, select, 1))
        remote.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, select, 0))
        compose.runOnIdle { assertEquals(listOf("options Movies-2"), actions) }
        remote.sendKeyDownUpSync(select)
        compose.runOnIdle { assertEquals(listOf("options Movies-2", "open Movies-2"), actions) }
    }
}
