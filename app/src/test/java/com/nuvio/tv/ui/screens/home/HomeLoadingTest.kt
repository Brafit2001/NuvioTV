package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.catalogRowLegacyKey
import com.nuvio.tv.domain.model.stableKey
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeLoadingTest {
    @Test
    fun `rating prefetch takes the focused and next visible row in display order with current data`() {
        val first = movieRow("first")
        val second = movieRow("second")
        val third = movieRow("third")
        val updated = first.copy(items = listOf(first.items.single().copy(id = "fresh")))
        val state = HomeUiState(
            homeRows = listOf(second, first, third).map(HomeRow::Catalog),
            catalogRows = listOf(updated, second, third)
        )
        assertEquals(listOf("second", "fresh"), state.ratingCandidatesForRow(second.stableKey()).map { it.id })
        assertEquals(third.items, state.ratingCandidatesForRow(third.stableKey()))
        assertEquals(emptyList<MetaPreview>(), state.ratingCandidatesForRow("gone"))
    }

    @Test
    fun `rating prefetch leaves a loading row alone and never skips ahead to a third row`() {
        val first = movieRow("first")
        val loading = movieRow("__placeholder_movies_0").copy(isLoading = true)
        val third = movieRow("third")
        val state = HomeUiState(homeRows = listOf(first, loading, third).map(HomeRow::Catalog))
        assertEquals(first.items, state.ratingCandidatesForRow(first.stableKey()))
        assertEquals(third.items, state.ratingCandidatesForRow(loading.stableKey()))
        val catalogOnly = HomeUiState(catalogRows = listOf(first, third))
        assertEquals(first.items + third.items, catalogOnly.ratingCandidatesForRow(first.stableKey()))
    }

    private fun movieRow(id: String) = CatalogRow(
        addonId = "test", addonName = "Test", addonBaseUrl = "https://example.test",
        catalogId = id, catalogName = id, type = ContentType.MOVIE,
        items = listOf(MetaPreview(
            id = id, name = id, type = ContentType.MOVIE, poster = null, posterShape = PosterShape.POSTER,
            background = null, logo = null, description = null, releaseInfo = null, imdbRating = null, genres = emptyList()
        ))
    )

    @Test
    fun `empty and failed rows make room for the next preferred catalogs without loading the entire list`() {
        val order = listOf("favorite", "collection", "bad", "loading", "new", "drama", "more")
        val pending = setOf("drama", "more", "new")
        val unresolved = pending + setOf("favorite", "bad", "loading")
        assertEquals(emptyList<String>(), nextStartupCatalogs(order, unresolved, pending, 3))
        assertEquals(listOf("new"), nextStartupCatalogs(order, unresolved - "bad", pending, 3))
        val stillLoading = unresolved - setOf("bad", "favorite")
        assertEquals(listOf("drama"), nextStartupCatalogs(order, stillLoading, pending - "new", 3))
        assertEquals(emptyList<String>(), nextStartupCatalogs(order, emptySet(), pending, 3))
    }

    @Test
    fun `a single step is immediate and a held direction settles after its final step`() = runTest {
        val focus = MutableSharedFlow<Pair<String?, Int>>()
        var rapid = false
        backgroundScope.launch {
            focus.trackRapidHorizontalMoves({ testScheduler.currentTime }) { rapid = it }
        }
        runCurrent()
        suspend fun move(row: String, index: Int, afterMs: Long) {
            advanceTimeBy(afterMs)
            focus.emit(row to index)
            runCurrent()
        }
        move("movies", 0, 0)
        move("movies", 1, 20)
        assertEquals(false, rapid)
        move("movies", 2, 60)
        assertEquals(true, rapid)
        move("movies", 3, 100)
        advanceTimeBy(179)
        runCurrent()
        assertEquals(true, rapid)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(false, rapid)

        move("movies", 2, 50)
        assertEquals(false, rapid)
        move("movies", 1, 50)
        assertEquals(true, rapid)
        move("series", 0, 20)
        move("series", 1, 10)
        assertEquals(false, rapid)
    }

    @Test
    fun `prefetch follows the scroll direction and never reloads visible cards`() {
        assertEquals(listOf(8, 9), posterPrefetchIndices(3..7, 10, backwards = false, distance = 3).toList())
        assertEquals(listOf(2, 1, 0), posterPrefetchIndices(3..7, 10, backwards = true, distance = 3).toList())
        assertEquals(emptyList<Int>(), posterPrefetchIndices(0..5, 6, backwards = true, distance = 3).toList())
        assertEquals(emptyList<Int>(), posterPrefetchIndices(6..8, 3, backwards = true, distance = 3).toList())
        assertEquals(emptyList<Int>(), posterPrefetchIndices(IntRange.EMPTY, 8, backwards = false, distance = 3).toList())
    }

    @Test
    fun `the first request follows visible order and unlisted rows retain provider order`() {
        val addon = Addon(
            id = "films", name = "Films", version = "1", description = null,
            logo = null, baseUrl = "https://example.test", catalogs = emptyList(),
            types = listOf(ContentType.MOVIE), resources = emptyList()
        )
        val catalogs = listOf("popular", "drama", "recent", "awards", "favorites").map {
            addon to CatalogDescriptor(type = ContentType.MOVIE, id = it, name = it)
        }
        val order = listOf(
            "collection_1", catalogRowLegacyKey("films", "movie", "favorites"),
            catalogRowLegacyKey("films", "movie", "recent")
        )

        assertEquals(
            listOf("favorites", "recent", "popular", "drama", "awards"),
            prioritizeHomeCatalogs(catalogs, order).map { it.second.id }
        )
    }

    @Test
    fun `home gets the first snapshot immediately and only the latest change in a burst`() = runTest {
        val snapshots = MutableSharedFlow<String>()
        val delivered = mutableListOf<String>()
        backgroundScope.launch { snapshots.debounceUpdates(300).toList(delivered) }
        runCurrent()

        snapshots.emit("saved")
        runCurrent()
        assertEquals(listOf("saved"), delivered)

        snapshots.emit("partial")
        advanceTimeBy(200)
        snapshots.emit("synced")
        advanceTimeBy(299)
        assertEquals(listOf("saved"), delivered)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("saved", "synced"), delivered)
    }

    @Test
    fun `a new collector never inherits an earlier profiles delay`() = runTest {
        val snapshots = MutableSharedFlow<String>()
        val updates = snapshots.debounceUpdates(300)
        val old = mutableListOf<String>()
        val first = backgroundScope.launch { updates.toList(old) }
        runCurrent()
        snapshots.emit("old")
        runCurrent()
        snapshots.emit("pending")
        first.cancel()

        val current = mutableListOf<String>()
        backgroundScope.launch { updates.toList(current) }
        runCurrent()
        snapshots.emit("new")
        runCurrent()
        assertEquals(listOf("new"), current)
        advanceTimeBy(500)
        assertEquals(listOf("old"), old)
    }
}
