package com.nuvio.tv.ui.screens.player

import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.nuvio.tv.data.local.InternalPlayerEngine
import androidx.lifecycle.ViewModelProvider
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.navigation.compose.rememberNavController
import androidx.navigation.NavHostController
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.MainActivity
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.navigation.NuvioNavHost
import com.nuvio.tv.ui.navigation.Screen
import com.nuvio.tv.ui.theme.NuvioTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalMovieAudioTest {
    @Test fun realPlayerSelectsSpanish() = checkPlayback("es", false)
    @Test fun realPlayerPausesWhenJapaneseIsAbsent() = checkPlayback("ja", false)
    @Test fun realPlayerRetriesWhenSpanishIsAbsent() = checkPlayback("es", true)

    @Test fun mpvConfirmsSpanishBeforeStarting() = checkPlayback("es", false, mpv = true)

    @Test fun exitingMovieReturnsSegmentsDeliveredAfterStop() {
        lateinit var allocator: DefaultAllocator
        val returned = CountDownLatch(1)
        checkPlayback("es", false) { vm ->
            val player = checkNotNull(vm.exoPlayer)
            allocator = checkNotNull(vm.controller._loadControl).allocator as DefaultAllocator
            // Model a loader returning its last segment after ExoPlayer resets the buffer.
            val outstanding = allocator.allocate()
            player.stop()
            Handler(player.playbackLooper).post {
                allocator.release(outstanding)
                returned.countDown()
            }
        }
        assertTrue("The playback thread must return its segment", returned.await(3, TimeUnit.SECONDS))
        assertEquals(0, allocator.totalBytesAllocated)
        assertEquals("The next movie should be able to reuse every segment", 0, allocator.memoryFootprint)
    }

    private fun checkPlayback(
        language: String,
        retry: Boolean,
        mpv: Boolean = false,
        onReady: (PlayerViewModel) -> Unit = {}
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun fixture(name: String): String {
            val file = File(instrumentation.targetContext.cacheDir, name)
            instrumentation.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
            return Uri.fromFile(file).toString()
        }
        val playable = fixture("movie-audio.mp4")
        val url = if (retry) fixture("english-only.mp4") else playable
        if (retry) MovieAudioFallbacks.set(url, 1, language, listOf(Stream(
            name = "1080p SPA", title = null, description = null, url = playable, ytId = null, infoHash = null,
            fileIdx = null, externalUrl = null, behaviorHints = null, addonName = "Local", addonLogo = null
        )))
        val route = Screen.Player.createRoute(streamUrl = url, title = "Test", requestedAudio = language, profileId = 1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            var nav: NavHostController? = null
            scenario.onActivity { activity ->
                activity.setContent {
                    val controller = rememberNavController()
                    nav = controller
                    NuvioTheme {
                        if (mpv) {
                            // Override this playback only. Leave the device's engine preference intact.
                            NavHost(controller, startDestination = "fixture") {
                                composable("fixture", arguments = listOf(
                                    navArgument("streamUrl") { defaultValue = url },
                                    navArgument("requestedAudio") { defaultValue = language }
                                )) {
                                    val vm = hiltViewModel<PlayerViewModel>()
                                    LaunchedEffect(vm) {
                                        vm.controller.initialPlaybackStarted = true
                                        vm.controller.initializePlayer(url, emptyMap(), InternalPlayerEngine.MVP_PLAYER, false)
                                    }
                                    PlayerScreen(vm, onBackPress = { _, _, _, _, _ -> })
                                }
                            }
                        } else NuvioNavHost(controller, startDestination = route)
                    }
                }
            }
            var passed = false
            var latest = ""
            val deadline = SystemClock.elapsedRealtime() + 18000
            while (!passed && SystemClock.elapsedRealtime() < deadline) {
                SystemClock.sleep(120)
                scenario.onActivity {
                    val entry = nav?.currentBackStackEntry ?: return@onActivity
                    if (!mpv && entry.destination.route != Screen.Player.route) return@onActivity
                    val vm = ViewModelProvider(entry)[PlayerViewModel::class.java]
                    val state = vm.uiState.value
                    val selected = state.audioTracks.firstOrNull { it.isSelected }?.audioLanguage()
                    latest = "playing=${state.isPlaying}, selected=$selected, pending=${vm.controller.movieAudio != null}, error=${state.error}, url=${vm.getCurrentStreamUrl()}"
                    if (state.isPlaying) {
                        assertEquals(latest, language, selected)
                        if (mpv) assertEquals(InternalPlayerEngine.MVP_PLAYER, vm.controller.currentInternalPlayerEngine)
                    }
                    passed = vm.controller.movieAudio == null && state.error == null && if (language == "ja") {
                        vm.controller.userPausedManually && !state.isPlaying && state.audioTracks.isNotEmpty()
                    } else state.isPlaying && selected == "es" && vm.getCurrentStreamUrl() == playable
                    if (passed) onReady(vm)
                }
            }
            assertTrue(latest, passed)
        }
    }
}
