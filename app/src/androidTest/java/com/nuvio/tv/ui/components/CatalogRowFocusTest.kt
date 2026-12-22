package com.nuvio.tv.ui.components

import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.Border
import com.nuvio.tv.LocalSidebarExpanded
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PLACEHOLDER_IMAGE_URL
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.ui.screens.home.EmptyHomeMessage
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CatalogRowFocusTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun focusRingMovesWithTheRemoteAndReturnsAfterFastScrolling() {
        val first = FocusRequester()
        val scrolling = mutableStateOf(false)
        compose.setContent {
            NuvioTheme {
                Row {
                    for (id in listOf("first", "second")) {
                        LightweightCard(
                            onClick = {},
                            modifier = Modifier.size(60.dp).testTag(id)
                                .then(if (id == "first") Modifier.focusRequester(first) else Modifier),
                            shape = RectangleShape,
                            containerColor = Color.Black,
                            focusedBorder = Border(BorderStroke(8.dp, Color.Red)),
                            focusChromeHidden = scrolling
                        ) {}
                    }
                }
            }
        }
        fun edge(id: String): Color {
            val pixels = compose.onNodeWithTag(id).captureToImage().toPixelMap()
            return pixels[1, pixels.height / 2]
        }
        compose.runOnIdle { first.requestFocus() }
        assertEquals(Color.Red, edge("first"))
        assertEquals(Color.Black, edge("second"))
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals(Color.Black, edge("first"))
        assertEquals(Color.Red, edge("second"))
        compose.runOnIdle { scrolling.value = true }
        assertEquals(Color.Black, edge("second"))
        compose.runOnIdle { scrolling.value = false }
        assertEquals(Color.Red, edge("second"))
        compose.onNodeWithTag("second").assertIsFocused()
    }

    @Test
    fun emptyHomeTakesFocusOnlyAfterTheSidebarCloses() {
        var sidebarOpen by mutableStateOf(true)
        compose.setContent {
            NuvioTheme {
                CompositionLocalProvider(LocalSidebarExpanded provides sidebarOpen) {
                    EmptyHomeMessage("Empty catalog")
                }
            }
        }
        compose.onNodeWithText("Empty catalog").assertIsNotFocused()
        compose.runOnIdle { sidebarOpen = false }
        compose.onNodeWithText("Empty catalog").assertIsFocused()
    }

    @Test
    fun gridNavigationKeepsLongPressSeparateFromOpeningTheFocusedMovie() {
        val first = FocusRequester()
        val actions = mutableListOf<String>()
        val movie = MetaPreview(
            id = "one", name = "First", type = ContentType.MOVIE,
            poster = null, posterShape = PosterShape.POSTER, background = null,
            logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
        )
        compose.setContent {
            NuvioTheme {
                Row {
                    GridContentCard(movie, { actions.add("open one") }, focusRequester = first)
                    GridContentCard(
                        movie.copy(id = "two", name = "Second"),
                        onClick = { actions.add("open two") },
                        onLongPress = { actions.add("options two") }
                    )
                }
            }
        }
        val remote = InstrumentationRegistry.getInstrumentation()
        compose.runOnIdle { first.requestFocus() }
        compose.onNodeWithContentDescription("First").assertIsFocused()
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.onNodeWithContentDescription("Second").assertIsFocused()
        val down = SystemClock.uptimeMillis()
        val select = KeyEvent.KEYCODE_DPAD_CENTER
        remote.sendKeySync(KeyEvent(down, down, KeyEvent.ACTION_DOWN, select, 0))
        remote.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, select, 1))
        remote.sendKeySync(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, select, 0))
        compose.runOnIdle { assertEquals(listOf("options two"), actions) }
        remote.sendKeyDownUpSync(select)
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.onNodeWithContentDescription("First").assertIsFocused()
        remote.sendKeyDownUpSync(select)
        compose.runOnIdle { assertEquals(listOf("options two", "open two", "open one"), actions) }
    }

    @Test
    fun focusedSkeletonOnlyRequestsMetadataAndOpensOnceItsMovieArrives() {
        val skeleton = MetaPreview(
            id = "__placeholder_movies_0", name = " ", type = ContentType.MOVIE,
            poster = PLACEHOLDER_IMAGE_URL, posterShape = PosterShape.POSTER, background = null,
            logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
        )
        val movie = skeleton.copy(id = "movie-1", name = "First", poster = null)
        var row by mutableStateOf(
            CatalogRow(
                addonId = "test", addonName = "Test", addonBaseUrl = "https://example.test",
                catalogId = "movies", catalogName = "Movies", type = ContentType.MOVIE,
                items = List(8) { skeleton.copy(id = "__placeholder_movies_$it") },
                isLoading = true, hasMore = false
            )
        )
        val indices = mutableListOf<Int>()
        val metadata = mutableListOf<String>()
        val opened = mutableListOf<String>()
        compose.setContent {
            NuvioTheme {
                CatalogRowSection(
                    catalogRow = row,
                    focusedItemIndex = if (row.isLoading) 0 else -1,
                    onItemFocused = { indices.add(it) },
                    onItemFocus = { metadata.add(it.id) },
                    onItemClick = { id, _, _ -> opened.add(id) }
                )
            }
        }
        val remote = InstrumentationRegistry.getInstrumentation()
        compose.waitForIdle()
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle {
            assertEquals(listOf(0), indices)
            assertTrue(metadata.isEmpty())
            assertTrue(opened.isEmpty())
            row = row.copy(items = listOf(movie, movie.copy(id = "movie-2")), isLoading = false)
        }
        compose.runOnIdle { assertEquals(listOf(movie.id), metadata) }
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.runOnIdle { assertEquals(listOf(movie.id, "movie-2"), metadata) }
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_LEFT)
        compose.runOnIdle { assertEquals(listOf(movie.id, "movie-2", movie.id), metadata) }
        remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals(listOf(movie.id), opened) }
    }
}
