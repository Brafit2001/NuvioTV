package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.ByteBufferDataReader
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.nuvio.tv.core.util.findCause
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Progressive [DataSource] wrapper that serves the opening prefix directly from
 * [StartupStreamPrebuffer] (or streams live from an in-flight prewarm) and seamlessly hands off
 * to [upstream] using the already-resolved redirect URL on the warm connection pool whenever
 * playback reads past the prebuffered prefix or seeks elsewhere in the file.
 *
 * When no prebuffer entry exists for the requested URI, this class is a zero-overhead passthrough.
 */
@OptIn(UnstableApi::class)
internal class StartupPrebufferDataSource(
    private val upstream: DataSource,
    private val requestHeaders: Map<String, String> = emptyMap()
) : DataSource, ByteBufferDataReader {

    private var activeEntry: StartupStreamPrebuffer.PrebufferEntry? = null
    private var upstreamOpenAttempted: Boolean = false
    private var upstreamActuallyOpened: Boolean = false
    private var openedSpec: DataSpec? = null
    private var resolvedUriForSession: Uri? = null
    private var currentPosition: Long = 0L
    private var bytesRemaining: Long = C.LENGTH_UNSET.toLong()

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (upstreamOpenAttempted) {
            upstreamOpenAttempted = false
            upstreamActuallyOpened = false
            runCatching { upstream.close() }
        }
        activeEntry = null
        openedSpec = dataSpec
        resolvedUriForSession = null
        currentPosition = dataSpec.position
        bytesRemaining = dataSpec.length

        val entry = StartupStreamPrebuffer.findEntry(dataSpec.uri.toString(), requestHeaders)
        if (entry != null) {
            if (dataSpec.position < entry.maxBytes) {
                val headersReady = entry.awaitHeaders(HEADER_WAIT_TIMEOUT_MS)
                if (!headersReady && entry.status == StartupStreamPrebuffer.Status.LOADING) {
                    // Cancel stalled background prewarm so it does not compete with upstream.
                    entry.cancel()
                }
                if (headersReady) {
                    val canServeFromPrefix = entry.status == StartupStreamPrebuffer.Status.READY ||
                        (entry.status == StartupStreamPrebuffer.Status.COMPLETE &&
                            (dataSpec.position < entry.bytesBuffered ||
                                (entry.totalLength >= 0L && dataSpec.position >= entry.totalLength)))
                    if (canServeFromPrefix) {
                        activeEntry = entry
                        resolvedUriForSession = entry.resolvedUrl?.let(Uri::parse) ?: dataSpec.uri
                        val lengthToReturn = when {
                            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
                            entry.totalLength != C.LENGTH_UNSET.toLong() ->
                                (entry.totalLength - dataSpec.position).coerceAtLeast(0L)
                            else -> C.LENGTH_UNSET.toLong()
                        }
                        bytesRemaining = lengthToReturn
                        return lengthToReturn
                    }
                }
            }
            val resolved = entry.resolvedUrl?.takeIf {
                entry.status == StartupStreamPrebuffer.Status.READY ||
                    entry.status == StartupStreamPrebuffer.Status.COMPLETE
            }
            return openUpstream(dataSpec, entry, resolved)
        }

        return openUpstream(dataSpec, entry = null, resolvedUrl = null)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val maxToRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }

        if (upstreamActuallyOpened) {
            val read = upstream.read(buffer, offset, maxToRead)
            if (read > 0) {
                currentPosition += read
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining -= read
                }
            }
            return read
        }

        val entry = activeEntry ?: return C.RESULT_END_OF_INPUT
        val read = entry.readAt(currentPosition, buffer, offset, maxToRead)
        if (read > 0) {
            currentPosition += read
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                bytesRemaining -= read
            }
            return read
        }
        if (read == C.RESULT_END_OF_INPUT) {
            bytesRemaining = 0L
            return C.RESULT_END_OF_INPUT
        }

        // Crossed the prebuffered prefix boundary (or prewarm failed mid-stream): seamlessly
        // continue from upstream at currentPosition using the resolved CDN URL.
        transitionToUpstream(entry)
        val upstreamRead = upstream.read(buffer, offset, maxToRead)
        if (upstreamRead > 0) {
            currentPosition += upstreamRead
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                bytesRemaining -= upstreamRead
            }
        }
        return upstreamRead
    }

    override fun supportsByteBufferRead(): Boolean =
        upstream is ByteBufferDataReader && upstream.supportsByteBufferRead()

    override fun read(buffer: ByteBuffer, length: Int): Int {
        if (length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT

        val maxToRead = if (bytesRemaining == C.LENGTH_UNSET.toLong()) {
            length
        } else {
            minOf(length.toLong(), bytesRemaining).toInt()
        }

        if (upstreamActuallyOpened) {
            val read = (upstream as ByteBufferDataReader).read(buffer, maxToRead)
            if (read > 0) {
                currentPosition += read
                if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                    bytesRemaining -= read
                }
            }
            return read
        }

        val entry = activeEntry ?: return C.RESULT_END_OF_INPUT
        val read = entry.readIntoByteBuffer(currentPosition, buffer, maxToRead)
        if (read > 0) {
            currentPosition += read
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                bytesRemaining -= read
            }
            return read
        }
        if (read == C.RESULT_END_OF_INPUT) {
            bytesRemaining = 0L
            return C.RESULT_END_OF_INPUT
        }

        transitionToUpstream(entry)
        val upstreamRead = (upstream as ByteBufferDataReader).read(buffer, maxToRead)
        if (upstreamRead > 0) {
            currentPosition += upstreamRead
            if (bytesRemaining != C.LENGTH_UNSET.toLong()) {
                bytesRemaining -= upstreamRead
            }
        }
        return upstreamRead
    }

    override fun getUri(): Uri? = if (upstreamActuallyOpened) {
        upstream.uri
    } else {
        resolvedUriForSession ?: openedSpec?.uri
    }

    override fun getResponseHeaders(): Map<String, List<String>> = if (upstreamActuallyOpened) {
        upstream.responseHeaders
    } else {
        activeEntry?.responseHeaders.orEmpty()
    }

    override fun close() {
        activeEntry = null
        openedSpec = null
        resolvedUriForSession = null
        if (upstreamOpenAttempted) {
            upstreamOpenAttempted = false
            upstreamActuallyOpened = false
            upstream.close()
        }
    }

    private fun transitionToUpstream(entry: StartupStreamPrebuffer.PrebufferEntry) {
        val base = openedSpec ?: throw IOException("StartupPrebufferDataSource not opened")
        val continuation = base.buildUpon()
            .setPosition(currentPosition)
            .setLength(bytesRemaining)
            .build()
        activeEntry = null
        openUpstream(continuation, entry, entry.resolvedUrl)
    }

    private fun openUpstream(
        dataSpec: DataSpec,
        entry: StartupStreamPrebuffer.PrebufferEntry?,
        resolvedUrl: String?
    ): Long {
        val targetSpec = if (!resolvedUrl.isNullOrBlank() && resolvedUrl != dataSpec.uri.toString()) {
            dataSpec.withUri(Uri.parse(resolvedUrl))
        } else {
            dataSpec
        }
        if (upstreamOpenAttempted) {
            upstreamOpenAttempted = false
            upstreamActuallyOpened = false
            runCatching { upstream.close() }
        }
        // Mark BEFORE calling upstream.open() so close() always cleans up DefaultDataSource's
        // internal dataSource reference even when open() throws (e.g. InterruptedIOException on seek).
        upstreamOpenAttempted = true
        val length = try {
            upstream.open(targetSpec)
        } catch (error: IOException) {
            val statusCode = error.findCause<HttpDataSource.InvalidResponseCodeException>()?.responseCode
            val canFallbackToOriginal = targetSpec !== dataSpec &&
                statusCode in RETRY_ORIGINAL_URL_HTTP_CODES
            if (canFallbackToOriginal) {
                entry?.invalidateResolvedUrl()
                runCatching { upstream.close() }
                upstreamOpenAttempted = true
                upstream.open(dataSpec)
            } else {
                throw error
            }
        }
        upstreamActuallyOpened = true
        return length
    }

    class Factory(
        private val upstreamFactory: DataSource.Factory,
        private val requestHeaders: Map<String, String> = emptyMap()
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            StartupPrebufferDataSource(upstreamFactory.createDataSource(), requestHeaders)
    }

    companion object {
        private const val HEADER_WAIT_TIMEOUT_MS = 1_500L
        private val RETRY_ORIGINAL_URL_HTTP_CODES = setOf(401, 403, 404, 410)
    }
}
