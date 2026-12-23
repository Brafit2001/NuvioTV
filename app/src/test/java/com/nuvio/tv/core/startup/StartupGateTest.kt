package com.nuvio.tv.core.startup

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StartupGateTest {

    @Test
    fun `work waits until the gate opens`() = runTest {
        val gate = StartupGate()
        val work = async { gate.await() }
        runCurrent()
        assertFalse(work.isCompleted)

        gate.open()
        runCurrent()
        assertTrue(work.isCompleted)
        assertEquals(0L, currentTime)
    }

    @Test
    fun `work goes ahead if no screen ever opens the gate`() = runTest {
        StartupGate().await()
        assertEquals(STARTUP_GATE_MAX_WAIT_MS, currentTime)
    }
}
