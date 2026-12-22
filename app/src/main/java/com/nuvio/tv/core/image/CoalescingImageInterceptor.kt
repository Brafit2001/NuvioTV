package com.nuvio.tv.core.image

import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.request.CachePolicy
import coil3.request.ImageResult
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred

/**
 * Lazy layouts can start the real poster load while a prefetch is still decoding it.
 * Let Coil finish writing the first request to memory before the next checks the cache.
 * Each caller still gets its own request, lifecycle, fallback and normal retry on a miss.
 */
internal class CoalescingImageInterceptor : Interceptor {
    private val pending = ConcurrentHashMap<MemoryCache.Key, CompletableDeferred<Unit>>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val key = request.memoryCacheKey ?: return chain.proceed()
        if (request.memoryCachePolicy != CachePolicy.ENABLED) return chain.proceed()
        val cacheKey = MemoryCache.Key(key, request.memoryCacheKeyExtras)
        val completed = CompletableDeferred<Unit>()
        val other = pending.putIfAbsent(cacheKey, completed)
        if (other != null) {
            other.await()
            return chain.proceed()
        }

        try {
            return chain.proceed()
        } finally {
            pending.remove(cacheKey)
            completed.complete(Unit)
        }
    }
}
