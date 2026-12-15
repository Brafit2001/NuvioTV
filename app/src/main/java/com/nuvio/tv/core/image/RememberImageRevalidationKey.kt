package com.nuvio.tv.core.image

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember

/**
 * Returns a key that increments when [imageUrl] gets a fresh version
 * via background revalidation. Use as part of memoryCacheKey to force reload.
 */
@Composable
fun rememberImageRevalidationKey(imageUrl: String?): Int {
    if (imageUrl == null) return 0
    val version by remember(imageUrl) {
        derivedStateOf { ImageInvalidationBus.versionFor(imageUrl) }
    }
    return version
}
