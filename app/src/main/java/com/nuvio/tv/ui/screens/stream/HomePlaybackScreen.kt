package com.nuvio.tv.ui.screens.stream

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.launch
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
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.placeholderCardShimmer
import com.nuvio.tv.ui.components.rememberPlaceholderShimmerOffsetState
import com.nuvio.tv.ui.screens.player.LoadingOverlay
import com.nuvio.tv.ui.theme.NuvioMotion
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
    val coroutineScope = rememberCoroutineScope()
    BackHandler {
        viewModel.clearPrewarmedStreams()
        onBack()
    }
    if (viewModel.homePlayback == "resume") {
        LaunchedEffect(Unit) {
            val playback = viewModel.resolveHomePlayback(null)
            if (playback == null) onManual() else onPlay(playback)
        }
    }
    if (selected != null || viewModel.homePlayback == "resume") {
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
        val next = viewModel.audioChoices(state.allStreams)
        choices = next
        finished = state.sourcesComplete
        if (next.isNotEmpty()) {
            viewModel.prewarmMovieAudioChoices(next)
        }
    }
    MovieAudioPicker(
        state = state,
        choices = choices,
        finished = finished,
        onDetails = {
            viewModel.clearPrewarmedStreams()
            onDetails()
        },
        onBack = {
            viewModel.clearPrewarmedStreams()
            onBack()
        },
        onManual = {
            viewModel.clearPrewarmedStreams()
            onManual()
        },
        onFocusLanguage = viewModel::onAudioChoiceFocused
    ) { language ->
        if (selected != null) return@MovieAudioPicker
        selected = language
        // Start resolving immediately inside the click handler instead of waiting for a
        // recomposition + LaunchedEffect frame hop.
        coroutineScope.launch {
            val playback = viewModel.resolveHomePlayback(language)
            if (playback == null) onManual() else onPlay(playback)
        }
    }
}

@Composable
internal fun MovieAudioPicker(
    state: StreamScreenUiState,
    choices: List<MovieAudioChoice>,
    finished: Boolean,
    onDetails: () -> Unit,
    onBack: () -> Unit,
    onManual: () -> Unit,
    onFocusLanguage: (String) -> Unit = {},
    onSelect: (String) -> Unit
) {
    val first = remember { FocusRequester() }
    val details = remember { FocusRequester() }
    val manual = remember { FocusRequester() }
    val body = when {
        choices.isNotEmpty() -> AudioPickerBody.Choices
        finished -> AudioPickerBody.Missing
        else -> AudioPickerBody.Loading
    }
    val enter = remember { MutableTransitionState(false) }.apply { targetState = true }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        StreamBackdrop(state.backdrop ?: state.poster, isLoading = !finished)
        AnimatedVisibility(
            visibleState = enter,
            enter = fadeIn(NuvioMotion.mediumTween()) + scaleIn(NuvioMotion.mediumTween(), initialScale = 0.96f)
        ) {
            Column(
                modifier = Modifier.width(420.dp).clip(RoundedCornerShape(NuvioTheme.radii.xl))
                    .background(NuvioTheme.colors.BackgroundCard).padding(NuvioTheme.spacing.xl)
                    .animateContentSize(NuvioMotion.mediumTween()),
                verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)
            ) {
                Text(state.title, style = MaterialTheme.typography.headlineSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, color = NuvioTheme.colors.TextPrimary)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.essential_audio_language), color = NuvioTheme.colors.TextSecondary,
                        modifier = Modifier.weight(1f))
                    AnimatedVisibility(!finished, enter = fadeIn(), exit = fadeOut()) {
                        LoadingIndicator(Modifier.size(NuvioTheme.spacing.xl))
                    }
                }
                AnimatedContent(
                    targetState = body,
                    transitionSpec = { fadeIn(NuvioMotion.mediumTween()) togetherWith fadeOut(NuvioMotion.quickTween()) },
                    label = "audio_picker_body"
                ) { target ->
                    when (target) {
                        AudioPickerBody.Loading -> AudioChoicePlaceholders()
                        AudioPickerBody.Choices -> LazyColumn(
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
                                    label = "${movieLanguageFlag(choice.language)}   ${languageCodeToName(choice.language)}",
                                    modifier = Modifier.animateItem().let { if (index == 0) it.focusRequester(first) else it },
                                    resolution = resolution,
                                    onFocused = { onFocusLanguage(choice.language) }
                                ) { onSelect(choice.language) }
                            }
                        }
                        AudioPickerBody.Missing -> Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
                            Text(stringResource(R.string.movie_audio_missing), color = NuvioTheme.colors.TextSecondary)
                            AudioOption(stringResource(R.string.play_manually), Modifier.focusRequester(manual), onClick = onManual)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.md)) {
                    AudioOption(stringResource(R.string.cw_action_go_to_details),
                        Modifier.weight(1f).focusRequester(details), onClick = onDetails)
                    AudioOption(stringResource(R.string.action_close), Modifier.weight(1f), onClick = onBack)
                }
            }
        }
    }
    LaunchedEffect(body) {
        val target = when (body) {
            AudioPickerBody.Choices -> first
            AudioPickerBody.Missing -> manual
            AudioPickerBody.Loading -> details
        }
        // The new body and its lazy rows are laid out on the next frames.
        repeat(FOCUS_ATTEMPTS) {
            withFrameNanos { }
            if (runCatching { target.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
}

private enum class AudioPickerBody { Loading, Choices, Missing }

private const val FOCUS_ATTEMPTS = 10

/** Rows shaped like [AudioOption] so the dialog keeps its size until the languages arrive. */
@Composable
private fun AudioChoicePlaceholders() {
    val shimmer = rememberPlaceholderShimmerOffsetState("audio_choice_placeholder")
    Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.spacing.sm)) {
        repeat(PLACEHOLDER_ROWS) {
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(NuvioTheme.radii.md))
                    .placeholderCardShimmer(shimmer, NuvioTheme.colors.BackgroundElevated)
                    .padding(horizontal = NuvioTheme.spacing.lg, vertical = NuvioTheme.spacing.md)
            ) {
                Text(" ", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

private const val PLACEHOLDER_ROWS = 3

@Composable
private fun AudioOption(
    label: String,
    modifier: Modifier,
    resolution: String = "",
    onFocused: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val color = if (focused) NuvioTheme.colors.OnSecondary else NuvioTheme.colors.TextPrimary
    Card(
        onClick = onClick,
        modifier = modifier.onFocusChanged {
            focused = it.isFocused
            if (it.isFocused) onFocused?.invoke()
        },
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
