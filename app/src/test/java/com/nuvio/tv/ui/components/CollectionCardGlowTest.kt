package com.nuvio.tv.ui.components

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CollectionCardGlowTest {
    @Test
    fun `a cold cover supplies its glow without requiring a second focus`() = runTest {
        val loaded = mutableStateOf(false)
        var samples = 0
        val glow = async {
            awaitArtworkGlowColor({ true }, { loaded.value }) {
                samples++
                Color.Red
            }
        }
        runCurrent()
        assertEquals(0, samples)

        Snapshot.withMutableSnapshot { loaded.value = true }
        assertEquals(Color.Red, glow.await())
        assertEquals(1, samples)
    }

    @Test
    fun `a loaded cover waits for focus before sampling`() = runTest {
        val focused = mutableStateOf(false)
        var samples = 0
        val glow = async {
            awaitArtworkGlowColor({ focused.value }, { true }) {
                samples++
                Color.Blue
            }
        }
        runCurrent()
        assertEquals(0, samples)

        Snapshot.withMutableSnapshot { focused.value = true }
        assertEquals(Color.Blue, glow.await())
        assertEquals(1, samples)
    }
}
