package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.data.simkl.SimklApiConfiguration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton

private data class RedirectResult(val type: String, val simklId: Long)

private fun parseRedirectLocation(location: String): RedirectResult? {
    val segments = location.substringBefore('?').split('/')
    val typeIndex = segments.indexOfLast { it == "anime" || it == "tv" || it == "movies" }
    val type = segments.getOrNull(typeIndex) ?: return null
    val id = segments.getOrNull(typeIndex + 1)?.toLongOrNull() ?: return null
    return RedirectResult(type, id)
}

@Singleton
class SimklIdResolver @Inject constructor(
    @Named("simkl") private val okHttpClient: OkHttpClient,
    private val simklConfig: SimklApiConfiguration
) {
    private val clientId = simklConfig.clientId
    private val appName = simklConfig.appName
    private val appVersion = simklConfig.appVersion
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val noRedirectClient: OkHttpClient by lazy {
        okHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    data class ResolvedIds(
        val simklId: Long,
        val type: String,
        val mal: String? = null,
        val anilist: String? = null,
        val kitsu: String? = null,
        val imdb: String? = null,
        val tvdbSeason: Int? = null
    )

    data class EpisodeMapping(
        val animeEpisode: Int,
        val tvdbSeason: Int,
        val tvdbEpisode: Int
    )

    private val idsCacheLock = Any()
    private val idsCache = object : LinkedHashMap<String, ResolvedIds>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ResolvedIds>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private val episodeCacheLock = Any()
    private val episodeCache = object : LinkedHashMap<Long, List<EpisodeMapping>>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, List<EpisodeMapping>>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private val animeSeasonCacheLock = Any()
    private val animeSeasonCache = object : LinkedHashMap<String, List<AnimeSeasonEntry>>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<AnimeSeasonEntry>>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    private val inFlightIds = ConcurrentHashMap<String, Deferred<ResolvedIds?>>()
    private val inFlightEpisodes = ConcurrentHashMap<Long, Deferred<List<EpisodeMapping>>>()
    private val inFlightAnimeSeasons = ConcurrentHashMap<String, Deferred<List<AnimeSeasonEntry>?>>()

    suspend fun resolveIds(source: String, id: String, contentTypeHint: String? = null): ResolvedIds? {
        val cacheKey = if (contentTypeHint != null) "$source:$id:$contentTypeHint" else "$source:$id"
        synchronized(idsCacheLock) { idsCache[cacheKey] }?.let { return it }
        if (clientId.isBlank()) return null

        val deferred = inFlightIds.computeIfAbsent(cacheKey) {
            scope.async {
                try {
                    val redirect = resolveViaRedirect(source, id, contentTypeHint) ?: return@async null

                    val detailsBody = httpGet("$baseUrl/${redirect.type}/${redirect.simklId}?extended=full&${commonParams()}")
                        ?: return@async null
                    val details = JSONObject(detailsBody)
                    val ids = details.optJSONObject("ids")

                    ResolvedIds(
                        simklId = redirect.simklId,
                        type = redirect.type,
                        mal = ids?.optString("mal")?.takeIf { it.isNotBlank() },
                        anilist = ids?.optString("anilist")?.takeIf { it.isNotBlank() },
                        kitsu = ids?.optString("kitsu")?.takeIf { it.isNotBlank() },
                        imdb = ids?.optString("imdb")?.takeIf { it.isNotBlank() },
                        tvdbSeason = details.optInt("season", -1).takeIf { it > 0 }
                    ).also { resolved ->
                        synchronized(idsCacheLock) { idsCache[cacheKey] = resolved }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "resolveIds $source:$id failed: ${e.message}")
                    null
                } finally {
                    inFlightIds.remove(cacheKey)
                }
            }
        }
        return deferred.await()
    }

    suspend fun getEpisodeMapping(simklId: Long, type: String = "anime"): List<EpisodeMapping> {
        synchronized(episodeCacheLock) { episodeCache[simklId] }?.let { return it }
        if (clientId.isBlank()) return emptyList()

        val deferred = inFlightEpisodes.computeIfAbsent(simklId) {
            scope.async {
                try {
                    val body = httpGet("$baseUrl/$type/episodes/$simklId?${commonParams()}") ?: return@async emptyList()
                    val episodes = JSONArray(body)
                    val mapping = mutableListOf<EpisodeMapping>()
                    for (i in 0 until episodes.length()) {
                        val ep = episodes.getJSONObject(i)
                        val epNum = ep.optInt("episode", -1)
                        val tvdb = ep.optJSONObject("tvdb") ?: continue
                        val tvdbSeason = tvdb.optInt("season", -1)
                        val tvdbEpisode = tvdb.optInt("episode", -1)
                        if (epNum > 0 && tvdbSeason > 0 && tvdbEpisode > 0) {
                            mapping.add(EpisodeMapping(epNum, tvdbSeason, tvdbEpisode))
                        }
                    }
                    mapping.also { resolved ->
                        synchronized(episodeCacheLock) { episodeCache[simklId] = resolved }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "getEpisodeMapping $type:$simklId failed: ${e.message}")
                    emptyList()
                } finally {
                    inFlightEpisodes.remove(simklId)
                }
            }
        }
        return deferred.await()
    }

    suspend fun resolveEpisodeTvdb(source: String, id: String, episode: Int): Pair<Int, Int>? {
        val ids = resolveIds(source, id) ?: return null
        val entry = getEpisodeMapping(ids.simklId, ids.type).firstOrNull { it.animeEpisode == episode }
        return entry?.let { it.tvdbSeason to it.tvdbEpisode }
    }

    /**
     * Given an IMDB ID and a TVDB-style season+episode, resolve the anime-specific IDs
     * (MAL, AniList, Kitsu) for the correct season entry.
     */
    suspend fun resolveIdsForImdbEpisode(
        imdbId: String,
        season: Int,
        episode: Int
    ): ResolvedIds? {
        val base = resolveIds("imdb", imdbId) ?: return null
        if (base.type != "anime") return base

        // If the parent entry already owns this season, no sibling lookup needed.
        val baseSeason = base.tvdbSeason
        if (baseSeason != null && baseSeason == season) return base

        // Fetch the parent with full_anime_seasons to discover per-season entries.
        val seasonSimklId = resolveSeasonSimklId(base.simklId, base.type, season)
        if (seasonSimklId != null && seasonSimklId != base.simklId) {
            val siblingIds = resolveIdsBySimklId(seasonSimklId, base.type)
            if (siblingIds != null) return siblingIds
        }

        return base
    }

    private suspend fun resolveSeasonSimklId(parentSimklId: Long, type: String, tvdbSeason: Int): Long? {
        val cacheKey = "anime_seasons:$parentSimklId"
        synchronized(animeSeasonCacheLock) { animeSeasonCache[cacheKey] }?.let { seasons ->
            return seasons.firstOrNull { it.tvdbSeason == tvdbSeason }?.simklId
        }

        val deferred = inFlightAnimeSeasons.computeIfAbsent(cacheKey) {
            scope.async {
                try {
                    val body = httpGet(
                        "$baseUrl/$type/$parentSimklId?extended=full_anime_seasons&${commonParams()}"
                    ) ?: return@async null
                    val details = JSONObject(body)
                    val seasonsArray = details.optJSONArray("mapped_tvdb_seasons") ?: return@async null

                    val seasons = mutableListOf<AnimeSeasonEntry>()
                    for (i in 0 until seasonsArray.length()) {
                        val entry = seasonsArray.getJSONObject(i)
                        val simklId = entry.optLong("simkl_id", -1L).takeIf { it > 0 } ?: continue
                        val mappedTvdbSeason = entry.optInt("tvdb_season", -1).takeIf { it > 0 } ?: continue
                        seasons.add(AnimeSeasonEntry(simklId, mappedTvdbSeason))
                    }
                    synchronized(animeSeasonCacheLock) { animeSeasonCache[cacheKey] = seasons }
                    seasons
                } catch (e: Exception) {
                    Log.d(TAG, "resolveSeasonSimklId anime:$parentSimklId failed: ${e.message}")
                    null
                } finally {
                    inFlightAnimeSeasons.remove(cacheKey)
                }
            }
        }
        return deferred.await()?.firstOrNull { it.tvdbSeason == tvdbSeason }?.simklId
    }

    private suspend fun resolveIdsBySimklId(simklId: Long, type: String): ResolvedIds? {
        val cacheKey = "simkl:$simklId"
        synchronized(idsCacheLock) { idsCache[cacheKey] }?.let { return it }

        val deferred = inFlightIds.computeIfAbsent(cacheKey) {
            scope.async {
                try {
                    val detailsBody = httpGet("$baseUrl/$type/$simklId?extended=full&${commonParams()}")
                        ?: return@async null
                    val details = JSONObject(detailsBody)
                    val ids = details.optJSONObject("ids")

                    ResolvedIds(
                        simklId = simklId,
                        type = type,
                        mal = ids?.optString("mal")?.takeIf { it.isNotBlank() },
                        anilist = ids?.optString("anilist")?.takeIf { it.isNotBlank() },
                        kitsu = ids?.optString("kitsu")?.takeIf { it.isNotBlank() },
                        imdb = ids?.optString("imdb")?.takeIf { it.isNotBlank() },
                        tvdbSeason = details.optInt("season", -1).takeIf { it > 0 }
                    ).also { resolved ->
                        synchronized(idsCacheLock) { idsCache[cacheKey] = resolved }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "resolveIdsBySimklId $type:$simklId failed: ${e.message}")
                    null
                } finally {
                    inFlightIds.remove(cacheKey)
                }
            }
        }
        return deferred.await()
    }

    private suspend fun resolveViaRedirect(source: String, id: String, contentTypeHint: String? = null): RedirectResult? {
        return withContext(Dispatchers.IO) {
            val typeParam = when (contentTypeHint?.trim()?.lowercase()) {
                "movie", "film" -> "&type=movie"
                "series", "tv", "show", "tvshow" -> "&type=tv"
                "anime" -> "&type=anime"
                else -> ""
            }
            val url = "$baseUrl/redirect?to=simkl&$source=$id$typeParam&${commonParams()}"
            val request = Request.Builder().url(url).get().build()
            noRedirectClient.newCall(request).execute().use { response ->
                val location = response.header("Location")
                location?.let { parseRedirectLocation(it) }
            }
        }
    }

    @Suppress("BlockingMethodInNonBlockingContext")
    private suspend fun httpGet(url: String): String? {
        return withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url).get().build()
            okHttpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) response.body?.string() else null
            }
        }
    }

    private fun commonParams() = "client_id=$clientId&app-name=$appName&app-version=$appVersion"
    private val baseUrl get() = simklConfig.baseUrl

    companion object {
        private const val TAG = "SimklIdResolver"
        private const val MAX_CACHE_ENTRIES = 256
    }
}

private data class AnimeSeasonEntry(val simklId: Long, val tvdbSeason: Int)
