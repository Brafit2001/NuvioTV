package com.nuvio.tv.ui.screens.stream

import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MovieAudioPickerTvTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun press(key: Int) {
        compose.waitForIdle()
        instrumentation.sendKeyDownUpSync(key)
        compose.waitForIdle()
    }

    @Test fun remoteSelectsSpanishAsMoreSourcesArrive() {
        var choices by mutableStateOf(emptyList<MovieAudioChoice>())
        var selected: String? = null
        compose.setContent {
            NuvioTheme {
                MovieAudioPicker(StreamScreenUiState(title = "The Italian Job"), choices, false,
                    {}, {}, {}) { selected = it }
            }
        }
        compose.runOnIdle {
            choices = listOf(MovieAudioChoice("en", 2160, emptyList()), MovieAudioChoice("es", 720, emptyList()))
        }
        compose.onNodeWithText("4K").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        compose.runOnIdle { choices = choices.map { if (it.language == "es") it.copy(resolution = 1080) else it } }
        compose.onNodeWithText("1080p").assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals("es", selected) }
    }

    @Test fun remoteScrollsToLastLanguageAndBackToActions() {
        val choices = listOf("en", "es", "es-419", "fr", "it", "de", "ja", "pt-br").map {
            MovieAudioChoice(it, 1080, emptyList())
        }
        var action = ""
        compose.setContent {
            NuvioTheme {
                MovieAudioPicker(StreamScreenUiState(title = "Interstellar"), choices, true,
                    { action = "details" }, { action = "close" }, {}) { action = it }
            }
        }
        repeat(choices.lastIndex) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals("pt-br", action) }
        repeat(choices.lastIndex) { press(KeyEvent.KEYCODE_DPAD_LEFT) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals("details", action) }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals("close", action) }
    }

    @Test fun unknownAudioDefaultsToManualAndKeepsDetailsReachable() {
        var action = ""
        compose.setContent {
            NuvioTheme {
                MovieAudioPicker(StreamScreenUiState(title = "Film"), emptyList(), true,
                    { action = "details" }, {}, { action = "manual" }) { action = it }
            }
        }
        compose.onNodeWithText(instrumentation.targetContext.getString(R.string.movie_audio_missing)).assertIsDisplayed()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals("manual", action) }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        compose.runOnIdle { assertEquals("details", action) }
    }
}
