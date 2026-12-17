package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists the last-used binge group per content ID (series).
 * When a user watches an episode with a stream that has a bingeGroup,
 * we store it so that subsequent episode plays (from Continue Watching,
 * Details, or Next Episode) can automatically prefer the same source group.
 *
 * Stored locally only - not synced to remote.
 */
@Singleton
class BingeGroupCacheDataStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager
) {
    companion object {
        private const val FEATURE = "binge_group_cache"
        private const val PREFIX_BG = "bg_"
        private const val PREFIX_FN = "bg_fn_"
        private const val PREFIX_IH = "bg_ih_"
        private const val PREFIX_TS = "bg_ts_"
        private const val MAX_CACHED_ENTRIES = 100
        private const val MAX_ENTRY_AGE_MS = 90L * 24L * 60L * 60L * 1000L // 90 days
    }

    private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private fun store(profileId: Int = profileManager.activeProfileId.value) =
        factory.get(profileId, FEATURE)

    fun replaceInBackground(contentId: String, bingeGroup: String?, filename: String? = null, infoHash: String? = null) {
        val profileId = profileManager.activeProfileId.value
        backgroundScope.launch {
            runCatching {
                replaceForProfile(profileId, contentId, bingeGroup, filename, infoHash)
            }
        }
    }

    private fun prefKey(contentId: String) = stringPreferencesKey("$PREFIX_BG$contentId")
    private fun filenamePrefKey(contentId: String) = stringPreferencesKey("$PREFIX_FN$contentId")
    private fun infoHashPrefKey(contentId: String) = stringPreferencesKey("$PREFIX_IH$contentId")
    private fun updatedAtPrefKey(contentId: String) = longPreferencesKey("$PREFIX_TS$contentId")

    suspend fun save(contentId: String, bingeGroup: String) {
        val nowMs = System.currentTimeMillis()
        store().edit { prefs ->
            prefs[prefKey(contentId)] = bingeGroup
            prefs[updatedAtPrefKey(contentId)] = nowMs
            pruneEntries(prefs, nowMs)
        }
    }

    suspend fun replace(contentId: String, bingeGroup: String?, filename: String? = null, infoHash: String? = null) =
        replaceForProfile(profileManager.activeProfileId.value, contentId, bingeGroup, filename, infoHash)

    private suspend fun replaceForProfile(
        profileId: Int,
        contentId: String,
        bingeGroup: String?,
        filename: String? = null,
        infoHash: String? = null
    ) {
        val nowMs = System.currentTimeMillis()
        store(profileId).edit { prefs ->
            val value = bingeGroup?.takeIf { it.isNotBlank() }
            if (value == null) {
                prefs.remove(prefKey(contentId))
            } else {
                prefs[prefKey(contentId)] = value
            }
            val fn = filename?.takeIf { it.isNotBlank() }
            if (fn == null) {
                prefs.remove(filenamePrefKey(contentId))
            } else {
                prefs[filenamePrefKey(contentId)] = fn
            }
            val ih = infoHash?.takeIf { it.isNotBlank() }
            if (ih == null) {
                prefs.remove(infoHashPrefKey(contentId))
            } else {
                prefs[infoHashPrefKey(contentId)] = ih
            }
            if (value == null && fn == null && ih == null) {
                prefs.remove(updatedAtPrefKey(contentId))
            } else {
                prefs[updatedAtPrefKey(contentId)] = nowMs
            }
            pruneEntries(prefs, nowMs)
        }
    }

    suspend fun get(contentId: String): String? {
        return store().data.first()[prefKey(contentId)]
    }

    suspend fun getFilename(contentId: String): String? {
        return store().data.first()[filenamePrefKey(contentId)]
    }

    suspend fun getInfoHash(contentId: String): String? {
        return store().data.first()[infoHashPrefKey(contentId)]
    }

    suspend fun remove(contentId: String) {
        store().edit { prefs ->
            prefs.remove(prefKey(contentId))
            if (prefs[filenamePrefKey(contentId)] == null && prefs[infoHashPrefKey(contentId)] == null) {
                prefs.remove(updatedAtPrefKey(contentId))
            }
        }
    }

    private fun pruneEntries(prefs: MutablePreferences, nowMs: Long) {
        val contentIds = mutableSetOf<String>()
        val timestamps = mutableMapOf<String, Long>()
        prefs.asMap().forEach { (key, value) ->
            val name = key.name
            when {
                name.startsWith(PREFIX_TS) -> {
                    val id = name.removePrefix(PREFIX_TS)
                    contentIds += id
                    if (value is Long) timestamps[id] = value
                }
                name.startsWith(PREFIX_FN) -> contentIds += name.removePrefix(PREFIX_FN)
                name.startsWith(PREFIX_IH) -> contentIds += name.removePrefix(PREFIX_IH)
                name.startsWith(PREFIX_BG) -> contentIds += name.removePrefix(PREFIX_BG)
            }
        }
        val surviving = mutableListOf<Pair<String, Long>>()
        contentIds.forEach { id ->
            val ts = timestamps[id] ?: 0L
            if (ts > 0L && nowMs - ts > MAX_ENTRY_AGE_MS) {
                removeAllKeysFor(prefs, id)
            } else {
                surviving += id to ts
            }
        }
        if (surviving.size > MAX_CACHED_ENTRIES) {
            surviving.sortBy { it.second }
            val excess = surviving.size - MAX_CACHED_ENTRIES
            for (i in 0 until excess) {
                removeAllKeysFor(prefs, surviving[i].first)
            }
        }
    }

    private fun removeAllKeysFor(prefs: MutablePreferences, contentId: String) {
        prefs.remove(prefKey(contentId))
        prefs.remove(filenamePrefKey(contentId))
        prefs.remove(infoHashPrefKey(contentId))
        prefs.remove(updatedAtPrefKey(contentId))
    }
}
