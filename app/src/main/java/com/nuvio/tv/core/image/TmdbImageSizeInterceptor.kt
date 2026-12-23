package com.nuvio.tv.core.image

import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.size.Scale
import coil3.size.Size
import coil3.size.pxOrElse
import kotlin.math.ceil

/**
 * Addons often link TMDB artwork as "original", which is usually 4K. Decoding that for a 1080p
 * screen costs about four times the CPU, so ask TMDB for the smallest size that covers the request.
 */
internal class TmdbImageSizeInterceptor : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data as? String ?: return chain.proceed()
        val sizedUrl = tmdbUrlForSize(url, chain.size, request.scale) ?: return chain.proceed()
        val sizedRequest = request.newBuilder().data(sizedUrl)
        // A key made from the original address would serve this smaller copy to larger requests.
        if (request.diskCacheKey != null) sizedRequest.diskCacheKey(sizedUrl)
        val result = chain.withRequest(sizedRequest.build()).proceed()
        return if (result is ErrorResult) chain.proceed() else result
    }
}

private const val TMDB_ORIGINAL = "://image.tmdb.org/t/p/original/"
private val TMDB_WIDTHS = intArrayOf(500, 780, 1280, 1920)

/** Returns null when [url] has to be loaded as it is. */
internal fun tmdbUrlForSize(url: String, size: Size, scale: Scale): String? {
    if (!url.contains(TMDB_ORIGINAL)) return null
    if (!url.endsWith(".jpg") && !url.endsWith(".png")) return null
    val width = size.width.pxOrElse { return null }
    val height = size.height.pxOrElse { return null }
    // Filling a box can need more width than the box has. Backdrops are the widest art that does.
    val needed = if (scale == Scale.FILL) maxOf(width, ceil(height * 16 / 9f).toInt()) else width
    val sized = TMDB_WIDTHS.firstOrNull { it >= needed } ?: return null
    return url.replace(TMDB_ORIGINAL, "://image.tmdb.org/t/p/w$sized/")
}
