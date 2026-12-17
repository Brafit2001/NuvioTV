package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

data class CachedStreamLink(
    val url: String,
    val streamName: String,
    val headers: Map<String, String>,
    val cachedAtMs: Long,
    val filename: String? = null,
    val videoHash: String? = null,
    val videoSize: Long? = null,
    val infoHash: String? = null,
    val fileIdx: Int? = null,
    val sources: List<String>? = null,
    val bingeGroup: String? = null,
    val contentLanguage: String? = null,
    val year: String? = null,
    val audioDelayMs: Int? = null,
    val audioDelayLanguage: String? = null,
    val addonName: String? = null,
    val addonLogo: String? = null,
    val streamDescription: String? = null
)

@Singleton
class StreamLinkCacheDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        private const val FEATURE = "stream_link_cache"
        private const val KEY_PREFIX = "stream_link_"
        private const val MAX_CACHED_ENTRIES = 100
        private const val MAX_ENTRY_AGE_MS = 168L * 60L * 60L * 1000L // 7 days (matches max configurable cache hours)
    }

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    /**
     * Persists a link off the navigation critical path on a singleton IO scope so leaving
     * StreamScreen (which cancels viewModelScope) cannot drop the write.
     */
    fun saveInBackground(
        contentKey: String,
        url: String,
        streamName: String,
        headers: Map<String, String>?,
        filename: String? = null,
        videoHash: String? = null,
        videoSize: Long? = null,
        infoHash: String? = null,
        fileIdx: Int? = null,
        sources: List<String>? = null,
        bingeGroup: String? = null,
        contentLanguage: String? = null,
        year: String? = null,
        audioDelayMs: Int? = null,
        audioDelayLanguage: String? = null,
        addonName: String? = null,
        addonLogo: String? = null,
        streamDescription: String? = null
    ) {
        val profileId = profileManager.activeProfileId.value
        backgroundScope.launch {
            runCatching {
                saveForProfile(
                    profileId = profileId,
                    contentKey = contentKey,
                    url = url,
                    streamName = streamName,
                    headers = headers,
                    filename = filename,
                    videoHash = videoHash,
                    videoSize = videoSize,
                    infoHash = infoHash,
                    fileIdx = fileIdx,
                    sources = sources,
                    bingeGroup = bingeGroup,
                    contentLanguage = contentLanguage,
                    year = year,
                    audioDelayMs = audioDelayMs,
                    audioDelayLanguage = audioDelayLanguage,
                    addonName = addonName,
                    addonLogo = addonLogo,
                    streamDescription = streamDescription
                )
            }
        }
    }

    suspend fun save(
        contentKey: String,
        url: String,
        streamName: String,
        headers: Map<String, String>?,
        filename: String? = null,
        videoHash: String? = null,
        videoSize: Long? = null,
        infoHash: String? = null,
        fileIdx: Int? = null,
        sources: List<String>? = null,
        bingeGroup: String? = null,
        contentLanguage: String? = null,
        year: String? = null,
        audioDelayMs: Int? = null,
        audioDelayLanguage: String? = null,
        addonName: String? = null,
        addonLogo: String? = null,
        streamDescription: String? = null
    ) = saveForProfile(
        profileId = profileManager.activeProfileId.value,
        contentKey = contentKey,
        url = url,
        streamName = streamName,
        headers = headers,
        filename = filename,
        videoHash = videoHash,
        videoSize = videoSize,
        infoHash = infoHash,
        fileIdx = fileIdx,
        sources = sources,
        bingeGroup = bingeGroup,
        contentLanguage = contentLanguage,
        year = year,
        audioDelayMs = audioDelayMs,
        audioDelayLanguage = audioDelayLanguage,
        addonName = addonName,
        addonLogo = addonLogo,
        streamDescription = streamDescription
    )

    private suspend fun saveForProfile(
        profileId: Int,
        contentKey: String,
        url: String,
        streamName: String,
        headers: Map<String, String>?,
        filename: String? = null,
        videoHash: String? = null,
        videoSize: Long? = null,
        infoHash: String? = null,
        fileIdx: Int? = null,
        sources: List<String>? = null,
        bingeGroup: String? = null,
        contentLanguage: String? = null,
        year: String? = null,
        audioDelayMs: Int? = null,
        audioDelayLanguage: String? = null,
        addonName: String? = null,
        addonLogo: String? = null,
        streamDescription: String? = null
    ) {
        val nowMs = System.currentTimeMillis()
        val payload = JSONObject().apply {
            put("url", url)
            put("streamName", streamName)
            put("cachedAtMs", nowMs)
            put("headers", JSONObject(headers ?: emptyMap<String, String>()))
            put("filename", filename)
            put("videoHash", videoHash)
            videoSize?.let { put("videoSize", it) }
            infoHash?.let { put("infoHash", it) }
            fileIdx?.let { put("fileIdx", it) }
            sources?.let { put("sources", JSONArray(it)) }
            bingeGroup?.let { put("bingeGroup", it) }
            contentLanguage?.let { put("contentLanguage", it) }
            year?.let { put("year", it) }
            audioDelayMs?.let { put("audioDelayMs", it) }
            audioDelayLanguage?.let { put("audioDelayLanguage", it) }
            addonName?.let { put("addonName", it) }
            addonLogo?.let { put("addonLogo", it) }
            streamDescription?.let { put("streamDescription", it) }
        }.toString()

        store(profileId).edit { prefs ->
            prefs[cachePrefKey(contentKey)] = payload
            pruneEntries(prefs, nowMs)
        }
    }

    suspend fun getValid(contentKey: String, maxAgeMs: Long): CachedStreamLink? {
        if (maxAgeMs <= 0L) return null

        val key = cachePrefKey(contentKey)
        val raw = store().data.first()[key] ?: return null

        val parsed = runCatching {
            val json = JSONObject(raw)
            val cachedAtMs = json.optLong("cachedAtMs", 0L)
            val age = System.currentTimeMillis() - cachedAtMs
            if (cachedAtMs <= 0L || age > maxAgeMs) return@runCatching null

            val headersJson = json.optJSONObject("headers")
            val headers = buildMap {
                headersJson?.keys()?.forEach { headerKey ->
                    put(headerKey, headersJson.optString(headerKey, ""))
                }
            }.filterValues { it.isNotEmpty() }

            val url = json.optString("url", "")
            val streamName = json.optString("streamName", "")
            val infoHash = json.optString("infoHash", "").ifBlank { null }
            // Accept entry if it has either a real URL (HTTP stream) or an
            // infoHash (torrent stream — URL is re-resolved on each playback).
            if (streamName.isBlank() || (url.isBlank() && infoHash == null)) return@runCatching null

            val sourcesJson = json.optJSONArray("sources")
            val sources = sourcesJson?.let { arr ->
                (0 until arr.length()).mapNotNull { i ->
                    arr.optString(i).takeIf { it.isNotEmpty() }
                }
            }?.takeIf { it.isNotEmpty() }

            CachedStreamLink(
                url = url,
                streamName = streamName,
                headers = headers,
                cachedAtMs = cachedAtMs,
                filename = json.optString("filename", "").ifBlank { null },
                videoHash = json.optString("videoHash", "").ifBlank { null },
                videoSize = json.optLong("videoSize", -1L).takeIf { it >= 0L },
                infoHash = infoHash,
                fileIdx = if (json.has("fileIdx")) json.optInt("fileIdx", -1).takeIf { it >= 0 } else null,
                sources = sources,
                bingeGroup = json.optString("bingeGroup", "").ifBlank { null },
                contentLanguage = json.optString("contentLanguage", "").ifBlank { null },
                year = json.optString("year", "").ifBlank { null },
                audioDelayMs = if (json.has("audioDelayMs")) json.optInt("audioDelayMs") else null,
                audioDelayLanguage = json.optString("audioDelayLanguage", "").ifBlank { null },
                addonName = json.optString("addonName", "").ifBlank { null },
                addonLogo = json.optString("addonLogo", "").ifBlank { null },
                streamDescription = json.optString("streamDescription", "").ifBlank { null }
            )
        }.getOrNull()

        if (parsed == null) {
            store().edit { mutablePrefs ->
                mutablePrefs.remove(key)
            }
        }

        return parsed
    }

    private fun pruneEntries(prefs: MutablePreferences, nowMs: Long) {
        val surviving = mutableListOf<Pair<Preferences.Key<*>, Long>>()
        prefs.asMap().forEach { (key, value) ->
            if (!key.name.startsWith(KEY_PREFIX)) return@forEach
            val raw = value as? String
            val cachedAtMs = raw?.let {
                runCatching { JSONObject(it).optLong("cachedAtMs", 0L) }.getOrDefault(0L)
            } ?: 0L
            if (cachedAtMs <= 0L || nowMs - cachedAtMs > MAX_ENTRY_AGE_MS) {
                prefs.remove(key)
            } else {
                surviving += key to cachedAtMs
            }
        }
        if (surviving.size > MAX_CACHED_ENTRIES) {
            surviving.sortBy { it.second }
            val excess = surviving.size - MAX_CACHED_ENTRIES
            for (i in 0 until excess) {
                prefs.remove(surviving[i].first)
            }
        }
    }

    private fun cachePrefKey(contentKey: String): Preferences.Key<String> {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(contentKey.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return stringPreferencesKey("$KEY_PREFIX$digest")
    }
}
