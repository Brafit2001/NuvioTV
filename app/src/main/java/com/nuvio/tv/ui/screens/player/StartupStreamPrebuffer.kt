package com.nuvio.tv.ui.screens.player

import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.ui.screens.settings.MemoryBudget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Speculatively resolves redirects, warms the shared playback HTTP connection pool, and buffers
 * the opening prefix of a progressive movie stream in memory while the user picks an audio
 * language so ExoPlayer / MPV can start almost instantaneously on selection.
 */
@UnstableApi
internal object StartupStreamPrebuffer {
    private const val TAG = "StartupStreamPrebuffer"
    internal const val DEFAULT_PREBUFFER_BYTES = 1 * 1024 * 1024
    internal const val LOW_RAM_PREBUFFER_BYTES = 512 * 1024
    internal const val EXCEEDED_PREFIX = -2
    private const val READ_CHUNK_BYTES = 32 * 1024
    private const val ENTRY_TTL_NS = 45L * 1_000_000_000L

    enum class Status {
        LOADING,
        READY,
        COMPLETE,
        FAILED,
        CANCELLED
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val entriesLock = Any()
    private val entries = LinkedHashMap<String, PrebufferEntry>()

    @VisibleForTesting
    internal var clientProvider: (Map<String, String>) -> OkHttpClient = { headers ->
        PlayerPlaybackNetworking.createHttpClient(headers)
    }

    @VisibleForTesting
    internal var allowLoopbackForTest: Boolean = false

    @VisibleForTesting
    internal var maxBytesOverride: Int? = null

    @VisibleForTesting
    internal var maxEntriesOverride: Int? = null

    @VisibleForTesting
    internal var ttlNsOverride: Long? = null

    internal class PrebufferEntry(
        val key: String,
        val normalizedUrl: String,
        val maxBytes: Int,
        val createdAtNs: Long = System.nanoTime()
    ) {
        val lock = Object()

        @Volatile var status: Status = Status.LOADING
        @Volatile var bytesBuffered: Int = 0
        @Volatile var totalLength: Long = C.LENGTH_UNSET.toLong()
        @Volatile var resolvedUrl: String? = null
        @Volatile var responseHeaders: Map<String, List<String>> = emptyMap()
        @Volatile var contentType: String? = null
        @Volatile var acceptsRanges: Boolean = false
        @Volatile var buffer: ByteArray? = null
        @Volatile var call: Call? = null
        @Volatile var job: Job? = null

        fun isExpired(nowNs: Long = System.nanoTime()): Boolean {
            val ttl = ttlNsOverride ?: ENTRY_TTL_NS
            return nowNs - createdAtNs > ttl
        }

        fun awaitHeaders(timeoutMs: Long): Boolean {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            synchronized(lock) {
                while (status == Status.LOADING) {
                    val remainingNs = deadlineNs - System.nanoTime()
                    if (remainingNs <= 0L) return false
                    val waitMs = remainingNs / 1_000_000L
                    val waitNanos = (remainingNs % 1_000_000L).toInt()
                    try {
                        lock.wait(waitMs, waitNanos)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
                return status == Status.READY || status == Status.COMPLETE
            }
        }

        fun readAt(position: Long, dest: ByteArray, offset: Int, length: Int): Int {
            if (position < 0L || position >= maxBytes) return EXCEEDED_PREFIX
            val posInt = position.toInt()
            synchronized(lock) {
                while (posInt >= bytesBuffered) {
                    when (status) {
                        Status.LOADING, Status.READY -> {
                            try {
                                lock.wait(100L)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return EXCEEDED_PREFIX
                            }
                        }
                        Status.COMPLETE -> {
                            val total = totalLength
                            return if (total >= 0L && position >= total) {
                                C.RESULT_END_OF_INPUT
                            } else {
                                EXCEEDED_PREFIX
                            }
                        }
                        Status.FAILED, Status.CANCELLED -> return EXCEEDED_PREFIX
                    }
                }
                val data = buffer ?: return EXCEEDED_PREFIX
                val available = (bytesBuffered - posInt).coerceAtMost(length)
                System.arraycopy(data, posInt, dest, offset, available)
                return available
            }
        }

        fun readIntoByteBuffer(position: Long, dest: java.nio.ByteBuffer, length: Int): Int {
            if (position < 0L || position >= maxBytes) return EXCEEDED_PREFIX
            val posInt = position.toInt()
            synchronized(lock) {
                while (posInt >= bytesBuffered) {
                    when (status) {
                        Status.LOADING, Status.READY -> {
                            try {
                                lock.wait(100L)
                            } catch (_: InterruptedException) {
                                Thread.currentThread().interrupt()
                                return EXCEEDED_PREFIX
                            }
                        }
                        Status.COMPLETE -> {
                            val total = totalLength
                            return if (total >= 0L && position >= total) {
                                C.RESULT_END_OF_INPUT
                            } else {
                                EXCEEDED_PREFIX
                            }
                        }
                        Status.FAILED, Status.CANCELLED -> return EXCEEDED_PREFIX
                    }
                }
                val data = buffer ?: return EXCEEDED_PREFIX
                val available = (bytesBuffered - posInt).coerceAtMost(length).coerceAtMost(dest.remaining())
                dest.put(data, posInt, available)
                return available
            }
        }

        fun invalidateResolvedUrl() {
            synchronized(lock) {
                resolvedUrl = null
            }
        }

        fun cancel() {
            synchronized(lock) {
                if (status == Status.COMPLETE || status == Status.FAILED || status == Status.CANCELLED) {
                    return
                }
                status = Status.CANCELLED
                buffer = null
                lock.notifyAll()
            }
            runCatching { call?.cancel() }
            job?.cancel()
        }
    }

    fun prewarm(url: String?, headers: Map<String, String> = emptyMap(), filename: String? = null) {
        val rawUrl = url?.trim()?.takeIf { it.isNotBlank() } ?: return
        val normalized = PlayerMediaSourceFactory.normalizePlaybackRequest(rawUrl, headers)
        if (!isPrewarmEligible(normalized.url, filename)) return

        val key = buildKey(normalized.url, normalized.headers)
        val nowNs = System.nanoTime()
        val entry: PrebufferEntry
        synchronized(entriesLock) {
            pruneExpiredLocked(nowNs)
            val existing = entries[key]
            if (existing != null &&
                !existing.isExpired(nowNs) &&
                existing.status != Status.FAILED &&
                existing.status != Status.CANCELLED
            ) {
                // Touch for LRU ordering.
                entries.remove(key)
                entries[key] = existing
                return
            }
            val limit = maxEntries()
            while (entries.size >= limit) {
                val eldestKey = entries.entries.firstOrNull()?.key ?: break
                entries.remove(eldestKey)?.cancel()
            }
            entry = PrebufferEntry(
                key = key,
                normalizedUrl = normalized.url,
                maxBytes = maxBytesPerEntry(),
                createdAtNs = nowNs
            )
            entries[key] = entry
        }

        entry.job = scope.launch {
            fetchPrefix(entry, normalized.headers)
        }
    }

    fun findEntry(url: String?, headers: Map<String, String> = emptyMap()): PrebufferEntry? {
        val rawUrl = url?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val normalized = PlayerMediaSourceFactory.normalizePlaybackRequest(rawUrl, headers)
        val key = buildKey(normalized.url, normalized.headers)
        val nowNs = System.nanoTime()
        synchronized(entriesLock) {
            pruneExpiredLocked(nowNs)
            val entry = entries[key] ?: return null
            if (entry.status == Status.FAILED || entry.status == Status.CANCELLED) {
                entries.remove(key)
                return null
            }
            return entry
        }
    }

    fun resolvedUrlFor(url: String?, headers: Map<String, String> = emptyMap()): String? {
        val entry = findEntry(url, headers) ?: return null
        val status = entry.status
        if (status != Status.READY && status != Status.COMPLETE) return null
        return entry.resolvedUrl?.takeIf { it.isNotBlank() }
    }

    /** Cancels all active prewarms except the one matching [keepUrl] (if provided). */
    fun cancelExcept(keepUrl: String?, keepHeaders: Map<String, String> = emptyMap()) {
        val keepKey = keepUrl?.trim()?.takeIf { it.isNotBlank() }?.let { raw ->
            val normalized = PlayerMediaSourceFactory.normalizePlaybackRequest(raw, keepHeaders)
            buildKey(normalized.url, normalized.headers)
        }
        val toCancel = mutableListOf<PrebufferEntry>()
        synchronized(entriesLock) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val (k, v) = iterator.next()
                if (k != keepKey) {
                    iterator.remove()
                    toCancel += v
                }
            }
        }
        toCancel.forEach { it.cancel() }
    }

    fun cancelAll() = cancelExcept(keepUrl = null)

    @VisibleForTesting
    internal fun resetForTesting() {
        cancelAll()
        clientProvider = { headers -> PlayerPlaybackNetworking.createHttpClient(headers) }
        allowLoopbackForTest = false
        maxBytesOverride = null
        maxEntriesOverride = null
        ttlNsOverride = null
    }

    private fun maxBytesPerEntry(): Int =
        maxBytesOverride ?: if (MemoryBudget.isLowRamTier) LOW_RAM_PREBUFFER_BYTES else DEFAULT_PREBUFFER_BYTES

    private fun maxEntries(): Int =
        maxEntriesOverride ?: if (MemoryBudget.isLowRamTier) 1 else 2

    private fun isPrewarmEligible(url: String, filename: String?): Boolean {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return false
        }
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (!allowLoopbackForTest && isLoopbackHost(parsed.host)) {
            return false
        }
        val mime = PlayerMediaSourceFactory.inferMimeType(url = url, filename = filename)
        if (mime == MimeTypes.APPLICATION_M3U8 ||
            mime == MimeTypes.APPLICATION_MPD ||
            mime == MimeTypes.APPLICATION_SS
        ) {
            return false
        }
        return true
    }

    private fun isLoopbackHost(host: String): Boolean {
        val lower = host.lowercase(Locale.US)
        return lower == "localhost" || lower == "127.0.0.1" || lower == "::1" || lower == "[::1]"
    }

    private fun buildKey(normalizedUrl: String, normalizedHeaders: Map<String, String>): String {
        if (normalizedHeaders.isEmpty()) return normalizedUrl
        val headerPart = normalizedHeaders.entries
            .sortedBy { it.key.lowercase(Locale.US) }
            .joinToString("&") { "${it.key.lowercase(Locale.US)}=${it.value}" }
        return "$normalizedUrl|$headerPart"
    }

    private fun pruneExpiredLocked(nowNs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.isExpired(nowNs)) {
                iterator.remove()
                entry.cancel()
            }
        }
    }

    private fun fetchPrefix(entry: PrebufferEntry, headers: Map<String, String>) {
        val maxBytes = entry.maxBytes
        val requestBuilder = Request.Builder()
            .url(entry.normalizedUrl)
            .header("Range", "bytes=0-${maxBytes - 1}")
            .header("Accept-Encoding", "identity")
        headers.forEach { (key, value) ->
            if (!key.equals("Range", ignoreCase = true) && !key.equals("Accept-Encoding", ignoreCase = true)) {
                requestBuilder.header(key, value)
            }
        }
        if (headers.none { it.key.equals("User-Agent", ignoreCase = true) }) {
            requestBuilder.header("User-Agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
        }

        val client = clientProvider(headers)
        val call = client.newCall(requestBuilder.build())
        entry.call = call

        try {
            call.execute().use { response ->
                if (entry.status == Status.CANCELLED) return
                if (response.code != 200 && response.code != 206) {
                    failEntry(entry)
                    return
                }
                val finalUrl = response.request.url.toString()
                val contentType = response.header("Content-Type")
                if (!isSupportedMediaResponse(finalUrl, contentType)) {
                    failEntry(entry)
                    return
                }

                val parsedTotalLength: Long
                val acceptsRanges: Boolean
                if (response.code == 206) {
                    val rangeHeader = response.header("Content-Range")
                    val parsedRange = parseContentRangeStartZero(rangeHeader)
                    if (parsedRange == null) {
                        failEntry(entry)
                        return
                    }
                    parsedTotalLength = parsedRange
                    acceptsRanges = true
                } else {
                    parsedTotalLength = response.header("Content-Length")?.toLongOrNull()
                        ?: C.LENGTH_UNSET.toLong()
                    acceptsRanges = response.header("Accept-Ranges")
                        ?.equals("bytes", ignoreCase = true) == true
                }

                val headersMap = response.headers.toMultimap()
                val allocated = ByteArray(maxBytes)

                synchronized(entry.lock) {
                    if (entry.status == Status.CANCELLED) return
                    entry.resolvedUrl = finalUrl
                    entry.contentType = contentType
                    entry.totalLength = parsedTotalLength
                    entry.acceptsRanges = acceptsRanges
                    entry.responseHeaders = headersMap
                    entry.buffer = allocated
                    entry.status = Status.READY
                    entry.lock.notifyAll()
                }

                val bodyStream = response.body.byteStream()

                var totalRead = 0
                while (totalRead < maxBytes) {
                    if (entry.status == Status.CANCELLED) {
                        call.cancel()
                        return
                    }
                    val toRead = minOf(READ_CHUNK_BYTES, maxBytes - totalRead)
                    val read = bodyStream.read(allocated, totalRead, toRead)
                    if (read == -1) break
                    if (read > 0) {
                        totalRead += read
                        synchronized(entry.lock) {
                            entry.bytesBuffered = totalRead
                            entry.lock.notifyAll()
                        }
                    }
                }

                // If server returned 200 OK for a huge file, abort the remaining body instead of
                // draining gigabytes; for 206 responses we read the exact requested range so closing
                // returns the warm TCP+TLS socket cleanly to the shared connection pool.
                val reachedEof = response.code == 200 &&
                    (parsedTotalLength < 0L || parsedTotalLength > maxBytes.toLong())
                if (reachedEof) {
                    call.cancel()
                }

                synchronized(entry.lock) {
                    if (entry.status != Status.CANCELLED) {
                        if (entry.totalLength == C.LENGTH_UNSET.toLong() && response.code == 200 && totalRead < maxBytes) {
                            entry.totalLength = totalRead.toLong()
                        }
                        entry.status = Status.COMPLETE
                        entry.lock.notifyAll()
                    }
                }
            }
        } catch (error: CancellationException) {
            entry.cancel()
            throw error
        } catch (error: IOException) {
            if (entry.status != Status.CANCELLED) {
                Log.d(TAG, "Prewarm failed for host=${entry.normalizedUrl.toHttpUrlOrNull()?.host}: ${error.message}")
                failEntry(entry)
            }
        } catch (error: Throwable) {
            if (entry.status != Status.CANCELLED) {
                Log.d(TAG, "Prewarm unexpected error: ${error.message}")
                failEntry(entry)
            }
        }
    }

    private fun failEntry(entry: PrebufferEntry) {
        synchronized(entry.lock) {
            if (entry.status != Status.CANCELLED) {
                entry.status = Status.FAILED
                entry.buffer = null
                entry.lock.notifyAll()
            }
        }
        synchronized(entriesLock) {
            if (entries[entry.key] === entry) {
                entries.remove(entry.key)
            }
        }
    }

    private fun isSupportedMediaResponse(finalUrl: String, contentType: String?): Boolean {
        val inferredFromUrl = PlayerMediaSourceFactory.inferMimeType(url = finalUrl, filename = null)
        if (inferredFromUrl == MimeTypes.APPLICATION_M3U8 ||
            inferredFromUrl == MimeTypes.APPLICATION_MPD ||
            inferredFromUrl == MimeTypes.APPLICATION_SS
        ) {
            return false
        }
        val normalizedType = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase(Locale.US)
            ?.takeIf { it.isNotBlank() }
            ?: return true
        val mime = PlayerMediaSourceFactory.normalizeMimeType(normalizedType)
        if (mime == MimeTypes.APPLICATION_M3U8 ||
            mime == MimeTypes.APPLICATION_MPD ||
            mime == MimeTypes.APPLICATION_SS
        ) {
            return false
        }
        if (normalizedType.startsWith("text/") ||
            normalizedType == "application/json" ||
            normalizedType == "application/xml" ||
            normalizedType == "application/xhtml+xml"
        ) {
            return false
        }
        return true
    }

    /**
     * Parses a `Content-Range` header starting at byte 0 (e.g. `bytes 0-123/456` or an open-ended
     * total length). Returns total length (or [C.LENGTH_UNSET] for `*`), or `null` if range does
     * not start at 0.
     */
    internal fun parseContentRangeStartZero(header: String?): Long? {
        val raw = header?.trim() ?: return null
        if (!raw.startsWith("bytes ", ignoreCase = true)) return null
        val spec = raw.substring(6).trim()
        val slash = spec.indexOf('/')
        if (slash <= 0) return null
        val rangePart = spec.substring(0, slash).trim()
        val totalPart = spec.substring(slash + 1).trim()
        if (!rangePart.startsWith("0-")) return null
        return if (totalPart == "*") {
            C.LENGTH_UNSET.toLong()
        } else {
            totalPart.toLongOrNull()?.takeIf { it >= 0L }
        }
    }
}
