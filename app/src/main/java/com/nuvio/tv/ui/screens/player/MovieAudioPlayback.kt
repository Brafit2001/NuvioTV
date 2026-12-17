package com.nuvio.tv.ui.screens.player

import android.util.Log
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.screens.stream.audioCode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.Locale

private const val MOVIE_AUDIO_TAG = "MovieAudio"
private const val MOVIE_AUDIO_PREPARE_TIMEOUT_MS = 6_000L
private const val EXO_AUDIO_VERIFY_TIMEOUT_MS = 1_200L
private const val MPV_AUDIO_VERIFY_TIMEOUT_MS = 1_500L
private const val MPV_AUDIO_MISMATCH_GRACE_MS = 350L

// Navigation carries the language across process recreation. Keep links and request headers
// out of saved state. Only the matching launch can consume this one-shot list.
internal object MovieAudioFallbacks {
    private data class Launch(val url: String?, val profile: Int, val language: String, val streams: List<Stream>)
    private var pending: Launch? = null

    @Synchronized
    fun set(url: String?, profile: Int, language: String, streams: List<Stream>) {
        pending = Launch(url, profile, language, streams)
    }

    @Synchronized
    fun take(url: String, profile: Int, language: String): List<Stream> {
        val launch = pending ?: return emptyList()
        if (launch.url != url || launch.profile != profile || launch.language != language) return emptyList()
        pending = null
        return launch.streams
    }
}

/**
 * Expands a normalized movie audio language code into ordered preference tags so ExoPlayer and
 * MPV select the matching track on the initial pass without an extra track-switch rebuffer.
 */
internal fun preferredAudioLanguagesFor(language: String): List<String> = when (language.trim().lowercase(Locale.US)) {
    "es-419" -> listOf("es-419", "es-mx", "es-la", "es", "spa")
    "es" -> listOf("es-es", "es", "spa")
    "pt-br" -> listOf("pt-br", "pt", "por")
    "pt" -> listOf("pt-pt", "pt", "por")
    "zh-tw" -> listOf("zh-tw", "zh-hant", "zh", "zho", "chi")
    "zh", "zh-cn" -> listOf("zh-cn", "zh-hans", "zh", "zho", "chi")
    else -> {
        val normalized = language.trim().lowercase(Locale.US)
        val iso3 = runCatching { Locale.forLanguageTag(normalized).isO3Language }
            .getOrNull()
            ?.takeIf { it.isNotBlank() && it != normalized }
        listOfNotNull(normalized.takeIf { it.isNotBlank() }, iso3).distinct()
    }
}

internal fun TrackInfo.audioLanguage(): String? {
    val tag = language?.takeUnless { it.isBlank() || it == "und" || it == "unknown" }
    val code = if (tag != null) audioCode(tag) else audioCode(name) ?: selectedAudioLanguageTarget(this)?.let(::audioCode)
    return code?.let { PlayerSubtitleUtils.detectTrackLanguageVariant(it, name, trackId) }
}

internal fun matchingMovieAudio(tracks: List<TrackInfo>, language: String): TrackInfo? {
    val matches = tracks.filter { it.audioLanguage() == language }
    return matches.firstOrNull { it.isSelected } ?: matches.firstOrNull()
}

internal class MovieAudioRequest(val language: String, streams: List<Stream>) {
    val remaining = ArrayDeque(streams)
    var timeout: Job? = null
    var switching: Job? = null
    var attemptedIndex: Int? = null
    var ready = false
}

internal fun PlayerRuntimeController.clearMovieAudio() {
    movieAudio?.timeout?.cancel()
    movieAudio?.switching?.cancel()
    movieAudio = null
    savedStateHandle.remove<String>("requestedAudio")
}

internal fun PlayerRuntimeController.armMovieAudioPrepareTimeout() {
    val request = movieAudio ?: return
    if (request.switching != null || request.ready || request.remaining.isEmpty()) return
    request.timeout?.cancel()
    request.timeout = scope.launch {
        delay(MOVIE_AUDIO_PREPARE_TIMEOUT_MS)
        if (movieAudio === request && !request.ready && request.switching == null && !hasRenderedFirstFrame) {
            Log.w(
                MOVIE_AUDIO_TAG,
                "Prepare timeout (${MOVIE_AUDIO_PREPARE_TIMEOUT_MS}ms) for requested=${request.language} " +
                    "remaining=${request.remaining.size}; trying next source"
            )
            tryNextMovieAudioSource()
        }
    }
}

internal fun PlayerRuntimeController.movieAudioReady() {
    val request = movieAudio ?: return
    if (request.switching != null || request.ready) return
    request.ready = true
    val timeoutMs = if (isUsingMpvEngine()) MPV_AUDIO_VERIFY_TIMEOUT_MS else EXO_AUDIO_VERIFY_TIMEOUT_MS
    request.timeout?.cancel()
    request.timeout = scope.launch {
        // Track lists and selection callbacks can arrive after READY, especially with MPV.
        delay(timeoutMs)
        if (movieAudio === request) tryNextMovieAudioSource()
    }
    verifyMovieAudio()
}

internal fun PlayerRuntimeController.verifyMovieAudio() {
    val request = movieAudio ?: return
    if (request.switching != null) return
    val usingMpv = isUsingMpvEngine()
    // MPV's track list settles after MPV_EVENT_FILE_LOADED; ExoPlayer's onTracksChanged already
    // carries the parsed container tracks before STATE_READY.
    if (usingMpv && !request.ready) return
    val state = _uiState.value
    val server = state.serverAudioTracks.isNotEmpty()
    val tracks = if (server) state.serverAudioTracks else state.audioTracks
    if (tracks.isEmpty()) {
        if (request.ready && !usingMpv && !server) {
            val isAdaptive = currentStreamMimeType == MimeTypes.APPLICATION_M3U8 ||
                currentStreamMimeType == MimeTypes.APPLICATION_MPD ||
                currentStreamMimeType == MimeTypes.APPLICATION_SS
            if (!isAdaptive) {
                Log.i(
                    MOVIE_AUDIO_TAG,
                    "No audio tracks on ready progressive stream requested=${request.language} " +
                        "remaining=${request.remaining.size} url=${currentStreamUrl.substringBefore('?').takeLast(60)}"
                )
                tryNextMovieAudioSource()
            }
        }
        return
    }

    val match = matchingMovieAudio(tracks, request.language)
    if (match != null) {
        if (match.isSelected) {
            val wasReady = request.ready || (!usingMpv && _exoPlayer?.playbackState == Player.STATE_READY)
            Log.i(
                MOVIE_AUDIO_TAG,
                "Confirmed requested=${request.language} track='${match.name}' lang=${match.language} " +
                    "wasReady=$wasReady firstFrame=$hasRenderedFirstFrame"
            )
            clearMovieAudio()
            if (!userPausedManually && !isInBackground) {
                if (usingMpv || wasReady || hasRenderedFirstFrame) {
                    setPlaybackPaused(false)
                    if (usingMpv) emitScrobbleStart()
                }
            }
        } else if (request.attemptedIndex != match.index) {
            Log.i(
                MOVIE_AUDIO_TAG,
                "Selecting requested=${request.language} index=${match.index} track='${match.name}' lang=${match.language}"
            )
            request.attemptedIndex = match.index
            if (server) switchServerAudio(match.index) else selectAudioTrack(match.index)
            // The UI's selected index can be optimistic. Wait for isSelected from the engine.
            if (usingMpv) markMpvTracksStale()
        }
        return
    }

    val trackSummary = tracks.joinToString(",") { "${it.language ?: "null"}/${it.name}(sel=${it.isSelected})" }
    // No audio track in this stream matches the requested language.
    if (!usingMpv && !server) {
        val isAdaptive = currentStreamMimeType == MimeTypes.APPLICATION_M3U8 ||
            currentStreamMimeType == MimeTypes.APPLICATION_MPD ||
            currentStreamMimeType == MimeTypes.APPLICATION_SS
        // Progressive containers (MKV/MP4) report their complete audio track list in a single
        // onTracksChanged callback; fail over immediately instead of waiting for buffering + timeout.
        if (!isAdaptive || request.ready) {
            Log.i(
                MOVIE_AUDIO_TAG,
                "Mismatch requested=${request.language} tracks=[$trackSummary] remaining=${request.remaining.size}; trying next"
            )
            tryNextMovieAudioSource()
        }
    } else if (usingMpv && request.ready) {
        Log.i(
            MOVIE_AUDIO_TAG,
            "MPV mismatch requested=${request.language} tracks=[$trackSummary] remaining=${request.remaining.size}; grace=${MPV_AUDIO_MISMATCH_GRACE_MS}ms"
        )
        request.timeout?.cancel()
        request.timeout = scope.launch {
            delay(MPV_AUDIO_MISMATCH_GRACE_MS)
            if (movieAudio === request) tryNextMovieAudioSource()
        }
    }
}

internal fun PlayerRuntimeController.tryNextMovieAudioSource(): Boolean {
    val request = movieAudio ?: return false
    if (request.switching != null) return true
    request.timeout?.cancel()
    request.ready = false
    request.attemptedIndex = null
    request.switching = scope.launch {
        yield() // Never release the engine from inside one of its own callbacks.
        while (request.remaining.isNotEmpty()) {
            val stream = request.remaining.removeFirst()
            val next = when {
                stream.serverTarget != null -> prepareServerStream(stream)
                stream.youTubeIdToResolve() != null -> resolveYouTubeStream(stream)
                stream.isTorrent() || stream.isDirectDebrid() ->
                    resolveDirectDebridStreamIfNeeded(stream, currentSeason, currentEpisode)
                else -> stream
            } ?: continue
            if (next.getStreamUrl() == currentStreamUrl || next.isExternal()) continue
            if (next.getStreamUrl().isNullOrBlank() && (!next.isTorrent() || next.getEffectiveInfoHash() == null)) continue
            Log.i(
                MOVIE_AUDIO_TAG,
                "Switching source requested=${request.language} remaining=${request.remaining.size} " +
                    "name='${next.name ?: next.addonName}' file='${next.behaviorHints?.filename ?: "n/a"}'"
            )
            if (next.isTorrent()) {
                request.switching = null
                switchToTorrentSourceStream(next)
            } else if (swapMovieAudioSourceInPlace(next)) {
                request.switching = null
                armMovieAudioPrepareTimeout()
            } else {
                request.switching = null
                switchToSourceStream(next)
            }
            return@launch
        }
        request.switching = null
        userPausedManually = true
        setPlaybackPaused(true)
        clearMovieAudio()
        _uiState.update { it.copy(showLoadingOverlay = false, isBuffering = false, showControls = true) }
        Toast.makeText(context, R.string.movie_audio_unconfirmed, Toast.LENGTH_LONG).show()
    }
    return true
}

/**
 * Swaps the ExoPlayer [MediaSource] in place during a movie-audio fallback so we avoid tearing
 * down and rebuilding ExoPlayer, renderers, AudioSink, and libass (~400-600ms saved per fallback).
 */
@OptIn(UnstableApi::class)
private fun PlayerRuntimeController.swapMovieAudioSourceInPlace(stream: Stream): Boolean {
    if (isUsingMpvEngine() || isTorrentStream || stream.isTorrent() || stream.serverTarget != null) {
        return false
    }
    if (_uiState.value.error != null) return false
    val player = _exoPlayer ?: return false
    val rawUrl = stream.getStreamUrl()?.takeIf { it.isNotBlank() } ?: return false
    val rawHeaders = PlayerMediaSourceFactory.sanitizeHeaders(stream.behaviorHints?.proxyHeaders?.request)
    val normalized = PlayerMediaSourceFactory.normalizePlaybackRequest(rawUrl, rawHeaders)
    val playbackUrl = normalized.url
    val playbackHeaders = normalized.headers

    val currentPos = player.currentPosition.takeIf { it > 0L }
    val savedProgressPos = pendingResumeProgress?.position?.takeIf { it > 0L }
    val pendingSeekPos = _uiState.value.pendingSeekPosition?.takeIf { it > 0L }
    val resumePositionMs = currentPos ?: savedProgressPos ?: pendingSeekPos ?: 0L
    if (currentPos == null && savedProgressPos != null) {
        pendingResumeProgress = null
    }

    cancelFirstFrameWatchdog()
    cancelStallWatchdog()
    pendingAddonSubtitleFetchJob?.cancel()
    pendingAddonSubtitleFetchJob = null
    hasTriggeredAddonSubtitleFetchForCurrentStream = false
    hasRenderedFirstFrame = false
    shouldEnforceAutoplayOnFirstReady = true
    autoSubtitleSelected = false
    hasScannedTextTracksOnce = false
    errorRetryCount = 0

    currentStreamUrl = playbackUrl
    currentHeaders = playbackHeaders
    currentFilename = stream.behaviorHints?.filename
    currentVideoHash = stream.behaviorHints?.videoHash
    currentVideoSize = stream.behaviorHints?.videoSize
    currentStreamBingeGroup = stream.behaviorHints?.bingeGroup
    currentAddonName = stream.addonName
    currentAddonLogo = stream.addonLogo
    currentStreamDescription = stream.description
    currentStreamResponseHeaders = emptyMap()
    currentStreamMimeType = PlayerMediaSourceFactory.inferMimeType(
        url = playbackUrl,
        filename = currentFilename,
        responseHeaders = currentStreamResponseHeaders
    )
    StreamSidecarSubtitles.set(playbackUrl, stream.subtitles)

    _uiState.update {
        it.copy(
            isBuffering = true,
            showLoadingOverlay = it.loadingOverlayEnabled,
            pendingSeekPosition = if (currentPos == null && savedProgressPos == null && pendingSeekPos != null) null else it.pendingSeekPosition,
            error = null,
            currentStreamName = stream.name ?: stream.addonName,
            currentStreamUrl = playbackUrl,
            currentStreamInfoHash = stream.infoHash ?: stream.clientResolve?.infoHash,
            currentStreamFileIdx = stream.clientResolve?.fileIdx,
            currentStreamAddonName = stream.addonName,
            currentStreamDescription = stream.description,
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            selectedAudioTrackIndex = -1,
            selectedSubtitleTrackIndex = -1,
            chapters = emptyList(),
            showChaptersPanel = false,
            isTorrentStream = false
        )
    }

    streamCacheKey?.let { key ->
        streamLinkCacheDataStore.saveInBackground(
            contentKey = key,
            url = playbackUrl,
            streamName = stream.name?.takeIf { it.isNotBlank() } ?: stream.addonName.ifBlank { title },
            headers = playbackHeaders,
            filename = currentFilename,
            videoHash = currentVideoHash,
            videoSize = currentVideoSize,
            infoHash = stream.getEffectiveInfoHash(),
            fileIdx = stream.getEffectiveFileIdx(),
            bingeGroup = currentStreamBingeGroup,
            contentLanguage = contentLanguage,
            year = year,
            audioDelayMs = stream.behaviorHints?.audioDelayMs,
            audioDelayLanguage = stream.behaviorHints?.audioDelayLanguage,
            addonName = currentAddonName,
            addonLogo = currentAddonLogo,
            streamDescription = currentStreamDescription
        )
    }

    val preferred = movieAudio?.let { preferredAudioLanguagesFor(it.language) }.orEmpty()
    player.trackSelectionParameters = player.trackSelectionParameters
        .buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
        .apply {
            if (preferred.isNotEmpty()) {
                setPreferredAudioLanguages(*preferred.toTypedArray())
            }
        }
        .build()

    val mediaSource = mediaSourceFactory.createMediaSource(
        context = context,
        url = playbackUrl,
        headers = playbackHeaders,
        filename = currentFilename,
        responseHeaders = currentStreamResponseHeaders,
        mimeTypeOverride = currentStreamMimeType,
        audioDelayUsProvider = audioDelayUs::get,
        mediaMetadata = buildMediaSessionMetadata(),
        cacheKey = currentStreamCacheKey
    )
    player.playWhenReady = false
    player.stop()
    player.clearMediaItems()
    if (resumePositionMs > 0L) {
        player.setMediaSource(mediaSource, resumePositionMs)
    } else {
        player.setMediaSource(mediaSource)
    }
    player.prepare()
    scheduleDeferredAddonSubtitleFetch()
    return true
}
