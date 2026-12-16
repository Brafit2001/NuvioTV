package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.components.SourceChipItem
import com.nuvio.tv.ui.components.SourceChipStatus

internal const val STREAM_FILTER_PAGE_SIZE = 100

data class StreamScreenUiState(
    val isLoading: Boolean = true,
    val sourcesComplete: Boolean = false,
    val isDirectAutoPlayFlow: Boolean = false,
    val showDirectAutoPlayOverlay: Boolean = false,
    val autoPlayDecided: Boolean = false,
    val externalPlayerOverlayVisible: Boolean = false,
    val directAutoPlayMessage: String? = null,
    val directAutoPlayProgress: Float? = null,
    val videoId: String = "",
    val contentType: String = "",
    val title: String = "",
    val poster: String? = null,
    val backdrop: String? = null,
    val logo: String? = null,
    // Episode-specific fields
    val season: Int? = null,
    val episode: Int? = null,
    val episodeName: String? = null,
    val runtime: Int? = null,
    // Movie-specific fields
    val genres: String? = null,
    val year: String? = null,
    val addonStreams: List<AddonStreams> = emptyList(),
    val allStreams: List<Stream> = emptyList(),
    val selectedAddonFilter: String? = null, // null means "All"
    val streamsByFilter: Map<String?, List<Stream>> = emptyMap(),
    val streamLimit: Int = STREAM_FILTER_PAGE_SIZE,
    val availableAddons: List<String> = emptyList(),
    val sourceChips: List<SourceChipItem> = emptyList(),
    val autoPlayStream: Stream? = null,
    val autoPlayPlaybackInfo: StreamPlaybackInfo? = null,
    val error: String? = null,
    val playbackErrorMessage: String? = null
) {
    private val selectedStreams get() = streamsByFilter[selectedAddonFilter].orEmpty()
    val filteredStreams: List<Stream> = selectedStreams.let {
        if (it.size <= streamLimit) it else it.subList(0, streamLimit)
    }

    internal fun selectAddon(addon: String?) =
        if (addon == selectedAddonFilter) this else copy(selectedAddonFilter = addon, streamLimit = STREAM_FILTER_PAGE_SIZE)

    internal fun expandStreams() =
        if (streamLimit >= selectedStreams.size) this else copy(streamLimit = streamLimit + STREAM_FILTER_PAGE_SIZE)

    val isEpisode: Boolean get() = season != null && episode != null
    internal val needsPlaybackMeta: Boolean
        get() = isEpisode || year.isNullOrBlank() || poster == null || backdrop == null || logo == null
}

sealed class StreamScreenEvent {
    data class OnAddonFilterSelected(val addonName: String?) : StreamScreenEvent()
    data class OnStreamSelected(val stream: Stream) : StreamScreenEvent()
    data object OnAutoPlayConsumed : StreamScreenEvent()
    data object OnRefresh : StreamScreenEvent()
    data object OnRetry : StreamScreenEvent()
    data object OnBackPress : StreamScreenEvent()
    data object OnResume : StreamScreenEvent()
}

data class SharedStream(
    val hostName: String,
    val stream: Stream
)
