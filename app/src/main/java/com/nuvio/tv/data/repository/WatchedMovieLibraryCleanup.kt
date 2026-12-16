package com.nuvio.tv.data.repository

import android.util.Log
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.WatchedItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps watched movies out of the local Nuvio library.
 *
 * A movie leaves the library when it is marked watched after it was saved. The first pass per
 * profile also removes movies watched before they were saved; later, saving a watched movie again
 * keeps it until it is watched again.
 */
@Singleton
@OptIn(ExperimentalCoroutinesApi::class)
class WatchedMovieLibraryCleanup @Inject constructor(
    private val profileManager: ProfileManager,
    private val libraryPreferences: LibraryPreferences,
    private val watchedItemsPreferences: WatchedItemsPreferences,
    private val libraryRepository: LibraryRepositoryImpl,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start() {
        scope.launch {
            profileManager.activeProfileId
                .flatMapLatest { profileId ->
                    combine(
                        libraryPreferences.libraryItems,
                        watchedItemsPreferences.observeAllItems(profileId)
                    ) { _, watched -> profileId to watched }
                }
                .collect { (profileId, watched) ->
                    try {
                        libraryRepository.removeWatchedMovies(watched, profileId)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "Unable to remove watched movies from the library", error)
                    }
                }
        }
    }

    private companion object {
        const val TAG = "WatchedMovieLibrary"
    }
}

internal fun watchedMovieLibraryRemovals(
    libraryItems: List<SavedLibraryItem>,
    watchedItems: List<WatchedItem>,
    includeWatchedBeforeSaving: Boolean,
): List<SavedLibraryItem> {
    val watchedAtById = watchedItems
        .filter { it.contentType.isMovieType() && it.season == null && it.episode == null }
        .groupBy { it.contentId }
        .mapValues { (_, marks) -> marks.maxOf(WatchedItem::watchedAt) }
    return libraryItems.filter { item ->
        val watchedAt = watchedAtById[item.id] ?: return@filter false
        item.type.isMovieType() && (includeWatchedBeforeSaving || watchedAt >= item.addedAt)
    }
}

private fun String.isMovieType(): Boolean = equals("movie", ignoreCase = true)
