package com.nuvio.tv.ui.screens.library

import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.domain.model.LibraryEntry
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Pins the library order, filters and facet counts the grid shows. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class LibraryVisibleItemsTest {
    @get:Rule
    val mainDispatcher = MainDispatcherRule()

    private fun LibraryViewModelTestFixture.entry(
        id: String, type: String, name: String, year: String?, genres: List<String>, listedAt: Long
    ) = LibraryEntry(
        id = id, type = type, name = name, poster = null, background = null, logo = null, description = null,
        releaseInfo = year, imdbRating = null, genres = genres, addonBaseUrl = null,
        listKeys = setOf(tab.key), listedAt = listedAt
    )

    private fun populated(): LibraryViewModelTestFixture = LibraryViewModelTestFixture().apply {
        items.value = listOf(
            entry("a", "series", "The Walking Dead", "2010–2022", listOf("Drama", "Horror"), 3),
            entry("b", "movie", "An American Tail", "1986", listOf("Animation"), 1),
            entry("c", "movie", "Zodiac", "2007", listOf("Drama", "Crime"), 2),
            entry("d", "movie", "a Quiet Place", "2018", listOf("Horror"), 4),
            entry("e", "movie", "Theory of Everything", "2014", listOf("Drama"), 5),
            entry("f", "movie", "Unknown", null, emptyList(), 5),
        )
    }

    private val LibraryViewModelTestFixture.visibleIds get() = viewModel.uiState.value.visibleItems.map { it.id }

    @Test
    fun `sorts by title ignoring leading articles, by added date and by release year`() = runTest {
        val f = populated()
        runCurrent()
        for ((option, ids) in listOf(
            LibrarySortOption.TITLE_ASC to listOf("b", "d", "e", "f", "a", "c"),
            LibrarySortOption.TITLE_DESC to listOf("c", "a", "f", "e", "d", "b"),
            // Equal dates fall back to the title.
            LibrarySortOption.ADDED_DESC to listOf("e", "f", "d", "a", "c", "b"),
            LibrarySortOption.ADDED_ASC to listOf("b", "c", "a", "d", "e", "f"),
            // Items without a year go last in both directions.
            LibrarySortOption.RELEASED_DESC to listOf("d", "e", "a", "c", "b", "f"),
            LibrarySortOption.RELEASED_ASC to listOf("b", "c", "a", "e", "d", "f"),
        )) {
            f.viewModel.onSelectSortOption(option)
            runCurrent()
            assertEquals(option.name, ids, f.visibleIds)
        }
    }

    @Test
    fun `genre, year, type and watched filters narrow the list and count the other facets`() = runTest {
        val f = populated()
        runCurrent()
        f.viewModel.onSelectSortOption(LibrarySortOption.TITLE_ASC)
        runCurrent()
        val state = { f.viewModel.uiState.value }
        assertEquals(listOf("Animation" to 1, "Crime" to 1, "Drama" to 3, "Horror" to 2),
            state().availableGenres.map { it.key to it.count })
        assertEquals(listOf("2018" to 1, "2014" to 1, "2010" to 1, "2007" to 1, "1986" to 1),
            state().availableYears.map { it.key to it.count })
        assertEquals(listOf(LibraryTypeTab.ALL_KEY, "movie", "series"), state().availableTypeTabs.map { it.key })

        f.viewModel.onSelectGenre("drama")
        runCurrent()
        assertEquals(listOf("e", "a", "c"), f.visibleIds)
        assertEquals(listOf("2014", "2010", "2007"), state().availableYears.map { it.key })

        f.viewModel.onSelectTypeTab(LibraryTypeTab("movie", "Movies"))
        runCurrent()
        assertEquals(listOf("e", "c"), f.visibleIds)

        f.viewModel.onSelectGenre(null)
        f.viewModel.onSelectYear("2018")
        runCurrent()
        assertEquals(listOf("d"), f.visibleIds)
        assertEquals(listOf("Horror" to 1), state().availableGenres.map { it.key to it.count })

        f.viewModel.onSelectYear(null)
        f.viewModel.onSelectTypeTab(LibraryTypeTab(LibraryTypeTab.ALL_KEY, "All"))
        f.watchedMovies.value = setOf("c", "f")
        f.watchedSeries.value = setOf("a")
        f.viewModel.onSelectWatchedFilter(LibraryWatchedFilter.WATCHED)
        runCurrent()
        assertEquals(listOf("f", "a", "c"), f.visibleIds)
        f.viewModel.onSelectWatchedFilter(LibraryWatchedFilter.UNWATCHED)
        runCurrent()
        assertEquals(listOf("b", "d", "e"), f.visibleIds)
        // A series id only counts as watched through the series set.
        f.watchedMovies.value = setOf("a", "b")
        runCurrent()
        assertEquals(listOf("d", "e", "f", "c"), f.visibleIds)
    }
}
