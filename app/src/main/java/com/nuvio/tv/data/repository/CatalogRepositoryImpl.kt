package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.safeApiCall
import com.nuvio.tv.core.poster.CustomPosterScreen
import com.nuvio.tv.core.poster.patternForScreen
import com.nuvio.tv.core.poster.withCustomPosterUrls
import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.mediaserver.messageRes
import com.nuvio.tv.data.mediaserver.serverFailure
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.repository.CatalogRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CatalogRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: AddonApi,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val serverCatalog: ServerCatalog
) : CatalogRepository {
    companion object {
        private const val TAG = "CatalogRepository"
        private const val MAX_CACHE_ENTRIES = 64
        private const val CACHE_TTL_MS = 3L * 60L * 1000L
    }

    private data class CachedCatalogPayload(
        val items: List<MetaPreview>,
        val rawItemCount: Int,
        val cachedAtMs: Long
    )

    private data class CustomPosterConfig(
        val pattern: String,
        val enabledScreens: Set<CustomPosterScreen>
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheLock = Any()
    private val catalogCache = object : LinkedHashMap<String, CachedCatalogPayload>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedCatalogPayload>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }
    private val inFlight = ConcurrentHashMap<String, Deferred<NetworkResult<CachedCatalogPayload>>>()

    @Volatile
    private var cachedPosterConfig: CustomPosterConfig? = null

    init {
        scope.launch {
            runCatching {
                combine(
                    layoutPreferenceDataStore.customPosterUrlPattern,
                    layoutPreferenceDataStore.customPosterEnabledScreens
                ) { pattern, screens ->
                    CustomPosterConfig(pattern = pattern, enabledScreens = screens)
                }.distinctUntilChanged().collect { config ->
                    cachedPosterConfig = config
                }
            }
        }
    }

    fun clearCache() {
        synchronized(cacheLock) {
            catalogCache.clear()
        }
    }

    private suspend fun getCustomPosterConfig(): CustomPosterConfig {
        cachedPosterConfig?.let { return it }
        val config = CustomPosterConfig(
            pattern = layoutPreferenceDataStore.customPosterUrlPattern.first(),
            enabledScreens = layoutPreferenceDataStore.customPosterEnabledScreens.first()
        )
        cachedPosterConfig = config
        return config
    }

    private fun getCachedPayload(url: String, nowMs: Long): CachedCatalogPayload? {
        return synchronized(cacheLock) {
            val entry = catalogCache[url] ?: return@synchronized null
            if (nowMs - entry.cachedAtMs <= CACHE_TTL_MS) {
                entry
            } else {
                catalogCache.remove(url)
                null
            }
        }
    }

    override fun getCatalog(
        addonBaseUrl: String,
        addonId: String,
        addonName: String,
        catalogId: String,
        catalogName: String,
        type: String,
        skip: Int,
        skipStep: Int,
        extraArgs: Map<String, String>,
        supportsSkip: Boolean,
        posterScreen: CustomPosterScreen
    ): Flow<NetworkResult<CatalogRow>> = flow {
        emit(NetworkResult.Loading)

        if (ServerCatalog.isServerAddon(addonBaseUrl)) {
            val row = try {
                serverCatalog.catalog(addonBaseUrl, addonId, addonName, catalogId, catalogName, type, skip, extraArgs)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                emit(NetworkResult.Error(context.getString(error.serverFailure().messageRes())))
                return@flow
            }
            emit(NetworkResult.Success(row))
            return@flow
        }

        val url = buildCatalogUrl(addonBaseUrl, type, catalogId, skip, extraArgs)
        val nowMs = System.currentTimeMillis()
        val payloadResult: NetworkResult<CachedCatalogPayload> =
            getCachedPayload(url, nowMs)?.let { NetworkResult.Success(it) } ?: run {
                Log.d(
                    TAG,
                    "Fetching catalog addonId=$addonId addonName=$addonName type=$type catalogId=$catalogId skip=$skip skipStep=$skipStep supportsSkip=$supportsSkip url=$url"
                )
                val deferred = inFlight.computeIfAbsent(url) {
                    scope.async {
                        try {
                            when (val result = safeApiCall(context) { api.getCatalog(url) }) {
                                is NetworkResult.Success -> {
                                    val rawItemCount = result.data.metas.size
                                    val mappedItems = withContext(Dispatchers.Default) {
                                        result.data.metas
                                            .mapNotNull { it?.toDomainOrNull(type, addonBaseUrl) }
                                            .distinctBy { it.id }
                                    }
                                    val payload = CachedCatalogPayload(
                                        items = mappedItems,
                                        rawItemCount = rawItemCount,
                                        cachedAtMs = System.currentTimeMillis()
                                    )
                                    synchronized(cacheLock) {
                                        catalogCache[url] = payload
                                    }
                                    Log.d(
                                        TAG,
                                        "Catalog fetch success addonId=$addonId type=$type catalogId=$catalogId items=${mappedItems.size}"
                                    )
                                    NetworkResult.Success(payload)
                                }
                                is NetworkResult.Error -> {
                                    Log.w(
                                        TAG,
                                        "Catalog fetch failed addonId=$addonId type=$type catalogId=$catalogId code=${result.code} message=${result.message} url=$url"
                                    )
                                    result
                                }
                                NetworkResult.Loading -> NetworkResult.Loading
                            }
                        } finally {
                            inFlight.remove(url)
                        }
                    }
                }
                deferred.await()
            }

        when (payloadResult) {
            is NetworkResult.Success -> {
                val payload = payloadResult.data
                val posterConfig = getCustomPosterConfig()
                val effectivePattern = patternForScreen(
                    posterConfig.pattern,
                    posterScreen,
                    posterConfig.enabledScreens
                )
                val items = if (effectivePattern.isBlank()) {
                    payload.items
                } else {
                    withContext(Dispatchers.Default) {
                        payload.items.withCustomPosterUrls(effectivePattern)
                    }
                }

                val catalogRow = CatalogRow(
                    addonId = addonId,
                    addonName = addonName,
                    addonBaseUrl = addonBaseUrl,
                    catalogId = catalogId,
                    catalogName = catalogName,
                    type = ContentType.fromString(type),
                    rawType = type,
                    items = items,
                    isLoading = false,
                    hasMore = supportsSkip && payload.rawItemCount > 0,
                    currentPage = if (skipStep > 0) skip / skipStep else 0,
                    supportsSkip = supportsSkip,
                    skipStep = skipStep,
                    nextSkip = if (supportsSkip && payload.rawItemCount > 0) skip + payload.rawItemCount else skip,
                    extraArgs = extraArgs
                )
                emit(NetworkResult.Success(catalogRow))
            }
            is NetworkResult.Error -> emit(payloadResult)
            NetworkResult.Loading -> { /* Already emitted */ }
        }
    }

    private fun buildCatalogUrl(
        baseUrl: String,
        type: String,
        catalogId: String,
        skip: Int,
        extraArgs: Map<String, String>
    ): String {
        val trimmedBase = baseUrl.trimEnd('/')
        val queryStart = trimmedBase.indexOf('?')
        val basePath = if (queryStart >= 0) trimmedBase.substring(0, queryStart).trimEnd('/') else trimmedBase
        val baseQuery = if (queryStart >= 0) trimmedBase.substring(queryStart) else ""

        val catalogPath = if (extraArgs.isEmpty()) {
            if (skip > 0) {
                "$basePath/catalog/$type/$catalogId/skip=$skip.json"
            } else {
                "$basePath/catalog/$type/$catalogId.json"
            }
        } else {
            val allArgs = LinkedHashMap<String, String>()
            allArgs.putAll(extraArgs)

            if (!allArgs.containsKey("skip") && skip > 0) {
                allArgs["skip"] = skip.toString()
            }

            val encodedArgs = allArgs.entries.joinToString("&") { (key, value) ->
                "${encodeArg(key)}=${encodeArg(value)}"
            }

            "$basePath/catalog/$type/$catalogId/$encodedArgs.json"
        }

        return catalogPath + baseQuery
    }

    private fun encodeArg(value: String): String {
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20")
    }
}
