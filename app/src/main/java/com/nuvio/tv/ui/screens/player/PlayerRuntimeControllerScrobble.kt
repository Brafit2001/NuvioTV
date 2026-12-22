package com.nuvio.tv.ui.screens.player

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import com.nuvio.tv.data.local.toTrackPreference

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun PlayerRuntimeController.preparePlaybackBeforeStart(
    url: String,
    headers: Map<String, String>,
    loadSavedProgress: Boolean
) {
    val playbackRequest = PlayerMediaSourceFactory.normalizePlaybackRequest(url, headers)
    val playbackUrl = playbackRequest.url
    val playbackHeaders = playbackRequest.headers
    if (playbackUrl != currentStreamUrl || playbackHeaders != currentHeaders) {
        currentStreamUrl = playbackUrl
        currentHeaders = playbackHeaders
        _uiState.update { it.copy(currentStreamUrl = playbackUrl) }
    }

    logSwitchTrace(
        stage = "prepare-playback-before-start",
        message = "urlHash=${playbackUrl.hashCode().toUInt().toString(16)} loadSavedProgress=$loadSavedProgress " +
            "clearPendingSwitchPref=true"
    )
    val clickElapsedMs = launchStartedAtElapsedMs
        ?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
        ?: -1L
    queuePlaybackRawEventLine(
        "PREPARE_PLAYBACK: clickElapsedMs=$clickElapsedMs host=${playbackUrl.safeScrobbleHost()} " +
            "loadSavedProgress=$loadSavedProgress currentSeason=${currentSeason ?: -1} " +
            "currentEpisode=${currentEpisode ?: -1} streamName=${_uiState.value.currentStreamName ?: "n/a"}"
    )
    clearPendingEngineSwitchTrackPreference()
    playbackPreparationJob?.cancel()

    // Fire-and-forget: warm the Trakt episode mapping in the background.
    traktMappingJob?.cancel()
    traktMappingJob = scope.launch {
        warmTraktEpisodeMappingForCurrentPlayback()
    }

    playbackPreparationJob = scope.launch {
        setLoadingStatus(
            phase = "preparing_metadata",
            message = context.getString(com.nuvio.tv.R.string.player_loading_preparing)
        )
        refreshScrobbleItem()
        val shouldLoadTrackPref = persistedTrackPreference == null
        val contentIdForPrefs = contentId?.takeIf { it.isNotBlank() }
        val videoIdForDelay = currentVideoId?.takeIf { it.isNotBlank() }
        val partyPositionMs = partyResumePositionMs()
        if (partyPositionMs != null) {
            pendingResumeProgress = null
            _uiState.update { it.copy(pendingSeekPosition = partyPositionMs) }
        } else if (loadSavedProgress) {
            recordLoadingDiagnosticEvent(
                phase = "loading_saved_progress",
                message = context.getString(com.nuvio.tv.R.string.player_loading_preparing)
            )
        }

        // Read settings while the main thread builds the player surface. Saved progress
        // mutates pendingResumeProgress and must finish on the controller thread before prepare.
        val (startupPrefs, preloadedSettings) = coroutineScope {
            val prefsDef = async(Dispatchers.IO) {
                trackPreferenceDataStore.loadStartupSnapshot(
                    contentId = contentIdForPrefs,
                    videoId = videoIdForDelay,
                    loadTrackPreference = shouldLoadTrackPref
                )
            }
            val playerSettingsDef = async(Dispatchers.IO) { playerSettingsDataStore.playerSettings.first() }
            val aspectDef = async(Dispatchers.IO) { deviceLocalPlayerPreferences.aspectMode.first() }
            val fillDef = async(Dispatchers.IO) { deviceLocalPlayerPreferences.tunneledSurfaceFill.first() }
            if (partyPositionMs == null && loadSavedProgress) {
                loadSavedProgressSuspend(currentSeason, currentEpisode)
            }
            prefsDef.await() to PreloadedPlayerStartupSettings(
                playerSettings = playerSettingsDef.await(),
                deviceAspectMode = aspectDef.await(),
                tunneledSurfaceFill = fillDef.await()
            )
        }
        if (partyPositionMs == null && pendingResumeProgress == null &&
            _uiState.value.pendingSeekPosition == null && !isServerStream
        ) {
            StartupStreamPrebuffer.prewarmDirectStart(
                playbackUrl, playbackHeaders, currentFilename, currentStreamMimeType, preloadedSettings.playerSettings
            )
        }
        val loadedTrackPref = startupPrefs.trackPreference?.toTrackPreference()
        val savedDelayMs = startupPrefs.subtitleDelayMs
        val savedPlaybackSpeed = startupPrefs.playbackSpeed

        if (shouldLoadTrackPref) {
            if (contentId != null) {
                logSwitchTrace(
                    stage = "track-pref-load",
                    message = "contentId=$contentId loadedAudio=${loadedTrackPref?.audio?.language}/${loadedTrackPref?.audio?.name} " +
                        "loadedSubtitle=${loadedTrackPref?.subtitle?.javaClass?.simpleName ?: "none"}"
                )
                Log.d(
                    PlayerRuntimeController.TAG,
                    "TRACK_PREF load: contentId=$contentId S${currentSeason}E${currentEpisode} " +
                        "result=${if (loadedTrackPref == null) "null (no saved preference)" else "audio=${loadedTrackPref.audio?.language}/${loadedTrackPref.audio?.name} subtitle=${loadedTrackPref.subtitle?.javaClass?.simpleName}"}"
                )
                persistedTrackPreference = if (movieAudio != null) loadedTrackPref?.copy(audio = null) else loadedTrackPref
                loadedTrackPreference = loadedTrackPref
            } else {
                Log.d(PlayerRuntimeController.TAG, "TRACK_PREF load: skipped (contentId is null)")
            }
            // Subtitle delay is keyed per-videoId, so it is loaded separately
            // from the track selection above. This happens before
            // initializePlayer() because the renderers factory snapshots
            // subtitleDelayUs from _uiState.value.subtitleDelayMs on build.
            if (videoIdForDelay != null && savedDelayMs != null && savedDelayMs != 0) {
                subtitleDelayUs.set(savedDelayMs.toLong() * 1000L)
                _uiState.update { it.copy(subtitleDelayMs = savedDelayMs) }
                Log.d(
                    PlayerRuntimeController.TAG,
                    "TRACK_PREF load: restored subtitleDelayMs=$savedDelayMs for videoId=$videoIdForDelay"
                )
            }
        } else {
            Log.d(
                PlayerRuntimeController.TAG,
                "TRACK_PREF load: skipped (persistedTrackPreference already set: " +
                    "audio=${persistedTrackPreference?.audio?.language}/${persistedTrackPreference?.audio?.name} " +
                    "subtitle=${persistedTrackPreference?.subtitle?.javaClass?.simpleName})"
            )
            logSwitchTrace(
                stage = "track-pref-load",
                message = "skipped=true reason=persisted-already-set " +
                    "audio=${persistedTrackPreference?.audio?.language}/${persistedTrackPreference?.audio?.name} " +
                    "subtitle=${persistedTrackPreference?.subtitle?.javaClass?.simpleName ?: "none"}"
            )
        }
        if (savedPlaybackSpeed != null) {
            _uiState.update { it.copy(playbackSpeed = savedPlaybackSpeed) }
        }
        recordLoadingDiagnosticEvent(
            phase = "initializing_player",
            message = context.getString(com.nuvio.tv.R.string.player_loading_building)
        )
        initializePlayer(
            url = playbackUrl,
            headers = playbackHeaders,
            preloadedSettings = preloadedSettings
        )
    }
}

private fun String.safeScrobbleHost(): String {
    return runCatching {
        android.net.Uri.parse(this).host ?: substringBefore("://").takeIf { it.isNotBlank() } ?: "unknown"
    }.getOrDefault("unknown")
}

internal suspend fun PlayerRuntimeController.warmTraktEpisodeMappingForCurrentPlayback() {
    if (!traktEpisodeMappingService.isTraktAuthenticated()) {
        currentTraktEpisodeMapping = null
        currentTraktEpisodeMappingKey = null
        return
    }

    val normalizedType = contentType?.lowercase()
    if (normalizedType !in listOf("series", "tv")) {
        currentTraktEpisodeMapping = null
        currentTraktEpisodeMappingKey = null
        return
    }

    val resolvedContentId = contentId?.takeIf { it.isNotBlank() } ?: run {
        currentTraktEpisodeMapping = null
        currentTraktEpisodeMappingKey = null
        return
    }
    val season = currentSeason ?: run {
        currentTraktEpisodeMapping = null
        currentTraktEpisodeMappingKey = null
        return
    }
    val episode = currentEpisode ?: run {
        currentTraktEpisodeMapping = null
        currentTraktEpisodeMappingKey = null
        return
    }

    currentTraktEpisodeMapping = withTimeoutOrNull(12_000L) {
        traktEpisodeMappingService.prefetchEpisodeMapping(
            contentId = resolvedContentId,
            contentType = contentType,
            videoId = currentVideoId,
            season = season,
            episode = episode
        )
    }
    currentTraktEpisodeMappingKey = currentEpisodeMappingCacheKey()
}

internal fun PlayerRuntimeController.currentEpisodeMappingCacheKey(): String? {
    val resolvedContentId = contentId?.trim()?.takeIf { it.isNotBlank() } ?: return null
    val resolvedType = contentType?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    val season = currentSeason ?: return null
    val episode = currentEpisode ?: return null
    val videoId = currentVideoId?.trim().orEmpty()
    return "$resolvedType|$resolvedContentId|$videoId|$season|$episode"
}
