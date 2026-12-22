package com.nuvio.tv.core.player

import com.nuvio.tv.ui.screens.player.PlayerMediaSourceFactory
import com.nuvio.tv.ui.screens.player.PlayerPlaybackNetworking
import com.nuvio.tv.ui.screens.player.StartupStreamPrebuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InputStream

/**
 * Calculates the OpenSubtitles file hash for a video stream.
 * Algorithm: hash = fileSize + sum of first 64KB longs + sum of last 64KB longs (little-endian)
 * https://trac.opensubtitles.org/projects/opensubtitles/wiki/HashSourceCodes
 */
object OpenSubtitlesHasher {

    private const val CHUNK_SIZE = 65536L // 64 KB
    private const val LONG_SIZE = 8

    data class Result(val hash: String, val fileSize: Long)

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    suspend fun compute(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient = PlayerPlaybackNetworking.createHttpClient(headers),
        knownFileSize: Long? = null
    ): Result? = withContext(Dispatchers.IO) {
        try {
            // The player has often already received the size and opening 64 KiB.
            // Reuse only a matching range-capable response, without delaying playback.
            val opening = StartupStreamPrebuffer.findEntry(url, headers)?.takeIf {
                it.acceptsRanges && it.totalLength > 0L &&
                    (knownFileSize == null || knownFileSize <= 0L || knownFileSize == it.totalLength)
            }
            val fileSize = opening?.totalLength ?: getContentLength(url, headers, client, knownFileSize)
                ?: return@withContext null
            if (fileSize < CHUNK_SIZE * 2) return@withContext null

            var hash = fileSize
            hash += opening?.copyPrefixIfReady(CHUNK_SIZE.toInt())?.let { chunkSum(it, it.size) }
                ?: readChunkSum(url, headers, offset = 0, length = CHUNK_SIZE, client = client)
            hash += readChunkSum(url, headers, offset = fileSize - CHUNK_SIZE, length = CHUNK_SIZE, client = client)

            Result(
                hash = "%016x".format(hash),
                fileSize = fileSize
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun getContentLength(
        url: String,
        headers: Map<String, String>,
        client: OkHttpClient,
        knownFileSize: Long?
    ): Long? {
        // Query the static probeInfoCache in PlayerMediaSourceFactory to bypass connection if possible
        try {
            val cacheInfo = PlayerMediaSourceFactory.getProbeInfo(url, headers)
            if (cacheInfo != null) {
                // If the stream doesn't accept range requests, we cannot calculate OpenSubtitles hash (which requires reading the end of the file).
                // Abort early to avoid throwing exceptions and wasting network calls.
                if (!cacheInfo.acceptsRanges) {
                    return null
                }
                if (cacheInfo.contentLength > 0L) {
                    return cacheInfo.contentLength
                }
            }
        } catch (_: Exception) {
            // Fallback to active network request if package/class is unresolved in tests or background scenarios
        }

        if (knownFileSize != null && knownFileSize > 0L) {
            return knownFileSize
        }

        val requestBuilder = Request.Builder()
            .url(url)
            .head()
        headers.forEach { (k, v) ->
            if (!k.equals("Range", ignoreCase = true)) {
                requestBuilder.header(k, v)
            }
        }
        if (headers.none { it.key.equals("User-Agent", ignoreCase = true) }) {
            requestBuilder.header("User-Agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
        }

        return try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return null
                val lenStr = response.header("Content-Length")
                val len = lenStr?.toLongOrNull() ?: response.body?.contentLength()
                if (len == null || len <= 0L) return null
                val acceptRanges = response.header("Accept-Ranges")
                val acceptsRanges = acceptRanges == null || !acceptRanges.equals("none", ignoreCase = true)
                runCatching {
                    PlayerMediaSourceFactory.cacheProbeInfo(url, headers, len, acceptsRanges)
                }
                if (!acceptsRanges) return null
                len
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readChunkSum(
        url: String,
        headers: Map<String, String>,
        offset: Long,
        length: Long,
        client: OkHttpClient
    ): Long {
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Range", "bytes=$offset-${offset + length - 1}")
        headers.forEach { (k, v) ->
            if (!k.equals("Range", ignoreCase = true)) {
                requestBuilder.header(k, v)
            }
        }
        if (headers.none { it.key.equals("User-Agent", ignoreCase = true) }) {
            requestBuilder.header("User-Agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
        }

        val request = requestBuilder.build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) return 0L
            val stream: InputStream = response.body?.byteStream() ?: return 0L
            val targetBytes = length.toInt()
            val buf = ByteArray(targetBytes)
            var totalRead = 0
            while (totalRead < targetBytes) {
                val n = stream.read(buf, totalRead, targetBytes - totalRead)
                if (n < 0) break
                totalRead += n
            }
            return chunkSum(buf, totalRead)
        }
    }

    private fun chunkSum(bytes: ByteArray, length: Int): Long {
        var sum = 0L
        for (i in 0 until length / LONG_SIZE) {
            sum += bytes.toLongLE(i * LONG_SIZE)
        }
        return sum
    }

    private fun ByteArray.toLongLE(offset: Int = 0): Long {
        var v = 0L
        for (i in 0 until LONG_SIZE) {
            v = v or ((this[offset + i].toLong() and 0xFF) shl (i * 8))
        }
        return v
    }
}
