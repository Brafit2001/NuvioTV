package com.nuvio.tv.data.remote.supabase

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.data.local.MemberCatalogStorage
import com.nuvio.tv.domain.model.ServerConfiguration
import com.nuvio.tv.domain.model.UserProfile
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.storage.Storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.days

private const val MemberAvatarBucket = "membership-profile-avatars"
private const val MemberAvatarTag = "MemberAvatars"
private const val AvatarCatalogRefreshIntervalMs = 15 * 60_000L

internal fun isAvatarCatalogRefreshDue(lastRefreshAtMs: Long, nowMs: Long): Boolean {
    return lastRefreshAtMs <= 0L ||
        nowMs < lastRefreshAtMs ||
        nowMs - lastRefreshAtMs >= AvatarCatalogRefreshIntervalMs
}

@Serializable
private data class StoredAvatarCatalogPayload(
    val standardItems: List<SupabaseAvatarCatalogItem> = emptyList(),
    val memberItems: List<SupabaseMemberAvatarCatalogItem> = emptyList(),
    val standardLoaded: Boolean = false,
    val memberLoaded: Boolean = false
)

data class AvatarCatalogItem(
    val id: String,
    val displayName: String,
    val imageUrl: String,
    val category: String,
    val sortOrder: Int,
    val bgColor: String? = null,
    val memberOnly: Boolean = false
)

@Singleton
class AvatarRepository @Inject constructor(
    private val postgrest: Postgrest,
    private val storage: Storage,
    private val serverConfiguration: ServerConfiguration,
    private val memberCatalogStorage: MemberCatalogStorage,
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val hydrationMutex = Mutex()
    private val downloadSemaphore = Semaphore(3)
    private val cachedMemberAvatarUriById = ConcurrentHashMap<String, String>()
    @Volatile private var diskHydrated = false
    @Volatile private var standardMetadata: List<SupabaseAvatarCatalogItem> = emptyList()
    @Volatile private var memberMetadata: List<SupabaseMemberAvatarCatalogItem> = emptyList()
    @Volatile private var standardCatalogLoaded = false
    @Volatile private var memberCatalogLoaded = false
    @Volatile private var cachedStandardCatalog: List<AvatarCatalogItem>? = null
    @Volatile private var cachedMemberCatalog: List<AvatarCatalogItem>? = null
    private var standardRefreshJob: Job? = null
    private var memberRefreshJob: Job? = null
    private var lastStandardRefreshAtMs = 0L
    private var lastMemberRefreshAtMs = 0L

    init {
        scope.launch {
            ensureHydratedFromDisk()
        }
    }

    private suspend fun ensureHydratedFromDisk() {
        if (diskHydrated) return
        withContext(Dispatchers.IO) {
            hydrationMutex.withLock {
                if (diskHydrated) return@withLock
                val stored = loadStoredCatalog()
                if (stored != null) {
                    if (!standardCatalogLoaded && stored.standardLoaded) {
                        standardMetadata = stored.standardItems
                        standardCatalogLoaded = true
                        cachedStandardCatalog = stored.standardItems.map(::toStandardCatalogItem)
                    }
                    if (!memberCatalogLoaded && stored.memberLoaded) {
                        memberMetadata = stored.memberItems
                        memberCatalogLoaded = true
                        cachedMemberCatalog = stored.memberItems.map(::loadCachedMemberAvatar)
                    }
                }
                scanCachedMemberAvatarFiles()
                diskHydrated = true
            }
        }
    }

    suspend fun getAvatarCatalog(hasMemberAccess: Boolean = false): List<AvatarCatalogItem> {
        ensureHydratedFromDisk()
        val hadStandardCache = cachedStandardCatalog != null
        val standardCatalog = getStandardAvatarCatalog()
        if (hadStandardCache) refreshStandardCatalogInBackground()
        if (!hasMemberAccess) return standardCatalog
        val hadMemberCache = cachedMemberCatalog != null
        val memberCatalog = getMemberAvatarCatalog()
        if (hadMemberCache) refreshMemberCatalogInBackground()
        return standardCatalog + memberCatalog
    }

    private suspend fun getStandardAvatarCatalog(): List<AvatarCatalogItem> {
        cachedStandardCatalog?.let { return it }
        return fetchStandardAvatarCatalog()
    }

    private suspend fun fetchStandardAvatarCatalog(): List<AvatarCatalogItem> {
        val response = postgrest.rpc("get_avatar_catalog")
        val remote = response.decodeList<SupabaseAvatarCatalogItem>()
        standardMetadata = remote
        standardCatalogLoaded = true
        val catalog = remote.map(::toStandardCatalogItem)
        cachedStandardCatalog = catalog
        lastStandardRefreshAtMs = SystemClock.elapsedRealtime()
        saveStoredCatalog()
        return catalog
    }

    private suspend fun getMemberAvatarCatalog(): List<AvatarCatalogItem> {
        cachedMemberCatalog?.let { return it }
        return fetchMemberAvatarCatalog()
    }

    private suspend fun fetchMemberAvatarCatalog(): List<AvatarCatalogItem> {
        val remote = try {
            postgrest.rpc("get_member_profile_avatar_catalog")
                .decodeList<SupabaseMemberAvatarCatalogItem>()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(MemberAvatarTag, "Unable to load supporter avatar catalog", error)
            return emptyList()
        }
        memberMetadata = remote
        memberCatalogLoaded = true
        lastMemberRefreshAtMs = SystemClock.elapsedRealtime()
        saveStoredCatalog()
        val catalog = coroutineScope {
            remote.map { item ->
                async(Dispatchers.IO) {
                    downloadSemaphore.withPermit {
                        try {
                            toMemberCatalogItem(item, cacheMemberAvatar(item))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Log.w(MemberAvatarTag, "Unable to load supporter avatar ${item.id}", error)
                            toMemberCatalogFallbackItem(item)
                        }
                    }
                }
            }.awaitAll()
        }
        cachedMemberCatalog = catalog
        return catalog
    }

    suspend fun shareableImageUrl(profile: UserProfile): String? {
        ensureHydratedFromDisk()
        val storageUrl = "${serverConfiguration.backendUrl.trimEnd('/')}/storage/v1/object/"
        profile.avatarUrl?.takeIf { it.isNotBlank() }?.let { url ->
            return url.takeIf { it.startsWith(storageUrl) }
        }
        val avatarId = profile.avatarId ?: return null
        val standard = standardMetadata.firstOrNull { it.id == avatarId }
        if (standard != null) {
            return avatarImageUrl(standard.storagePath).takeIf { it.startsWith(storageUrl) }
        }
        val avatar = memberMetadata.firstOrNull { it.id == avatarId } ?: return null
        val sanitizedPath = avatar.storagePath.trim().trimStart('/')
        return try {
            storage[MemberAvatarBucket].createSignedUrl(sanitizedPath, 1.days)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.w(MemberAvatarTag, "Unable to share supporter avatar ${avatar.id}", error)
            null
        }
    }

    fun getAvatarImageUrl(avatarId: String, catalog: List<AvatarCatalogItem>): String? {
        return catalog.find { it.id == avatarId }?.imageUrl
            ?: cachedMemberAvatarUriById[avatarId]
            ?: memberMetadata.firstOrNull { it.id == avatarId }?.let { toMemberCatalogFallbackItem(it).imageUrl }
    }

    fun invalidateCache() {
        standardRefreshJob?.cancel()
        standardRefreshJob = null
        memberRefreshJob?.cancel()
        memberRefreshJob = null
        cachedStandardCatalog = null
        cachedMemberCatalog = null
        standardMetadata = emptyList()
        memberMetadata = emptyList()
        standardCatalogLoaded = false
        memberCatalogLoaded = false
        lastStandardRefreshAtMs = 0L
        lastMemberRefreshAtMs = 0L
        cachedMemberAvatarUriById.clear()
        diskHydrated = true
    }

    private fun refreshStandardCatalogInBackground() {
        if (standardRefreshJob?.isActive == true) return
        if (!isAvatarCatalogRefreshDue(lastStandardRefreshAtMs, SystemClock.elapsedRealtime())) return
        standardRefreshJob = scope.launch {
            try {
                fetchStandardAvatarCatalog()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(MemberAvatarTag, "Unable to refresh avatar catalog", error)
            }
        }
    }

    private fun refreshMemberCatalogInBackground() {
        if (memberRefreshJob?.isActive == true) return
        if (!isAvatarCatalogRefreshDue(lastMemberRefreshAtMs, SystemClock.elapsedRealtime())) return
        memberRefreshJob = scope.launch {
            try {
                fetchMemberAvatarCatalog()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(MemberAvatarTag, "Unable to refresh supporter avatar catalog", error)
            }
        }
    }

    private fun loadStoredCatalog(): StoredAvatarCatalogPayload? {
        val payload = memberCatalogStorage.loadAvatarCatalogPayload().orEmpty().trim()
        if (payload.isEmpty()) return null
        return runCatching {
            json.decodeFromString<StoredAvatarCatalogPayload>(payload)
        }.getOrNull()
    }

    private suspend fun saveStoredCatalog() = withContext(Dispatchers.IO) {
        memberCatalogStorage.saveAvatarCatalogPayload(
            json.encodeToString(
                StoredAvatarCatalogPayload(
                    standardItems = standardMetadata,
                    memberItems = memberMetadata,
                    standardLoaded = standardCatalogLoaded,
                    memberLoaded = memberCatalogLoaded
                )
            )
        )
    }

    private fun toStandardCatalogItem(item: SupabaseAvatarCatalogItem): AvatarCatalogItem =
        AvatarCatalogItem(
            id = item.id,
            displayName = item.displayName,
            imageUrl = avatarImageUrl(item.storagePath),
            category = item.category,
            sortOrder = item.sortOrder,
            bgColor = item.bgColor
        )

    private fun loadCachedMemberAvatar(item: SupabaseMemberAvatarCatalogItem): AvatarCatalogItem {
        val imageFile = memberAvatarFile(item).takeIf { it.isFile && it.length() > 0L }
        return if (imageFile != null) {
            cachedMemberAvatarUriById[item.id] = imageFile.toFileUriString()
            toMemberCatalogItem(item, imageFile)
        } else {
            toMemberCatalogFallbackItem(item)
        }
    }

    private fun toMemberCatalogFallbackItem(item: SupabaseMemberAvatarCatalogItem): AvatarCatalogItem =
        AvatarCatalogItem(
            id = item.id,
            displayName = item.displayName,
            imageUrl = avatarImageUrl(item.storagePath.trim().trimStart('/')),
            category = item.category,
            sortOrder = item.sortOrder,
            bgColor = item.bgColor,
            memberOnly = true
        )

    private fun toMemberCatalogItem(item: SupabaseMemberAvatarCatalogItem, imageFile: File) =
        AvatarCatalogItem(
            id = item.id,
            displayName = item.displayName,
            imageUrl = imageFile.toFileUriString(),
            category = item.category,
            sortOrder = item.sortOrder,
            bgColor = item.bgColor,
            memberOnly = true
        )

    private fun avatarImageUrl(storagePath: String): String {
        if (storagePath.startsWith("http://") || storagePath.startsWith("https://")) return storagePath
        val baseUrl = serverConfiguration.avatarPublicBaseUrl.orEmpty().trimEnd('/')
        return if (baseUrl.isNotEmpty()) "$baseUrl/$storagePath" else storagePath
    }

    private suspend fun cacheMemberAvatar(item: SupabaseMemberAvatarCatalogItem): File = withContext(Dispatchers.IO) {
        val imageFile = memberAvatarFile(item)
        if (imageFile.isFile && imageFile.length() > 0L) {
            cachedMemberAvatarUriById[item.id] = imageFile.toFileUriString()
            return@withContext imageFile
        }

        val sanitizedPath = item.storagePath.trim().trimStart('/')
        val directory = imageFile.parentFile ?: return@withContext imageFile
        directory.mkdirs()
        val imageBytes = storage[MemberAvatarBucket].downloadAuthenticated(sanitizedPath)
        val temporaryFile = directory.resolve(".${imageFile.name}.tmp")
        temporaryFile.writeBytes(imageBytes)
        if (!temporaryFile.renameTo(imageFile)) {
            temporaryFile.copyTo(imageFile, overwrite = true)
            temporaryFile.delete()
        }
        cachedMemberAvatarUriById[item.id] = imageFile.toFileUriString()
        imageFile
    }

    private fun memberAvatarFile(item: SupabaseMemberAvatarCatalogItem): File {
        val extension = item.storagePath.substringAfterLast('.', "img")
        .takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
        ?: "img"
        return context.cacheDir.resolve("member_profile_avatars/${item.id}-v${item.assetVersion}.$extension")
    }

    private fun scanCachedMemberAvatarFiles() {
        val files = context.cacheDir.resolve("member_profile_avatars").listFiles() ?: return
        val latestVersionById = HashMap<String, Pair<Int, File>>()
        for (file in files) {
            if (!file.isFile || file.length() <= 0L) continue
            val name = file.name
            val vIdx = name.lastIndexOf("-v")
            if (vIdx <= 0) continue
            val avatarId = name.substring(0, vIdx)
            val version = name.substring(vIdx + 2).substringBefore('.').toIntOrNull() ?: continue
            val existing = latestVersionById[avatarId]
            if (existing == null || version > existing.first) {
                latestVersionById[avatarId] = version to file
            }
        }
        latestVersionById.forEach { (avatarId, pair) ->
            cachedMemberAvatarUriById[avatarId] = pair.second.toFileUriString()
        }
    }

    private fun File.toFileUriString(): String {
        val uri = toURI().toString()
        return if (uri.startsWith("file:/") && !uri.startsWith("file:///")) {
            uri.replaceFirst("file:/", "file:///")
        } else {
            uri
        }
    }
}
