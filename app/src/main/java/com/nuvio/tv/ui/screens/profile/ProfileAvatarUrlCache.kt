package com.nuvio.tv.ui.screens.profile

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Last known image URL of each profile's avatar, so the picker can draw it on launch without
 * building the avatar repository (and the Supabase client behind it) first.
 */
@Singleton
class ProfileAvatarUrlCache @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val preferences by lazy {
        context.getSharedPreferences("profile_avatar_urls", Context.MODE_PRIVATE)
    }

    fun get(avatarId: String): String? = preferences.getString(avatarId, null)

    fun save(urls: Map<String, String>) {
        if (preferences.all == urls) return
        preferences.edit().clear().apply {
            urls.forEach { (avatarId, url) -> putString(avatarId, url) }
        }.apply()
    }
}
