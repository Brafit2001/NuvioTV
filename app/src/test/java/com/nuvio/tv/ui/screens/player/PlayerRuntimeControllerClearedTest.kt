package com.nuvio.tv.ui.screens.player

import androidx.lifecycle.SavedStateHandle
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@UnstableApi
class PlayerRuntimeControllerClearedTest {

    private val scope = CoroutineScope(Job()).apply { cancel() }

    @After
    fun tearDown() {
        PlayerMediaSourceFactory.vodCachePlayheadBytesProvider = null
        NuvioExoPlayerPerformanceHelper.liveAllocator = null
    }

    @Test
    fun `clearing the view model drops the process-wide references to its player`() {
        val controller = newController()
        val loadControl = DefaultLoadControl()
        controller._loadControl = loadControl
        NuvioExoPlayerPerformanceHelper.liveAllocator = loadControl.allocator as DefaultAllocator
        assertNotNull(PlayerMediaSourceFactory.vodCachePlayheadBytesProvider)

        controller.onCleared()

        assertNull(PlayerMediaSourceFactory.vodCachePlayheadBytesProvider)
        assertNull(NuvioExoPlayerPerformanceHelper.liveAllocator)
    }

    @Test
    fun `clearing an old view model keeps the references of the player that replaced it`() {
        val old = newController()
        val oldLoadControl = DefaultLoadControl()
        old._loadControl = oldLoadControl
        newController()
        val newAllocator = DefaultLoadControl().allocator as DefaultAllocator
        NuvioExoPlayerPerformanceHelper.liveAllocator = newAllocator

        old.onCleared()

        assertNotNull(PlayerMediaSourceFactory.vodCachePlayheadBytesProvider)
        assertNotNull(NuvioExoPlayerPerformanceHelper.liveAllocator)
    }

    private fun newController() = PlayerRuntimeController(
        context = mockk(relaxed = true),
        watchProgressRepository = mockk(relaxed = true),
        metaRepository = mockk(relaxed = true),
        streamRepository = mockk(relaxed = true),
        addonRepository = mockk(relaxed = true),
        pluginManager = mockk(relaxed = true),
        subtitleRepository = mockk(relaxed = true),
        parentalGuideRepository = mockk(relaxed = true),
        trackingScrobbleCoordinator = mockk(relaxed = true),
        traktEpisodeMappingService = mockk(relaxed = true),
        skipIntroRepository = mockk(relaxed = true),
        playerSettingsDataStore = mockk(relaxed = true),
        deviceLocalPlayerPreferences = mockk(relaxed = true),
        streamLinkCacheDataStore = mockk(relaxed = true),
        streamBadgeSettingsDataStore = mockk(relaxed = true),
        bingeGroupCacheDataStore = mockk(relaxed = true),
        layoutPreferenceDataStore = mockk(relaxed = true),
        episodeShufflePlayback = mockk(relaxed = true),
        watchedItemsPreferences = mockk(relaxed = true),
        trackPreferenceDataStore = mockk(relaxed = true),
        audioDelayRouteDataStore = mockk(relaxed = true),
        torrentService = mockk(relaxed = true),
        torrentSettings = mockk(relaxed = true),
        tmdbService = mockk(relaxed = true),
        tmdbMetadataService = mockk(relaxed = true),
        tmdbSettingsDataStore = mockk(relaxed = true),
        directDebridResolver = mockk(relaxed = true),
        youTubeStreamResolver = mockk(relaxed = true),
        directDebridStreamPreparer = mockk(relaxed = true),
        cloudLibraryRepository = mockk(relaxed = true),
        cloudPlaybackProgressStore = mockk(relaxed = true),
        cloudPlaybackSessionStore = mockk(relaxed = true),
        streamBadgePresentation = mockk(relaxed = true),
        playbackIssueReportRepository = mockk(relaxed = true),
        tvRecommendationManager = mockk(relaxed = true),
        serverPlayback = mockk(relaxed = true),
        serverStreams = mockk(relaxed = true),
        party = mockk(relaxed = true),
        profileId = 1,
        savedStateHandle = SavedStateHandle(mapOf("streamUrl" to "https://example.com/movie.mkv")),
        scope = scope,
    )
}
