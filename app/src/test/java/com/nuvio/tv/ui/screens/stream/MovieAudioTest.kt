package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.data.local.CachedStreamLink
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.screens.player.MovieAudioFallbacks
import com.nuvio.tv.ui.screens.player.TrackInfo
import com.nuvio.tv.ui.screens.player.matchingMovieAudio
import com.nuvio.tv.ui.screens.player.preferredAudioLanguagesFor
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import com.nuvio.tv.ui.screens.home.HomeUiState
import com.nuvio.tv.ui.screens.home.resumeFromHome
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class MovieAudioTest {
    private val settings = DebridSettings()
    private fun source(label: String) = Stream(
        name = label, title = null, description = null, url = "https://media.test/${label.hashCode()}",
        ytId = null, infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null,
        addonName = "Catalog", addonLogo = null
    )

    private fun choices(vararg streams: Stream) = movieAudioChoices(
        readyPlaybackSources(streams.toList(), settings, false), settings, "The Italian Job"
    )

    @Test fun posterResumesTheExactEpisodeAndSkipsTheSecondLookup() = runTest {
        val episode = WatchProgress("show", "series", "Show", null, null, null, "show:2:3", 2, 3,
            "Episode", 180_000, 900_000, 123)
        val current = ContinueWatchingItem.InProgress(episode)
        val state = HomeUiState(continueWatchingItems = listOf(current))
        assertEquals(current, state.resumeFromHome("show", "series") { error("already available") })
        assertNull(state.resumeFromHome("other", "series") { null })
        assertNull(HomeUiState().resumeFromHome("show", "series") { episode.copy(position = 900_000) })
        assertEquals(current, HomeUiState().resumeFromHome("show", "series") { episode })
    }

    @Test fun ranksPlayableLinksPerLanguage() {
        val en = source("4K BluRay 🇬🇧")
        val es = source("1080p BluRay [Esp]")
        val multi = source("2160p WEBRip\n🇬🇧 / 🇪🇸 / 🇫🇷")
        val link = source("4K JPN").copy(url = null, externalUrl = "https://example.org")
        val p2p = source("4K JPN").copy(url = null, infoHash = "ab".repeat(20))
        val options = choices(link, p2p, es, multi, en, multi)
        assertEquals(listOf("en", "es", "fr"), options.map { it.language })
        assertEquals(listOf(en, multi), options.first().streams)
        assertEquals(listOf(multi, es), options[1].streams)
        assertEquals(2160, options[1].resolution)
    }

    @Test fun excludesMovieTitleAndSubtitleLabels() {
        assertTrue(choices(source("The.Italian.Job.1080p.MULTI\nSubs: English 🇪🇸")).isEmpty())
    }

    @Test fun keepsSpanishVariantsSeparateAndCameraLast() {
        val good = source("720p Castellano")
        val cam = source("2160p CAM Español")
        val latin = source("1080p Latino")
        val options = choices(cam, good, latin)
        assertEquals(listOf(good, cam), options.first().streams)
        assertEquals(720, options.first().resolution)
        assertEquals(listOf(latin), options.last().streams)
        assertEquals("🇲🇽", movieLanguageFlag(options.last().language))
    }

    @Test fun resumeFindsTheFreshLinkBeforeHigherResolutionAndUnrelatedStreams() {
        val release = source("720p").copy(description = "Release A\nNew token")
        val english = source("4K ENG")
        val spanish = source("4K SPA")
        val saved = CachedStreamLink("expired", "720p", emptyMap(), 0, addonName = "Catalog",
            streamDescription = "Release A\nOld token")
        assertEquals(listOf(release, spanish, english), resumePlaybackSources(
            listOf(english, spanish, release), saved, "es", settings, "Film"
        ))
    }

    @Test fun recognizesActualTrackAndDoesNotAssumeSelection() {
        val tracks = listOf(
            TrackInfo(0, "English", "eng", isSelected = true),
            TrackInfo(1, "Latino", "spa"),
            TrackInfo(2, "Castellano", "spa")
        )
        assertEquals(2, matchingMovieAudio(tracks, "es")?.index)
        assertFalse(matchingMovieAudio(tracks, "es")!!.isSelected)
        assertEquals(1, matchingMovieAudio(tracks, "es-419")?.index)
        assertTrue(matchingMovieAudio(tracks, "en")!!.isSelected)
        assertNull(matchingMovieAudio(tracks, "ja"))
    }

    @Test fun requiresLanguageEvidenceForUnknownTrack() {
        val tracks = listOf(
            TrackInfo(0, "Track 1 (5.1, AAC)", null, isSelected = true),
            TrackInfo(1, "Castellano (5.1, AC3)", "und"),
            TrackInfo(2, "English (Stereo, AAC)", "und")
        )
        assertEquals(1, matchingMovieAudio(tracks, "es")?.index)
        assertEquals(2, matchingMovieAudio(tracks, "en")?.index)
        assertNull(matchingMovieAudio(tracks.take(1), "es"))
    }

    @Test fun fallbacksArePrivateToOnePlayerLaunch() {
        val sources = listOf(source("720p SPA"))
        MovieAudioFallbacks.set("movie", 1, "es", sources)
        assertTrue(MovieAudioFallbacks.take("movie", 2, "es").isEmpty())
        assertTrue(MovieAudioFallbacks.take("movie", 1, "en").isEmpty())
        assertTrue(MovieAudioFallbacks.take("other", 1, "es").isEmpty())
        assertEquals(sources, MovieAudioFallbacks.take("movie", 1, "es"))
        assertTrue(MovieAudioFallbacks.take("movie", 1, "es").isEmpty())
    }

    @Test fun preferredAudioLanguagesExpandRegionalVariantsAndIso3Codes() {
        assertEquals(listOf("es-es", "es", "spa"), preferredAudioLanguagesFor("es"))
        assertEquals(listOf("es-419", "es-mx", "es-la", "es", "spa"), preferredAudioLanguagesFor("es-419"))
        assertEquals(listOf("pt-br", "pt", "por"), preferredAudioLanguagesFor("pt-br"))
        assertEquals(listOf("en", "eng"), preferredAudioLanguagesFor("en"))
    }
}
