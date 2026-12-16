package com.nuvio.tv.ui.screens.stream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamPlaybackMetaTest {
    private val movie = StreamScreenUiState(poster = "poster", backdrop = "backdrop", logo = "logo", year = "2024")

    @Test fun `episodes need metadata for next episode even with complete artwork`() {
        assertTrue(movie.copy(season = 1, episode = 2).needsPlaybackMeta)
    }

    @Test fun `only movies with a year and complete artwork can defer metadata until manual selection`() {
        assertFalse(movie.needsPlaybackMeta)
        assertTrue(movie.copy(year = null).needsPlaybackMeta)
        assertTrue(movie.copy(year = " ").needsPlaybackMeta)
        assertTrue(movie.copy(poster = null).needsPlaybackMeta)
        assertTrue(movie.copy(backdrop = null).needsPlaybackMeta)
        assertTrue(movie.copy(logo = null).needsPlaybackMeta)
    }
}
