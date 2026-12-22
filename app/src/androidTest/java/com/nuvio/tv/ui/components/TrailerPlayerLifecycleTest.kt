package com.nuvio.tv.ui.components

import android.net.Uri
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.MainActivity
import com.nuvio.tv.core.player.LocalTrailerPlayerPool
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TrailerPlayerLifecycleTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun movieUri(): Uri {
        val file = File(instrumentation.targetContext.cacheDir, "movie-audio.mp4")
        instrumentation.context.assets.open(file.name).use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return Uri.fromFile(file)
    }

    @Test
    fun movingBetweenPostersKeepsTheNewTrailerPlayingUntilFocusLeaves() {
        val movie = movieUri()
        val urls = List(2) { movie.buildUpon().fragment("poster-$it").build() }
        val selected = mutableIntStateOf(1)
        val started = List(2) { CountDownLatch(1) }
        val stopped = CountDownLatch(1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var player: Player
            val listener = object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!isPlaying) return
                    val uri = player.currentMediaItem?.localConfiguration?.uri
                    urls.indexOf(uri).takeIf { it >= 0 }?.let { started[it].countDown() }
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (mediaItem == null && selected.intValue == -1) stopped.countDown()
                }
            }
            scenario.onActivity { activity ->
                val pool = activity.trailerPlayerPool
                player = checkNotNull(pool.acquire())
                player.addListener(listener)
                activity.setContent {
                    CompositionLocalProvider(LocalTrailerPlayerPool provides pool) {
                        Box(Modifier.fillMaxSize()) {
                            urls.forEachIndexed { index, uri ->
                                PosterTrailer(
                                    trailerUrl = if (index == selected.intValue) uri.toString() else null,
                                    trailerAudioUrl = null, muted = true,
                                    onEnded = {}, onFirstFrameRendered = {},
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }
                }
            }
            try {
                assertTrue("First poster", started[1].await(10, TimeUnit.SECONDS))
                scenario.onActivity { selected.intValue = 0 }
                assertTrue("Previous poster", started[0].await(10, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
                scenario.onActivity {
                    assertEquals(urls[0], player.currentMediaItem?.localConfiguration?.uri)
                    assertTrue(player.playWhenReady)
                    selected.intValue = -1
                }
                assertTrue("Left the row", stopped.await(5, TimeUnit.SECONDS))
                scenario.onActivity {
                    assertFalse(player.playWhenReady)
                    assertEquals(0, player.mediaItemCount)
                }
            } finally {
                scenario.onActivity { player.removeListener(listener) }
            }
        }
    }

    @Test
    fun trailerStartsOncePerVisitAndChangingVolumeKeepsTheSameMedia() {
        val uri = movieUri().toString()
        val muted = mutableStateOf(true)
        val initialFrame = CountDownLatch(1)
        val resumedFrame = CountDownLatch(1)
        val unmuted = CountDownLatch(1)
        val starts = AtomicInteger()
        val listener = object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (mediaItem != null) starts.incrementAndGet()
            }

            override fun onVolumeChanged(volume: Float) {
                if (volume == 1f && !muted.value) unmuted.countDown()
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var player: Player
            scenario.onActivity { activity ->
                val pool = activity.trailerPlayerPool
                player = checkNotNull(pool.acquire())
                player.addListener(listener)
                activity.setContent {
                    TrailerPlayer(
                        trailerUrl = uri,
                        isPlaying = true,
                        muted = muted.value,
                        onEnded = {},
                        onFirstFrameRendered = {
                            if (starts.get() == 1) initialFrame.countDown() else resumedFrame.countDown()
                        },
                        modifier = Modifier.fillMaxSize(),
                        trailerPlayerPool = pool
                    )
                }
            }
            try {
                assertTrue("First frame", initialFrame.await(10, TimeUnit.SECONDS))
                scenario.onActivity { muted.value = false }
                assertTrue("Volume changed", unmuted.await(5, TimeUnit.SECONDS))
                instrumentation.waitForIdleSync()
                assertEquals(1, starts.get())
                scenario.moveToState(Lifecycle.State.STARTED)
                scenario.onActivity {
                    assertFalse(player.playWhenReady)
                    assertEquals(0, player.mediaItemCount)
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertTrue("Playback resumed", resumedFrame.await(10, TimeUnit.SECONDS))
                assertEquals(2, starts.get())
            } finally {
                scenario.onActivity { player.removeListener(listener) }
            }
        }
    }
}
