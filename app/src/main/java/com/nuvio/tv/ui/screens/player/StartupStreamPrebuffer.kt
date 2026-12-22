package com.nuvio.tv.ui.screens.player

import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.data.local.PlayerSettings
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
import java.io.InterruptedIOException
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
    private const val LIVE_STREAM_IDLE_TIMEOUT_MS = 15_000L

    internal class LiveStreamHandle(
        private val call: Call,
        private val response: okhttp3.Response,
        val stream: java.io.InputStream,
        val startOffset: Long
    ) {
        private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

        fun close(reachedEof: Boolean) {
            if (!closed.compareAndSet(false, true)) return
            if (!reachedEof) {
                runCatching { call.cancel() }
            }
            runCatching { response.close() }
        }
    }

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
        @Volatile var liveStream: LiveStreamHandle? = null
        @Volatile var liveStreamExpiryJob: Job? = null

        fun isExpired(nowNs: Long = System.nanoTime()): Boolean {
            val ttl = ttlNsOverride ?: ENTRY_TTL_NS
            return nowNs - createdAtNs > ttl
        }

        // Once the player opens this URL with matching headers, the prebuffer is
        // its connection. Respect the HTTP client's timeouts instead of issuing
        // a second GET just as the first response is about to arrive.
        fun awaitHeaders(timeoutMs: Long? = null): Boolean {
            val deadlineNs = timeoutMs?.let { System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(it) }
            synchronized(lock) {
                while (status == Status.LOADING) {
                    val remainingNs = deadlineNs?.let { it - System.nanoTime() }
                    if (remainingNs != null && remainingNs <= 0L) return false
                    waitForUpdate(remainingNs)
                }
                return status == Status.READY || status == Status.COMPLETE
            }
        }

        // Media3 interrupts its reader on seek or release. A cancelled read must
        // never look like the end of the prefix and trigger an upstream request.
        private fun waitForUpdate(timeoutNs: Long? = null) {
            try {
                if (timeoutNs == null) lock.wait() else TimeUnit.NANOSECONDS.timedWait(lock, timeoutNs)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Playback load interrupted").apply { initCause(interrupted) }
            }
        }

        /** Background consumers must never wait for the player or claim its live stream. */
        fun copyPrefixIfReady(length: Int): ByteArray? = synchronized(lock) {
            if (bytesBuffered >= length && (status == Status.READY || status == Status.COMPLETE)) {
                buffer?.copyOf(length)
            } else null
        }

        fun readAt(position: Long, dest: ByteArray, offset: Int, length: Int): Int {
            if (position < 0L || position >= maxBytes) return EXCEEDED_PREFIX
            val posInt = position.toInt()
            synchronized(lock) {
                while (posInt >= bytesBuffered) {
                    when (status) {
                        Status.LOADING, Status.READY -> waitForUpdate()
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
                        Status.LOADING, Status.READY -> waitForUpdate()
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

        fun claimLiveStream(expectedOffset: Long): LiveStreamHandle? {
            val handle = synchronized(lock) {
                val current = liveStream ?: return null
                if (current.startOffset != expectedOffset) return null
                liveStream = null
                current
            }
            liveStreamExpiryJob?.cancel()
            liveStreamExpiryJob = null
            return handle
        }

        fun releaseIdleLiveStream() {
            val handle = synchronized(lock) {
                val current = liveStream
                liveStream = null
                current
            }
            liveStreamExpiryJob?.cancel()
            liveStreamExpiryJob = null
            handle?.close(reachedEof = false)
        }

        fun invalidateResolvedUrl() {
            synchronized(lock) {
                resolvedUrl = null
            }
        }

        fun cancel() {
            val handle: LiveStreamHandle?
            val shouldCancelCall: Boolean
            synchronized(lock) {
                handle = liveStream
                liveStream = null
                if (status == Status.COMPLETE || status == Status.FAILED || status == Status.CANCELLED) {
                    shouldCancelCall = false
                } else {
                    status = Status.CANCELLED
                    buffer = null
                    shouldCancelCall = true
                    lock.notifyAll()
                }
            }
            liveStreamExpiryJob?.cancel()
            liveStreamExpiryJob = null
            handle?.close(reachedEof = false)
            if (shouldCancelCall) {
                runCatching { call?.cancel() }
                job?.cancel()
            }
        }
    }

    /** A manual choice can skip the audio picker entirely. Open the progressive request
     * while ExoPlayer is being built, preserving user-selected caching and range loaders. */
    fun prewarmDirectStart(
        url: String,
        headers: Map<String, String>,
        filename: String?,
        mimeType: String?,
        settings: PlayerSettings
    ) {
        if (settings.internalPlayerEngine != InternalPlayerEngine.EXOPLAYER ||
            settings.vodCacheEnabled || settings.useParallelConnections ||
            mimeType?.startsWith("video/") != true
        ) return
        prewarm(url, headers, filename)
    }

    fun prewarm(
        url: String?,
        headers: Map<String, String> = emptyMap(),
        filename: String? = null
    ) {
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

    private fun createCall(entry: PrebufferEntry, headers: Map<String, String>): Call {
        val requestBuilder = Request.Builder()
            .url(entry.normalizedUrl)
            // Open-ended range lets StartupPrebufferDataSource take ownership of this exact live
            // HTTP stream past the RAM prefix with zero second HTTP request / TTFB stall.
            .header("Range", "bytes=0-")
            .header("Accept-Encoding", "identity")
        headers.forEach { (key, value) ->
            if (!key.equals("Range", ignoreCase = true) && !key.equals("Accept-Encoding", ignoreCase = true)) {
                requestBuilder.header(key, value)
            }
        }
        if (headers.none { it.key.equals("User-Agent", ignoreCase = true) }) {
            requestBuilder.header("User-Agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
        }

        return clientProvider(headers).newCall(requestBuilder.build())
    }

    private fun fetchPrefix(entry: PrebufferEntry, headers: Map<String, String>) {
        val maxBytes = entry.maxBytes
        var response: okhttp3.Response? = null
        var transferredLiveStream = false
        try {
            // Invalid provider headers can fail during request creation, before execute().
            val call = createCall(entry, headers)
            entry.call = call
            if (entry.status == Status.CANCELLED) return
            response = call.execute()
            val resp = response
            if (entry.status == Status.CANCELLED) return
            if (resp.code != 200 && resp.code != 206) {
                failEntry(entry)
                return
            }
            val finalUrl = resp.request.url.toString()
            val contentType = resp.header("Content-Type")
            if (!isSupportedMediaResponse(finalUrl, contentType)) {
                failEntry(entry)
                return
            }

            val parsedTotalLength: Long
            val acceptsRanges: Boolean
            if (resp.code == 206) {
                val rangeHeader = resp.header("Content-Range")
                val parsedRange = parseContentRangeStartZero(rangeHeader)
                if (parsedRange == null) {
                    failEntry(entry)
                    return
                }
                parsedTotalLength = parsedRange
                acceptsRanges = true
            } else {
                parsedTotalLength = resp.header("Content-Length")?.toLongOrNull()
                    ?: C.LENGTH_UNSET.toLong()
                acceptsRanges = resp.header("Accept-Ranges")
                    ?.equals("bytes", ignoreCase = true) == true
            }

            val headersMap = resp.headers.toMultimap()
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

            val bodyStream = resp.body.byteStream()

            var totalRead = 0
            var hitEof = false
            while (totalRead < maxBytes) {
                if (entry.status == Status.CANCELLED) {
                    call.cancel()
                    return
                }
                val toRead = minOf(READ_CHUNK_BYTES, maxBytes - totalRead)
                val read = bodyStream.read(allocated, totalRead, toRead)
                if (read == -1) {
                    hitEof = true
                    break
                }
                if (read > 0) {
                    totalRead += read
                    // A reader crossing the prefix must be able to claim the open response.
                    // Publish the last bytes together with liveStream below.
                    if (totalRead < maxBytes) {
                        synchronized(entry.lock) {
                            entry.bytesBuffered = totalRead
                            entry.lock.notifyAll()
                        }
                    }
                }
            }

            val hasMoreData = !hitEof &&
                (parsedTotalLength == C.LENGTH_UNSET.toLong() || parsedTotalLength > totalRead.toLong())

            var parkedHandle: LiveStreamHandle? = null
            synchronized(entry.lock) {
                if (entry.status != Status.CANCELLED) {
                    if (entry.totalLength == C.LENGTH_UNSET.toLong() && hitEof) {
                        entry.totalLength = totalRead.toLong()
                    }
                    if (hasMoreData) {
                        parkedHandle = LiveStreamHandle(
                            call = call,
                            response = resp,
                            stream = bodyStream,
                            startOffset = totalRead.toLong()
                        )
                        entry.liveStream = parkedHandle
                        transferredLiveStream = true
                    }
                    entry.bytesBuffered = totalRead
                    entry.status = Status.COMPLETE
                    entry.lock.notifyAll()
                }
            }

            if (parkedHandle != null) {
                val handleToExpire = parkedHandle
                entry.liveStreamExpiryJob = scope.launch {
                    kotlinx.coroutines.delay(LIVE_STREAM_IDLE_TIMEOUT_MS)
                    val expired = synchronized(entry.lock) {
                        if (entry.liveStream === handleToExpire) {
                            entry.liveStream = null
                            true
                        } else {
                            false
                        }
                    }
                    if (expired) {
                        handleToExpire?.close(reachedEof = false)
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
        } finally {
            if (!transferredLiveStream) {
                if (response != null) {
                    runCatching { entry.call?.cancel() }
                    runCatching { response.close() }
                }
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
