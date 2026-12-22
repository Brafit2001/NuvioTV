package com.nuvio.tv.ui.screens.player

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.media3.common.MediaMetadata
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import coil3.asImage
import coil3.imageLoader
import coil3.memory.MemoryCache
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaSessionArtworkTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun systemControlsCanShowCachedPosterWhenServerIsOffline() {
        val result = loadCachedPoster(20, 30)
        assertEquals(Color.BLUE, result.getPixel(0, 0))
        assertEquals(20, result.width)
        assertEquals(30, result.height)
    }

    @Test fun largePosterIsScaledForSystemControlsWithoutCropping() {
        val result = loadCachedPoster(576, 1152)
        assertEquals(256, result.width)
        assertEquals(512, result.height)
        assertEquals(Color.BLUE, result.getPixel(0, 0))
        assertEquals(Color.GREEN, result.getPixel(result.width - 1, result.height - 1))
    }

    private fun loadCachedPoster(width: Int, height: Int): Bitmap {
        val uri = Uri.parse("http://127.0.0.1:1/poster-${System.nanoTime()}.png")
        val cache = checkNotNull(context.imageLoader.memoryCache)
        val key = MemoryCache.Key(uri.toString())
        val poster = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.BLUE)
            android.graphics.Canvas(this).drawRect(
                width / 2f, height / 2f, width.toFloat(), height.toFloat(),
                android.graphics.Paint().apply { color = Color.GREEN }
            )
        }
        cache[key] = MemoryCache.Value(poster.asImage())
        try {
            val metadata = MediaMetadata.Builder().setArtworkUri(uri).build()
            val result = checkNotNull(mediaSessionBitmapLoader(context).loadBitmapFromMetadata(metadata))
            return result.get(5, TimeUnit.SECONDS)
        } finally {
            cache.remove(key)
        }
    }

    @Test fun embeddedArtworkStillTakesPrecedenceOverTheUrl() {
        val image = Bitmap.createBitmap(20, 30, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val bytes = ByteArrayOutputStream().apply { image.compress(Bitmap.CompressFormat.PNG, 100, this) }
        val metadata = MediaMetadata.Builder()
            .setArtworkUri(Uri.parse("http://127.0.0.1:1/offline.png"))
            .setArtworkData(bytes.toByteArray(), MediaMetadata.PICTURE_TYPE_FRONT_COVER)
            .build()
        val result = checkNotNull(mediaSessionBitmapLoader(context).loadBitmapFromMetadata(metadata))
        assertEquals(Color.RED, result.get(5, TimeUnit.SECONDS).getPixel(0, 0))
    }
}
