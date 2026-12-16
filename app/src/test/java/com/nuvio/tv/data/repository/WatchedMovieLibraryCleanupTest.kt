package com.nuvio.tv.data.repository

import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.WatchedItem
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchedMovieLibraryCleanupTest {
    private val savedMovie = libraryItem("tt1", "movie", addedAt = 100L)
    private val resavedMovie = libraryItem("tt2", "movie", addedAt = 500L)
    private val series = libraryItem("tt3", "series", addedAt = 100L)
    private val unwatchedMovie = libraryItem("tt4", "movie", addedAt = 100L)
    private val library = listOf(savedMovie, resavedMovie, series, unwatchedMovie)
    private val watched = listOf(
        watched("tt1", "movie", watchedAt = 200L),
        watched("tt2", "movie", watchedAt = 300L),
        watched("tt3", "series", watchedAt = 300L),
        watched("tt4", "series", watchedAt = 300L, season = 1, episode = 1),
    )

    @Test
    fun `movies watched after saving leave the library`() {
        assertEquals(
            listOf(savedMovie),
            watchedMovieLibraryRemovals(library, watched, includeWatchedBeforeSaving = false)
        )
    }

    @Test
    fun `first pass also removes movies watched before saving`() {
        assertEquals(
            listOf(savedMovie, resavedMovie),
            watchedMovieLibraryRemovals(library, watched, includeWatchedBeforeSaving = true)
        )
    }

    private fun libraryItem(id: String, type: String, addedAt: Long) = SavedLibraryItem(
        id = id,
        type = type,
        name = id,
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null,
        addedAt = addedAt
    )

    private fun watched(id: String, type: String, watchedAt: Long, season: Int? = null, episode: Int? = null) =
        WatchedItem(contentId = id, contentType = type, title = id, season = season, episode = episode, watchedAt = watchedAt)
}
