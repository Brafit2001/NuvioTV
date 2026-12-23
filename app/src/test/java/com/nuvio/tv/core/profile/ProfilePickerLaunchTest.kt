package com.nuvio.tv.core.profile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilePickerLaunchTest {

    @Test
    fun `several profiles stop the launch at the picker`() {
        assertTrue(opensProfilePickerOnLaunch(3, hasEverSelectedProfile = true, rememberLastProfile = false))
        assertTrue(opensProfilePickerOnLaunch(2, hasEverSelectedProfile = false, rememberLastProfile = true))
    }

    @Test
    fun `one profile or a remembered one goes straight to Home`() {
        assertFalse(opensProfilePickerOnLaunch(1, hasEverSelectedProfile = true, rememberLastProfile = false))
        assertFalse(opensProfilePickerOnLaunch(3, hasEverSelectedProfile = true, rememberLastProfile = true))
    }
}
