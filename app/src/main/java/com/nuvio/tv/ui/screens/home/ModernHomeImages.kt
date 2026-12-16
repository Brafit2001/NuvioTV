package com.nuvio.tv.ui.screens.home

import android.content.Context
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import coil3.ImageLoader
import coil3.memory.MemoryCache
import coil3.request.ImageRequest
import com.nuvio.tv.core.image.CustomPosterFallbackInterceptor
import com.nuvio.tv.core.image.ImageInvalidationBus
import com.nuvio.tv.domain.model.isPlaceholder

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
        metaPreview?.background ?: heroPreview.backdrop ?: metaPreview?.rawPosterUrl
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
    val url = collapsedImageUrl(landscape, alwaysShowClearlogo) ?: return null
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
