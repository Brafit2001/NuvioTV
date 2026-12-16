package com.nuvio.tv.ui.components

import com.nuvio.tv.ui.theme.NuvioTheme

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.CardGlow
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Glow
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.CachePolicy
import coil3.request.allowHardware
import coil3.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import kotlin.math.max

private val collectionGlowColorCache = LruCache<String, Color>(128)

/**
 * Only focused cards sample artwork, once the cover has loaded into the disk cache.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun rememberArtworkBackedCardGlow(
    imageUrl: String?,
    fallbackSeed: String,
    enabled: Boolean,
    fallbackColor: Color = NuvioTheme.colors.FocusBackground,
    isFocused: () -> Boolean,
    isArtworkReady: () -> Boolean
): CardGlow {
    val focusedGlow = rememberArtworkBackedFocusGlow(imageUrl, fallbackSeed, enabled, fallbackColor, isFocused, isArtworkReady)
    return remember(focusedGlow) { CardDefaults.glow(focusedGlow = focusedGlow) }
}

/** The focused [Glow] of [rememberArtworkBackedCardGlow], for cards that take a plain [Glow]. */
@Composable
fun rememberArtworkBackedFocusGlow(
    imageUrl: String?,
    fallbackSeed: String,
    enabled: Boolean,
    fallbackColor: Color = NuvioTheme.colors.FocusBackground,
    isFocused: () -> Boolean,
    isArtworkReady: () -> Boolean
): Glow {
    if (!enabled) return Glow.None

    val context = LocalContext.current
    var glowColor by remember(imageUrl, fallbackSeed, fallbackColor) { mutableStateOf<Color?>(null) }
    val latestIsFocused by rememberUpdatedState(isFocused)
    val latestIsArtworkReady by rememberUpdatedState(isArtworkReady)

    LaunchedEffect(context, imageUrl, fallbackSeed, fallbackColor) {
        snapshotFlow { latestIsFocused() }.first { it }
        val cached = imageUrl?.let(collectionGlowColorCache::get)
        val fallback = cached ?: deriveFallbackGlowColor(fallbackSeed, fallbackColor)
        glowColor = fallback
        if (cached != null || imageUrl.isNullOrBlank()) return@LaunchedEffect
        // Cold covers can finish loading after focus lands. Observe both events in either order.
        glowColor = awaitArtworkGlowColor({ latestIsFocused() }, { latestIsArtworkReady() }) {
            collectionGlowColorCache.get(imageUrl) ?: sampleArtworkGlowColor(context, imageUrl) ?: fallback
        }
    }

    val color = glowColor ?: return Glow.None
    return remember(color) {
        Glow(
            elevationColor = color,
            elevation = 28.dp
        )
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal suspend fun awaitArtworkGlowColor(
    isFocused: () -> Boolean,
    isArtworkReady: () -> Boolean,
    sample: suspend () -> Color
): Color = snapshotFlow { isFocused() && isArtworkReady() }
    .mapLatest { ready -> if (ready) sample() else null }
    .filterNotNull()
    .first()

private suspend fun sampleArtworkGlowColor(context: Context, imageUrl: String): Color? =
    withContext(Dispatchers.IO) {
        // Software bitmap for pixel access. Read the artwork the card already cached on disk,
        // never from the network, and keep this small copy out of the memory cache.
        val request = ImageRequest.Builder(context)
            .data(imageUrl)
            .allowHardware(false)
            .memoryCachePolicy(CachePolicy.READ_ONLY)
            .networkCachePolicy(CachePolicy.DISABLED)
            .size(coil3.size.Size(96, 96))
            .build()
        val image = (context.imageLoader.execute(request) as? SuccessResult)?.image
        val bitmap = (image as? coil3.BitmapImage)?.bitmap ?: return@withContext null
        sampledGlowColor(bitmap)?.also { collectionGlowColorCache.put(imageUrl, it) }
    }

private fun sampledGlowColor(bitmap: Bitmap): Color? {
    val width = bitmap.width
    val height = bitmap.height
    if (width <= 0 || height <= 0) return null

    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
    val stepX = max(1, width / 12)
    val stepY = max(1, height / 12)
    var weightedRed = 0f
    var weightedGreen = 0f
    var weightedBlue = 0f
    var totalWeight = 0f

    for (y in 0 until height step stepY) {
        for (x in 0 until width step stepX) {
            val pixel = pixels[y * width + x]
            val alpha = android.graphics.Color.alpha(pixel) / 255f
            if (alpha < 0.35f) continue

            weightedRed += android.graphics.Color.red(pixel) * alpha
            weightedGreen += android.graphics.Color.green(pixel) * alpha
            weightedBlue += android.graphics.Color.blue(pixel) * alpha
            totalWeight += alpha
        }
    }

    if (totalWeight <= 0f) return null

    return stabilizeGlowColor(
        Color(
            red = (weightedRed / totalWeight) / 255f,
            green = (weightedGreen / totalWeight) / 255f,
            blue = (weightedBlue / totalWeight) / 255f,
            alpha = 0.92f
        )
    )
}

private fun deriveFallbackGlowColor(seed: String, fallbackColor: Color): Color {
    if (seed.isBlank()) return stabilizeGlowColor(fallbackColor)
    val hue = ((seed.hashCode().toLong() and 0xffffffffL) % 360L).toFloat()
    val seededAccent = Color.hsv(hue = hue, saturation = 0.48f, value = 0.82f)
    return stabilizeGlowColor(lerp(fallbackColor, seededAccent, 0.55f))
}

private fun stabilizeGlowColor(color: Color): Color {
    val opaque = color.copy(alpha = 1f)
    val balanced = when {
        opaque.luminance() < 0.18f -> lerp(opaque, Color.White, 0.30f)
        opaque.luminance() > 0.84f -> lerp(opaque, Color.Black, 0.18f)
        else -> opaque
    }
    return balanced.copy(alpha = 0.92f)
}