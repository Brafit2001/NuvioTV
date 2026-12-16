package com.nuvio.tv.ui.screens.detail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TrailerLookupTest {
    @Test fun `manual button needs discovery when only the trailer service may know a trailer`() {
        assertTrue(shouldLookupTrailerOnOpen(false, true, emptyList()))
        assertTrue(shouldLookupTrailerOnOpen(false, true, listOf(" ")))
    }

    @Test fun `known trailers can wait for a press unless autoplay is enabled`() {
        assertFalse(shouldLookupTrailerOnOpen(false, true, listOf("id")))
        assertTrue(shouldLookupTrailerOnOpen(true, false, listOf("id")))
        assertFalse(shouldLookupTrailerOnOpen(false, false, emptyList()))
    }
}
