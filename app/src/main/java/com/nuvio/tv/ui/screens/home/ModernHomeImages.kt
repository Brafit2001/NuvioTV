package com.nuvio.tv.ui.screens.home

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.imageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import coil3.size.Scale
import com.nuvio.tv.core.image.CustomPosterFallbackInterceptor
import com.nuvio.tv.core.image.ImageInvalidationBus
import com.nuvio.tv.domain.model.isPlaceholder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

internal fun heroImageRequest(
    context: Context,
    url: String,
    widthPx: Int,
    heightPx: Int,
    previousUrl: String? = null
): ImageRequest {
    fun key(image: String) = "hero_${image}_${widthPx}x${heightPx}"
    return ImageRequest.Builder(context)
        .data(url)
        .memoryCacheKey(key(url))
        .size(widthPx, heightPx)
        // Match AsyncImage's ContentScale.Crop during prefetch too.
        .scale(Scale.FILL)
        .apply {
            if (previousUrl != null && previousUrl != url) {
                placeholderMemoryCacheKey(key(previousUrl))
            }
        }
        .build()
}

internal fun heroLogoRequest(context: Context, url: String, density: Density): ImageRequest {
    val width = with(density) { 220.dp.roundToPx() }
    val height = with(density) { 100.dp.roundToPx() }
    return ImageRequest.Builder(context)
        .data(url)
        .memoryCacheKey("hero_logo_${url}_${width}x${height}")
        .size(width, height)
        .scale(Scale.FIT)
        .build()
}

/** Only one adjacent movie, after focus settles and only if it fits comfortably
 * alongside the visible cards. Use the exact same decode size and cache key as the hero. */
@Composable
internal fun PrefetchNextHero(widthPx: Int, heightPx: Int, next: () -> HeroPreview?) {
    val context = LocalContext.current.applicationContext
    val density = LocalDensity.current
    val current by rememberUpdatedState(next)
    LaunchedEffect(context, density, widthPx, heightPx) {
        val loader = context.imageLoader
        val cacheBudget = loader.memoryCache?.maxSize ?: return@LaunchedEffect
        if (widthPx.toLong() * heightPx * 4 > cacheBudget / 8) return@LaunchedEffect
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return@LaunchedEffect
        snapshotFlow { current()?.let { it.backdrop to it.logo } }.collectLatest { artwork ->
            val (backdrop, logo) = artwork ?: return@collectLatest
            delay(180L)
            withContext(Dispatchers.IO) {
                if (connectivity.isActiveNetworkMetered) return@withContext
                if (!backdrop.isNullOrBlank() && !backdrop.isPlaceholder()) {
                    loader.enqueueIfNeeded(heroImageRequest(context, backdrop, widthPx, heightPx))
                }
                if (!logo.isNullOrBlank() && !logo.isPlaceholder()) {
                    loader.enqueueIfNeeded(heroLogoRequest(context, logo, density))
                }
            }
        }
    }
}

internal fun ModernCarouselItem.collapsedImageUrl(
    landscape: Boolean,
    alwaysShowClearlogo: Boolean,
    backdrop: String? = heroPreview.frozenBackdropUrl?.takeUnless { it.isPlaceholder() }
        ?: heroPreview.backdrop?.takeUnless { it.isPlaceholder() }
): String? = when {
    landscape && payload is ModernPayload.Catalog ->
        metaPreview?.landscapePoster?.takeUnless { alwaysShowClearlogo } ?: backdrop ?: heroPreview.poster
    payload is ModernPayload.CollectionFolder && !payload.coverEmoji.isNullOrBlank() -> imageUrl
    else -> imageUrl ?: heroPreview.poster ?: heroPreview.backdrop
}

internal fun ModernCarouselItem.posterFallbackUrl(landscape: Boolean, alwaysShowClearlogo: Boolean): String? =
    if (landscape && !alwaysShowClearlogo && !metaPreview?.landscapePoster.isNullOrBlank()) {
        metaPreview.background ?: heroPreview.backdrop ?: metaPreview.rawPosterUrl
    } else {
        metaPreview?.rawPosterUrl
    }

internal fun catalogImageRequest(
    context: Context,
    url: String,
    widthPx: Int,
    heightPx: Int,
    fallbackUrl: String?,
    version: Int = ImageInvalidationBus.versionFor(url)
): ImageRequest = ImageRequest.Builder(context)
    .data(url)
    .memoryCacheKey(catalogPosterMemoryCacheKey(url, widthPx, heightPx, version))
    .size(width = widthPx, height = heightPx)
    .scale(Scale.FILL)
    .apply {
        if (version > 0) {
            placeholderMemoryCacheKey(catalogPosterMemoryCacheKey(url, widthPx, heightPx, version - 1))
        }
        if (!fallbackUrl.isNullOrBlank() && fallbackUrl != url) {
            memoryCacheKeyExtra(CustomPosterFallbackInterceptor.FALLBACK_URL_KEY, fallbackUrl)
        }
    }
    .build()

internal fun ModernCarouselItem.catalogPrefetchRequest(
    context: Context,
    density: Density,
    landscape: Boolean,
    alwaysShowClearlogo: Boolean,
    portraitWidth: Dp,
    portraitHeight: Dp,
    landscapeWidth: Dp,
    landscapeHeight: Dp
): ImageRequest? {
    val url = collapsedImageUrl(landscape, alwaysShowClearlogo)
        ?.takeUnless { it.isBlank() || it.isPlaceholder() } ?: return null
    val metrics = catalogCardMetrics(landscape, portraitWidth, portraitHeight, landscapeWidth, landscapeHeight)
    return catalogImageRequest(
        context, url,
        with(density) { metrics.width.roundToPx() }.coerceAtLeast(1),
        with(density) { metrics.height.roundToPx() }.coerceAtLeast(1),
        posterFallbackUrl(landscape, alwaysShowClearlogo)
    )
}

internal fun ImageLoader.enqueueIfNeeded(request: ImageRequest) {
    val key = MemoryCache.Key(requireNotNull(request.memoryCacheKey), request.memoryCacheKeyExtras)
    if (memoryCache?.get(key) == null) enqueue(request)
}

/** Nearest first, excluding visible cards. The first item may be partially off-screen. */
internal fun posterPrefetchIndices(
    visible: IntRange,
    itemCount: Int,
    backwards: Boolean,
    distance: Int
): IntProgression {
    // A row can shrink before LazyRow reports its new visible range.
    if (visible.isEmpty() || visible.first !in 0 until itemCount || distance <= 0) return IntRange.EMPTY
    return if (backwards) {
        (visible.first - 1) downTo (visible.first - distance).coerceAtLeast(0)
    } else {
        (visible.last + 1)..minOf(visible.last + distance, itemCount - 1)
    }
}
