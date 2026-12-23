package com.nuvio.tv.core.startup

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** Longest the account, sync and addon graphs wait when no screen reports itself drawn. */
internal const val STARTUP_GATE_MAX_WAIT_MS = 4_000L

/**
 * Keeps the account, network and sync graphs out of the way until the profile picker is on screen.
 *
 * The picker only needs data stored on the device, while those graphs take every core of a TV for
 * more than a second. Launches that go straight to Home need them at once, so they open the gate
 * as soon as the stored profile settings say there is no picker.
 */
@Singleton
class StartupGate @Inject constructor() {
    private val opened = CompletableDeferred<Unit>()

    fun open() {
        opened.complete(Unit)
    }

    suspend fun await() {
        withTimeoutOrNull(STARTUP_GATE_MAX_WAIT_MS) { opened.await() }
    }
}

/** Builds a deferred singleton (and its graph) off the main thread. */
suspend fun <T> dagger.Lazy<T>.getOffMain(): T = withContext(Dispatchers.IO) { get() }
