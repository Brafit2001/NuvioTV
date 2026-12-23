package com.nuvio.tv.core.image

import coil3.size.Scale
import coil3.size.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TmdbImageSizeInterceptorTest {
    private val base = "https://image.tmdb.org/t/p"

    @Test
    fun `picks the smallest size that covers the request`() {
        assertEquals("$base/w1920/a.jpg", tmdbUrlForSize("$base/original/a.jpg", Size(1920, 1080), Scale.FILL))
        assertEquals("$base/w780/a.jpg", tmdbUrlForSize("$base/original/a.jpg", Size(610, 343), Scale.FILL))
        assertEquals("$base/w500/a.png", tmdbUrlForSize("$base/original/a.png", Size(440, 200), Scale.FIT))
    }

    @Test
    fun `a backdrop filling a portrait box keeps enough height`() {
        assertEquals("$base/w780/a.jpg", tmdbUrlForSize("$base/original/a.jpg", Size(229, 343), Scale.FILL))
    }

    @Test
    fun `leaves other images alone`() {
        assertNull(tmdbUrlForSize("$base/w1280/a.jpg", Size(440, 200), Scale.FIT))
        assertNull(tmdbUrlForSize("$base/original/a.svg", Size(440, 200), Scale.FIT))
        assertNull(tmdbUrlForSize("https://example.com/original/a.jpg", Size(440, 200), Scale.FIT))
        assertNull(tmdbUrlForSize("$base/original/a.jpg", Size(3840, 2160), Scale.FILL))
        assertNull(tmdbUrlForSize("$base/original/a.jpg", Size.ORIGINAL, Scale.FIT))
    }
}
