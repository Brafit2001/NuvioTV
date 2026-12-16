package com.nuvio.tv.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.nuvio.tv.domain.model.CollectionFolder

fun collectionFolderCardImageUrl(folder: CollectionFolder): String? {
    // GIF URL is only used as an animated overlay on focus (when focusGifEnabled is true).
    // When focusGifEnabled is off, fall back to cover image only — don't use the GIF
    // as a static poster since it would still animate via Coil's GIF decoder.
    return folder.coverImageUrl?.trim()?.takeIf { it.isNotEmpty() }
}

/** Focus GIF of a collection folder card. Reads [isFocused] here so a focus change only recomposes this overlay. */
@Composable
internal fun FocusGifOverlay(
    gifUrl: String,
    isFocused: State<Boolean>,
    requestWidthPx: Int,
    requestHeightPx: Int,
    contentScale: ContentScale
) {
    if (!isFocused.value) return
    val context = LocalContext.current
    val gifModel = remember(context, gifUrl, requestWidthPx, requestHeightPx) {
        ImageRequest.Builder(context)
            .data(gifUrl)
            .memoryCacheKey("${gifUrl}_${requestWidthPx}x${requestHeightPx}")
            .size(width = requestWidthPx, height = requestHeightPx)
            .build()
    }
    var gifLoaded by remember(gifUrl) { mutableStateOf(false) }
    val gifAlphaState = animateFloatAsState(
        targetValue = if (gifLoaded) 1f else 0f,
        animationSpec = tween(durationMillis = 200),
        label = "gifFadeIn"
    )
    AsyncImage(
        model = gifModel,
        contentDescription = null,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = gifAlphaState.value },
        contentScale = contentScale,
        onSuccess = { gifLoaded = true }
    )
}
