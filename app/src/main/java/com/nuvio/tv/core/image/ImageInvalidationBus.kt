package com.nuvio.tv.core.image

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * Tracks version counters and emits URLs of images that were refreshed by background revalidation.
 * Composables observe [versionFor] via `derivedStateOf` to reload visible posters in-place
 * without spawning a coroutine collector per card.
 */
object ImageInvalidationBus {
    private const val MAX_VERSION_ENTRIES = 512

    private val versionsLock = Any()
    private val versions = mutableStateMapOf<String, Int>()

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val events: SharedFlow<String> = _events.asSharedFlow()

    fun versionFor(url: String): Int = versions[url] ?: 0

    fun notifyInvalidated(url: String) {
        synchronized(versionsLock) {
            Snapshot.withMutableSnapshot {
                if (versions.size >= MAX_VERSION_ENTRIES && !versions.containsKey(url)) {
                    versions.keys.firstOrNull()?.let(versions::remove)
                }
                versions[url] = (versions[url] ?: 0) + 1
            }
        }
        _events.tryEmit(url)
    }
}
