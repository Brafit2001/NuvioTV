package com.nuvio.tv.core.image

import android.graphics.Bitmap
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConcurrentPosterLoadTest {
    private object Poster

    @Test fun visiblePosterReusesPendingPrefetch() = checkPoster(cancelPrefetch = false)

    @Test fun cancelledPrefetchDoesNotCancelVisiblePoster() = checkPoster(cancelPrefetch = true)

    private fun checkPoster(cancelPrefetch: Boolean) = runBlocking {
        withTimeout(5_000) {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val loader = context.imageLoader
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val fetches = AtomicInteger()
            val request = ImageRequest.Builder(context)
                .data(Poster)
                .size(32)
                .memoryCacheKey("test-poster-${System.nanoTime()}")
                .fetcherFactory(Fetcher.Factory<Poster> { _, _, _ ->
                    Fetcher {
                        if (fetches.incrementAndGet() == 1) {
                            started.complete(Unit)
                            release.await()
                        }
                        ImageFetchResult(
                            Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).asImage(),
                            isSampled = false,
                            dataSource = DataSource.NETWORK
                        )
                    }
                })
                .build()

            val prefetch = async { loader.execute(request) }
            started.await()
            val visible = async(start = CoroutineStart.UNDISPATCHED) { loader.execute(request) }
            // A different fallback must be able to finish while the first load is held.
            val other = request.newBuilder()
                .memoryCacheKeyExtra(CustomPosterFallbackInterceptor.FALLBACK_URL_KEY, "different")
                .build()
            assertTrue(loader.execute(other) is SuccessResult)
            if (cancelPrefetch) prefetch.cancelAndJoin() else {
                release.complete(Unit)
                assertTrue(prefetch.await() is SuccessResult)
            }
            val displayed = visible.await() as SuccessResult
            assertEquals(if (cancelPrefetch) DataSource.NETWORK else DataSource.MEMORY_CACHE, displayed.dataSource)
            assertEquals(if (cancelPrefetch) 3 else 2, fetches.get())
        }
    }
}
