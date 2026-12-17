package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(UnstableApi::class)
class StartupStreamPrebufferTest {

    private lateinit var server: MockWebServer
    private lateinit var httpClient: OkHttpClient

    @Before
    fun setUp() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val raw = firstArg<String>()
            val mock = io.mockk.mockk<Uri>(relaxed = true)
            every { mock.toString() } returns raw
            mock
        }
        StartupStreamPrebuffer.resetForTesting()
        httpClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        StartupStreamPrebuffer.clientProvider = { httpClient }
        StartupStreamPrebuffer.allowLoopbackForTest = true
        StartupStreamPrebuffer.maxBytesOverride = 4096
        StartupStreamPrebuffer.maxEntriesOverride = 2

        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        StartupStreamPrebuffer.resetForTesting()
        server.shutdown()
        unmockkStatic(Uri::class)
    }

    private fun testPayload(size: Int): ByteArray =
        ByteArray(size) { index -> ((index * 31 + 7) and 0xFF).toByte() }

    private fun readAll(dataSource: DataSource, spec: DataSpec): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        dataSource.open(spec)
        try {
            val buf = ByteArray(1024)
            while (true) {
                val read = dataSource.read(buf, 0, buf.size)
                if (read == C.RESULT_END_OF_INPUT) break
                if (read > 0) out.write(buf, 0, read)
            }
        } finally {
            dataSource.close()
        }
        return out.toByteArray()
    }

    @Test
    fun prebuffersPrefixFollowsRedirectAndContinuesSeamlesslyFromResolvedUrl() {
        val payload = testPayload(10_000)
        val redirectHits = AtomicInteger(0)
        val cdnHits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/addon/redirect" -> {
                        redirectHits.incrementAndGet()
                        MockResponse()
                            .setResponseCode(302)
                            .setHeader("Location", server.url("/cdn/movie.mkv").toString())
                    }
                    "/cdn/movie.mkv" -> {
                        cdnHits.incrementAndGet()
                        val range = request.getHeader("Range") ?: "bytes=0-${payload.size - 1}"
                        val bounds = range.removePrefix("bytes=").split("-")
                        val start = bounds[0].toInt()
                        val end = bounds.getOrNull(1)?.takeIf { it.isNotBlank() }?.toInt()
                            ?.coerceAtMost(payload.size - 1)
                            ?: (payload.size - 1)
                        val slice = payload.copyOfRange(start, end + 1)
                        MockResponse()
                            .setResponseCode(206)
                            .setHeader("Content-Type", "video/x-matroska")
                            .setHeader("Content-Range", "bytes $start-$end/${payload.size}")
                            .setHeader("Content-Length", slice.size.toString())
                            .setBody(Buffer().write(slice))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val addonUrl = server.url("/addon/redirect").toString()
        StartupStreamPrebuffer.prewarm(addonUrl)

        val entry = StartupStreamPrebuffer.findEntry(addonUrl)
        assertNotNull(entry)
        assertTrue(entry!!.awaitHeaders(3_000))
        val deadline = System.currentTimeMillis() + 3_000
        while (entry.status != StartupStreamPrebuffer.Status.COMPLETE && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(StartupStreamPrebuffer.Status.COMPLETE, entry.status)
        assertEquals(4096, entry.bytesBuffered)
        assertEquals(payload.size.toLong(), entry.totalLength)
        assertEquals(server.url("/cdn/movie.mkv").toString(), StartupStreamPrebuffer.resolvedUrlFor(addonUrl))

        val upstreamFactory = OkHttpDataSource.Factory(httpClient)
        val ds = StartupPrebufferDataSource(upstreamFactory.createDataSource())

        // 1. Read the full file sequentially: first 4096 bytes come from RAM, remaining 5904 bytes
        // continue directly from the already-open live prewarm HTTP stream with ZERO second HTTP
        // request to either /addon/redirect or /cdn/movie.mkv!
        val fullRead = readAll(ds, DataSpec(Uri.parse(addonUrl)))
        assertArrayEquals(payload, fullRead)
        assertEquals(1, redirectHits.get())
        assertEquals(1, cdnHits.get()) // Single continuous HTTP stream from byte 0 to EOF!

        // 2. Simulate MKV Cues seek to end of file, then seek back to offset 100 (RAM hit!).
        val tailRead = readAll(ds, DataSpec.Builder().setUri(Uri.parse(addonUrl)).setPosition(8000).setLength(2000).build())
        assertArrayEquals(payload.copyOfRange(8000, 10000), tailRead)
        assertEquals(1, redirectHits.get())
        assertEquals(2, cdnHits.get())

        val ramReRead = readAll(ds, DataSpec.Builder().setUri(Uri.parse(addonUrl)).setPosition(100).setLength(500).build())
        assertArrayEquals(payload.copyOfRange(100, 600), ramReRead)
        assertEquals(1, redirectHits.get())
        assertEquals(2, cdnHits.get()) // Zero additional HTTP calls for RAM re-read!
    }

    @Test
    fun rejectsHtmlErrorPagesAndHlsManifests() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.path) {
                "/html" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody("<html>rate limited</html>")
                "/playlist.m3u8" -> MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .setBody("#EXTM3U")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val htmlUrl = server.url("/html").toString()
        StartupStreamPrebuffer.prewarm(htmlUrl)
        Thread.sleep(200)
        assertNull(StartupStreamPrebuffer.findEntry(htmlUrl))
        assertNull(StartupStreamPrebuffer.resolvedUrlFor(htmlUrl))

        // .m3u8 URL is skipped before any network request is made
        val hlsUrl = server.url("/playlist.m3u8").toString()
        StartupStreamPrebuffer.prewarm(hlsUrl)
        assertNull(StartupStreamPrebuffer.findEntry(hlsUrl))
    }

    @Test
    fun fallsBackToOriginalUrlIfResolvedUrlReturns403() {
        val payload = testPayload(6_000)
        val cdnAttempt = AtomicInteger(0)
        val originalRetryHits = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/addon/one-shot" -> {
                        val range = request.getHeader("Range") ?: "bytes=0-4095"
                        if (range.startsWith("bytes=0-")) {
                            MockResponse()
                                .setResponseCode(302)
                                .setHeader("Location", server.url("/cdn/expired").toString())
                        } else {
                            originalRetryHits.incrementAndGet()
                            val start = range.removePrefix("bytes=").substringBefore("-").toInt()
                            val slice = payload.copyOfRange(start, payload.size)
                            MockResponse()
                                .setResponseCode(206)
                                .setHeader("Content-Type", "video/mp4")
                                .setHeader("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                                .setHeader("Content-Length", slice.size.toString())
                                .setBody(Buffer().write(slice))
                        }
                    }
                    "/cdn/expired" -> {
                        if (cdnAttempt.getAndIncrement() == 0) {
                            val slice = payload.copyOfRange(0, 4096)
                            MockResponse()
                                .setResponseCode(206)
                                .setHeader("Content-Type", "video/mp4")
                                .setHeader("Content-Range", "bytes 0-4095/${payload.size}")
                                .setHeader("Content-Length", slice.size.toString())
                                .setBody(Buffer().write(slice))
                        } else {
                            MockResponse().setResponseCode(403)
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val url = server.url("/addon/one-shot").toString()
        StartupStreamPrebuffer.prewarm(url)
        val entry = StartupStreamPrebuffer.findEntry(url)!!
        assertTrue(entry.awaitHeaders(3_000))
        val deadline = System.currentTimeMillis() + 3_000
        while (entry.status != StartupStreamPrebuffer.Status.COMPLETE && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }

        val ds = StartupPrebufferDataSource(OkHttpDataSource.Factory(httpClient).createDataSource())
        val read = readAll(ds, DataSpec(Uri.parse(url)))
        assertArrayEquals(payload, read)
        assertEquals(1, originalRetryHits.get())
        // Expired resolved URL should be invalidated so subsequent seeks go directly to original URL.
        assertNull(entry.resolvedUrl)
        val secondSeek = readAll(
            ds,
            DataSpec.Builder().setUri(Uri.parse(url)).setPosition(5000).setLength(1000).build()
        )
        assertArrayEquals(payload.copyOfRange(5000, 6000), secondSeek)
        assertEquals(2, originalRetryHits.get())
        assertEquals(2, cdnAttempt.get()) // 1 initial prewarm + 1 expired 403; NOT hit again on second seek.
    }

    @Test
    fun closesUpstreamAfterInterruptedOpenPreventingDefaultDataSourceIllegalState() {
        val closeCount = AtomicInteger(0)
        val openCount = AtomicInteger(0)
        val payload = testPayload(256)

        // Mimics Media3 DefaultDataSource: stores internal dataSource before delegating to HTTP
        // and asserts dataSource == null on the next open().
        val strictUpstream = object : DataSource {
            private var internalOpen = false
            private var pos = 0

            override fun addTransferListener(transferListener: androidx.media3.datasource.TransferListener) = Unit

            override fun open(dataSpec: DataSpec): Long {
                check(!internalOpen) { "Upstream must be closed before reopening (DefaultDataSource invariant)" }
                internalOpen = true
                val attempt = openCount.incrementAndGet()
                if (attempt == 1) {
                    throw java.io.InterruptedIOException("Simulated seek cancellation during open")
                }
                pos = dataSpec.position.toInt()
                return (payload.size - pos).toLong()
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (pos >= payload.size) return C.RESULT_END_OF_INPUT
                val n = minOf(length, payload.size - pos)
                System.arraycopy(payload, pos, buffer, offset, n)
                pos += n
                return n
            }

            override fun getUri(): Uri? = null

            override fun close() {
                if (internalOpen) {
                    internalOpen = false
                    closeCount.incrementAndGet()
                }
            }
        }

        val ds = StartupPrebufferDataSource(strictUpstream)
        val spec = DataSpec(Uri.parse("https://example.com/movie.mkv"))

        var threwInterrupted = false
        try {
            ds.open(spec)
        } catch (_: java.io.InterruptedIOException) {
            threwInterrupted = true
        } finally {
            ds.close()
        }

        assertTrue(threwInterrupted)
        assertEquals(1, closeCount.get())

        // Reopening on the next seek must succeed cleanly without IllegalStateException.
        val read = readAll(ds, spec)
        assertArrayEquals(payload, read)
        assertEquals(2, openCount.get())
        assertEquals(2, closeCount.get())
    }

    @Test
    fun parseContentRangeHandlesValidAndInvalidHeaders() {
        assertEquals(123456L, StartupStreamPrebuffer.parseContentRangeStartZero("bytes 0-4095/123456"))
        assertEquals(C.LENGTH_UNSET.toLong(), StartupStreamPrebuffer.parseContentRangeStartZero("bytes 0-4095/*"))
        assertNull(StartupStreamPrebuffer.parseContentRangeStartZero("bytes 100-4095/123456"))
        assertNull(StartupStreamPrebuffer.parseContentRangeStartZero("invalid"))
        assertNull(StartupStreamPrebuffer.parseContentRangeStartZero(null))
    }
}
