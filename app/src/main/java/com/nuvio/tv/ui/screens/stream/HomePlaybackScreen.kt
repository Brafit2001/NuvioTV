package com.nuvio.tv.ui.screens.stream

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.launch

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
    val spacing = NuvioTheme.spacing
    val inset = spacing.screen.overscanHorizontal
    val background = NuvioTheme.colors.Background
    Box(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.BottomStart) {
        StreamBackdropImage(state.backdrop ?: state.poster)
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(
            0f to Color.Transparent,
            0.3f to background.copy(alpha = 0.26f),
            0.62f to background.copy(alpha = 0.82f),
            1f to background
        )))
        AnimatedVisibility(
            visibleState = enter,
            enter = fadeIn(NuvioMotion.mediumTween()) + scaleIn(NuvioMotion.mediumTween(), initialScale = 0.96f)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(bottom = spacing.screen.overscanVertical),
                verticalArrangement = Arrangement.spacedBy(spacing.md)
            ) {
                Column(Modifier.padding(horizontal = inset), verticalArrangement = Arrangement.spacedBy(spacing.xs)) {
                    Text(state.title, style = MaterialTheme.typography.headlineLarge, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, color = NuvioTheme.colors.TextPrimary)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(spacing.md)) {
                        Text(stringResource(R.string.essential_audio_language), color = NuvioTheme.colors.TextSecondary,
                            style = MaterialTheme.typography.titleMedium)
                        AnimatedVisibility(!finished, enter = fadeIn(), exit = fadeOut()) {
                            LoadingIndicator(Modifier.size(spacing.xl))
                        }
                    }
                }
                AnimatedContent(
                    targetState = body,
                    transitionSpec = { fadeIn(NuvioMotion.mediumTween()) togetherWith fadeOut(NuvioMotion.quickTween()) },
                    label = "audio_picker_body"
                ) { target ->
                    when (target) {
                        AudioPickerBody.Loading -> AudioChoicePlaceholders()
                        AudioPickerBody.Choices -> LazyRow(
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(horizontal = inset, vertical = spacing.xs),
                            horizontalArrangement = Arrangement.spacedBy(spacing.md)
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
                        AudioPickerBody.Missing -> Column(
                            modifier = Modifier.padding(horizontal = inset),
                            verticalArrangement = Arrangement.spacedBy(spacing.md)
                        ) {
                            Text(stringResource(R.string.movie_audio_missing), color = NuvioTheme.colors.TextPrimary)
                            AudioOption(stringResource(R.string.play_manually), Modifier.focusRequester(manual), onClick = onManual)
                        }
                    }
                }
                Row(Modifier.padding(horizontal = inset), horizontalArrangement = Arrangement.spacedBy(spacing.md)) {
                    AudioOption(stringResource(R.string.cw_action_go_to_details),
                        Modifier.focusRequester(details), secondary = true, onClick = onDetails)
                    AudioOption(stringResource(R.string.action_close), secondary = true, onClick = onBack)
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

/** Chips shaped like [AudioOption] so the dialog keeps its size until the languages arrive. */
@Composable
private fun AudioChoicePlaceholders() {
    val shimmer = rememberPlaceholderShimmerOffsetState("audio_choice_placeholder")
    val spacing = NuvioTheme.spacing
    Row(
        Modifier.padding(horizontal = spacing.screen.overscanHorizontal, vertical = spacing.xs),
        horizontalArrangement = Arrangement.spacedBy(spacing.md)
    ) {
        repeat(PLACEHOLDER_COUNT) {
            Box(
                Modifier.width(176.dp).clip(NuvioTheme.shapes.chip)
                    .placeholderCardShimmer(shimmer, NuvioTheme.colors.SurfaceVariant)
                    .padding(vertical = spacing.md)
            ) {
                Text(" ", style = MaterialTheme.typography.titleMedium)
            }
        }
    }
}

private const val PLACEHOLDER_COUNT = 3

@Composable
private fun AudioOption(
    label: String,
    modifier: Modifier = Modifier,
    resolution: String = "",
    secondary: Boolean = false,
    onFocused: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val colors = NuvioTheme.colors
    val spacing = NuvioTheme.spacing
    val color = when {
        focused -> colors.OnSecondary
        secondary -> colors.TextSecondary
        else -> colors.TextPrimary
    }
    Card(
        onClick = onClick,
        modifier = modifier.onFocusChanged {
            focused = it.isFocused
            if (it.isFocused) onFocused?.invoke()
        },
        colors = CardDefaults.colors(
            containerColor = if (secondary) Color.Transparent else colors.SurfaceVariant,
            focusedContainerColor = NuvioTheme.colors.Secondary
        ),
        border = CardDefaults.border(focusedBorder = Border(
            border = NuvioTheme.focusRing.border(NuvioTheme.spacing.xxs),
            shape = NuvioTheme.shapes.chip
        )),
        shape = CardDefaults.shape(shape = NuvioTheme.shapes.chip),
        scale = CardDefaults.scale(focusedScale = 1.02f)
    ) {
        Row(
            Modifier.padding(horizontal = spacing.lg, vertical = if (secondary) spacing.sm else spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.md)
        ) {
            Text(label, color = color, maxLines = 1,
                style = if (secondary) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium)
            if (resolution.isNotEmpty()) {
                Text(
                    resolution, color = color, style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.border(spacing.hairline, color.copy(alpha = 0.35f), NuvioTheme.shapes.badge)
                        .padding(horizontal = spacing.xs, vertical = spacing.xxs)
                )
            }
        }
    }
}
