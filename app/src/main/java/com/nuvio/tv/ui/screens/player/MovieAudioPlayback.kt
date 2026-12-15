package com.nuvio.tv.ui.screens.player

import android.widget.Toast
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.screens.stream.audioCode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield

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

internal fun PlayerRuntimeController.movieAudioReady() {
    val request = movieAudio ?: return
    if (request.switching != null || request.ready) return
    request.ready = true
    request.timeout = scope.launch {
        // Track lists and selection callbacks can arrive after READY, especially with MPV.
        delay(2500)
        if (movieAudio === request) tryNextMovieAudioSource()
    }
    verifyMovieAudio()
}

internal fun PlayerRuntimeController.verifyMovieAudio() {
    val request = movieAudio ?: return
    if (!request.ready || request.switching != null) return
    val state = _uiState.value
    val server = state.serverAudioTracks.isNotEmpty()
    val tracks = if (server) state.serverAudioTracks else state.audioTracks
    val match = matchingMovieAudio(tracks, request.language) ?: return
    if (match.isSelected) {
        clearMovieAudio()
        if (!userPausedManually && !isInBackground) {
            setPlaybackPaused(false)
            if (isUsingMpvEngine()) emitScrobbleStart()
        }
    } else if (request.attemptedIndex != match.index) {
        request.attemptedIndex = match.index
        if (server) switchServerAudio(match.index) else selectAudioTrack(match.index)
        // The UI's selected index can be optimistic. Wait for isSelected from the engine.
        if (isUsingMpvEngine()) markMpvTracksStale()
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
            request.switching = null
            if (next.isTorrent()) switchToTorrentSourceStream(next) else switchToSourceStream(next)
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
