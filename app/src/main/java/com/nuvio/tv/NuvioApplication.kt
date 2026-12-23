package com.nuvio.tv

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.StrictMode
import coil3.ImageLoader
import coil3.SingletonImageLoader
import com.nuvio.tv.core.image.CoalescingImageInterceptor
import com.nuvio.tv.core.image.CustomPosterFallbackInterceptor
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.gif.GifDecoder
import coil3.gif.AnimatedImageDecoder
import coil3.svg.SvgDecoder
import coil3.request.crossfade
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.bitmapFactoryMaxParallelism

import okio.Path.Companion.toOkioPath
import com.nuvio.tv.core.diagnostics.SentryInitializer
import com.nuvio.tv.core.image.StaleWhileRevalidateCacheStrategy
import com.nuvio.tv.core.image.TmdbImageSizeInterceptor
import com.nuvio.tv.core.runtime.PluginRuntimeHooks
import com.nuvio.tv.core.runtime.UiSupportExecutors
import com.nuvio.tv.core.startup.StartupGate
import com.nuvio.tv.core.sync.StartupSyncService
import com.nuvio.tv.core.sync.androidtv.AndroidTvChannelSyncService
import com.nuvio.tv.core.network.imageNetworkFetcherFactory
import com.nuvio.tv.data.local.ImagePerformancePreferences
import com.nuvio.tv.data.local.SentrySettingsDataStore
import com.nuvio.tv.data.mediaserver.ServerUserStateProjection
import com.nuvio.tv.data.simkl.SimklAnimeIdPreferenceHolder
import com.nuvio.tv.ui.screens.settings.MemoryBudget
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject

@HiltAndroidApp
class NuvioApplication : Application(), SingletonImageLoader.Factory {

    @Inject lateinit var startupSyncService: dagger.Lazy<StartupSyncService>
    @Inject lateinit var androidTvChannelSyncService: dagger.Lazy<AndroidTvChannelSyncService>
    @Inject lateinit var sentrySettingsDataStore: dagger.Lazy<SentrySettingsDataStore>
    @Inject lateinit var imagePerformancePreferences: dagger.Lazy<ImagePerformancePreferences>
    @Inject lateinit var simklAnimeIdPreferenceHolder: dagger.Lazy<SimklAnimeIdPreferenceHolder>
    @Inject lateinit var serverUserStateProjection: dagger.Lazy<ServerUserStateProjection>
    @Inject lateinit var watchedMovieLibraryCleanup: dagger.Lazy<com.nuvio.tv.data.repository.WatchedMovieLibraryCleanup>
    @Inject lateinit var baseOkHttpClient: dagger.Lazy<OkHttpClient>

    @Inject lateinit var startupGate: StartupGate

    private val appStartupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    companion object {
        /**
         * Shared cookie jar for CloudStream extension HTTP requests.
         * Accessible so the player's OkHttpClient can share cookies
         * obtained during scraping (e.g., session tokens needed for playback).
         */
        val extensionCookieJar: CookieJar = object : CookieJar {
            private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

            override fun loadForRequest(url: HttpUrl): List<Cookie> {
                val hostCookies = store[url.host] ?: return emptyList()
                synchronized(hostCookies) {
                    return hostCookies.filter { cookie ->
                        cookie.expiresAt > System.currentTimeMillis()
                    }
                }
            }

            override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
                val hostCookies = store.getOrPut(url.host) { mutableListOf() }
                synchronized(hostCookies) {
                    cookies.forEach { newCookie ->
                        hostCookies.removeAll { it.name == newCookie.name }
                        hostCookies.add(newCookie)
                    }
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        // Before super.onCreate(): Hilt creates injected services there, and the budget is read once.
        MemoryBudget.init(this)
        super.onCreate()
        PluginRuntimeHooks.onApplicationCreate(this)
        // Load locale synchronously so it's available before Activity.attachBaseContext.
        // SharedPreferences reads are fast (cached in memory after first access).
        val tag = getSharedPreferences("app_locale", Context.MODE_PRIVATE)
            .getString("locale_tag", null)
        LocaleCache.localeTag = tag ?: ""

        // OkHttp loads the Conscrypt native library here. Its own startup initializer, removed in the
        // manifest, would do it on the main thread before the first frame.
        appStartupScope.launch { OkHttp.initialize(this@NuvioApplication) }

        // Defer heavy Hilt graph construction and background service startup onto Dispatchers.IO
        // so Application.onCreate() returns immediately and Activity launch isn't starved.
        appStartupScope.launch {
            SentryInitializer.start(this@NuvioApplication, sentrySettingsDataStore.get())
            simklAnimeIdPreferenceHolder.get()
            delay(200L)
            startupGate.await()
            startupSyncService.get()
            androidTvChannelSyncService.get().start()
            serverUserStateProjection.get().start()
            watchedMovieLibraryCleanup.get().start()
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun newImageLoader(context: android.content.Context): ImageLoader {
        val imageOkHttpClient by lazy {
            val imageDispatcher = okhttp3.Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            }
            // Shares the app client's connection pool, DNS and socket factory (resolved on Coil's
            // fetch thread, not at startup) but none of its interceptors or HTTP cache.
            baseOkHttpClient.get().newBuilder()
                .apply {
                    interceptors().clear()
                    networkInterceptors().clear()
                }
                .cache(null)
                .dispatcher(imageDispatcher)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(12, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    try {
                        chain.proceed(chain.request())
                    } catch (e: java.net.SocketTimeoutException) {
                        chain.withConnectTimeout(3, TimeUnit.SECONDS)
                            .withReadTimeout(4, TimeUnit.SECONDS)
                            .proceed(chain.request())
                    }
                }
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }

        val imageLoaderRef: () -> ImageLoader = { SingletonImageLoader.get(this) }

        return ImageLoader.Builder(this)
            .components {
                add(CoalescingImageInterceptor())
                add(CustomPosterFallbackInterceptor())
                add(TmdbImageSizeInterceptor())
                if (Build.VERSION.SDK_INT >= 28) {
                    add(AnimatedImageDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
                add(SvgDecoder.Factory())
                add(
                    imageNetworkFetcherFactory(
                        callFactory = { imageOkHttpClient },
                        cacheStrategy = {
                            StaleWhileRevalidateCacheStrategy(
                                revalidationClient = { imageOkHttpClient },
                                imageLoaderProvider = imageLoaderRef,
                            )
                        },
                    )
                )
            }
            .memoryCache {
                val activityManager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val memoryInfo = ActivityManager.MemoryInfo()
                activityManager.getMemoryInfo(memoryInfo)
                val totalRamMb = memoryInfo.totalMem / (1024 * 1024)
                // Low-RAM devices (≤2GB): use 0.15 — larger cache reduces GC pressure
                // from rapid bitmap eviction during scrolling.
                // Mid-range devices (≤3GB): use 0.20 for decent image caching.
                // Normal devices (>3GB): use 0.25 for snappy image loading.
                // - Hardware bitmaps are enabled on API 26+ (pixel-reading call sites opt out)
                val cachePercent = when {
                    totalRamMb <= 2048 -> 0.15
                    totalRamMb <= 3072 -> 0.20
                    else -> 0.25
                }
                // maxSizePercent takes the share of largeMemoryClass under largeHeap (512 MB on
                // 1 GB TVs, ~77 MB of bitmaps), so when MemoryBudget sizes from a smaller heap on
                // such a TV the cache takes its share from that heap too.
                val budgetHeapBytes = MemoryBudget.heapMb * 1024L * 1024L
                val builder = MemoryCache.Builder()
                if (budgetHeapBytes < Runtime.getRuntime().maxMemory()) {
                    builder.maxSizeBytes((budgetHeapBytes * cachePercent).toLong())
                } else {
                    builder.maxSizePercent(context, cachePercent)
                }
                builder.build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizePercent(0.02)
                    .minimumMaxSizeBytes(20L * 1024 * 1024)
                    .maximumMaxSizeBytes(200L * 1024 * 1024)
                    .build()
            }
            .crossfade(false)
            .precision(coil3.size.Precision.INEXACT)
            .allowHardware(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            .allowRgb565(imagePerformancePreferences.get().rgb565Enabled)
            .decoderCoroutineContext(UiSupportExecutors.imageDecoding)
            .bitmapFactoryMaxParallelism(
                if (MemoryBudget.isLowRamTier) 2 else UiSupportExecutors.IMAGE_DECODE_THREADS
            )
            .build()
    }
}
