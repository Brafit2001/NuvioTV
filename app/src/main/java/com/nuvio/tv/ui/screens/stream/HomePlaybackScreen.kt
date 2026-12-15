package com.nuvio.tv.ui.screens.stream

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.screens.player.LoadingOverlay
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.languageCodeToName

@Composable
internal fun HomePlaybackScreen(
    viewModel: StreamScreenViewModel,
    state: StreamScreenUiState,
    onDetails: () -> Unit,
    onBack: () -> Unit,
    onManual: () -> Unit,
    onPlay: (StreamPlaybackInfo) -> Unit
) {
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)
    if (selected != null || viewModel.homePlayback == "resume") {
        LaunchedEffect(selected) {
            val playback = viewModel.resolveHomePlayback(selected)
            if (playback == null) onManual() else onPlay(playback)
        }
        LoadingOverlay(
            visible = true, backdropUrl = state.backdrop ?: state.poster, logoUrl = state.logo,
            title = state.title, message = stringResource(R.string.player_loading_preparing),
            modifier = Modifier.fillMaxSize()
        )
        return
    }

    var choices by remember { mutableStateOf(emptyList<MovieAudioChoice>()) }
    var finished by remember { mutableStateOf(false) }
    LaunchedEffect(state.allStreams, state.sourcesComplete) {
        choices = viewModel.audioChoices(state.allStreams)
        finished = state.sourcesComplete
    }
    MovieAudioPicker(state, choices, finished, onDetails, onBack, onManual) { selected = it }
}

@Composable
internal fun MovieAudioPicker(
    state: StreamScreenUiState,
    choices: List<MovieAudioChoice>,
    finished: Boolean,
    onDetails: () -> Unit,
    onBack: () -> Unit,
    onManual: () -> Unit,
    onSelect: (String) -> Unit
) {
    val first = remember { FocusRequester() }
    val details = remember { FocusRequester() }
    val manual = remember { FocusRequester() }
    val empty = choices.isEmpty()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        StreamBackdrop(state.backdrop ?: state.poster, isLoading = !finished)
        Column(
            modifier = Modifier.width(420.dp).clip(RoundedCornerShape(NuvioTheme.radii.xl))
                .background(NuvioTheme.colors.BackgroundCard).padding(NuvioTheme.spacing.xl),
            verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
        ) {
            Text(state.title, style = MaterialTheme.typography.headlineSmall, maxLines = 1,
                overflow = TextOverflow.Ellipsis, color = NuvioTheme.colors.TextPrimary)
            Text(stringResource(R.string.essential_audio_language), color = NuvioTheme.colors.TextSecondary)
            if (!finished) {
                Text(stringResource(R.string.stream_finding_source), color = NuvioTheme.colors.TextSecondary)
            }
            if (!empty) {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 230.dp),
                    verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)
                ) {
                    itemsIndexed(choices, key = { _, choice -> choice.language }) { index, choice ->
                        val resolution = when (choice.resolution) {
                            0 -> ""
                            2160 -> "4K"
                            else -> "${choice.resolution}p"
                        }
                        AudioOption(
                            "${movieLanguageFlag(choice.language)}   ${languageCodeToName(choice.language)}",
                            if (index == 0) Modifier.focusRequester(first) else Modifier, resolution
                        ) { onSelect(choice.language) }
                    }
                }
            } else if (finished) {
                Text(stringResource(R.string.movie_audio_missing), color = NuvioTheme.colors.TextSecondary)
                AudioOption(stringResource(R.string.play_manually), Modifier.focusRequester(manual), onClick = onManual)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
                AudioOption(stringResource(R.string.cw_action_go_to_details),
                    Modifier.weight(1f).focusRequester(details), onClick = onDetails)
                AudioOption(stringResource(R.string.action_close), Modifier.weight(1f), onClick = onBack)
            }
        }
    }
    LaunchedEffect(empty, empty && finished) {
        when {
            !empty -> first
            finished -> manual
            else -> details
        }.requestFocus()
    }
}

@Composable
private fun AudioOption(label: String, modifier: Modifier, resolution: String = "", onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val color = if (focused) NuvioTheme.colors.OnSecondary else NuvioTheme.colors.TextPrimary
    Card(
        onClick = onClick,
        modifier = modifier.onFocusChanged { focused = it.isFocused },
        colors = CardDefaults.colors(
            containerColor = NuvioTheme.colors.BackgroundElevated,
            focusedContainerColor = NuvioTheme.colors.Secondary
        ),
        border = CardDefaults.border(focusedBorder = Border(
            border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
            shape = RoundedCornerShape(NuvioTheme.radii.md)
        )),
        shape = CardDefaults.shape(shape = RoundedCornerShape(NuvioTheme.radii.md)),
        scale = CardDefaults.scale(focusedScale = 1.02f)
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.md),
            horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = color, style = MaterialTheme.typography.titleMedium)
            if (resolution.isNotEmpty()) Text(resolution, color = color, style = MaterialTheme.typography.titleMedium)
        }
    }
}
