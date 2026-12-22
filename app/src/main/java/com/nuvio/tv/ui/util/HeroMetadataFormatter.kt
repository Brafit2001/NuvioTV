package com.nuvio.tv.ui.util

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.core.util.parseRuntimeMinutes

/** Resolve only the displayed badge. Most catalogue items supply no status at all. */
@Composable
internal fun heroStatusLabel(status: String?, isSeries: Boolean): String? {
    val text = status?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val id = when (text.lowercase()) {
        "ended" -> if (isSeries) R.string.series_status_ended else R.string.movie_status_ended
        "continuing", "returning series" -> if (isSeries) R.string.series_status_continuing else R.string.movie_status_continuing
        "current" -> if (isSeries) R.string.series_status_current else R.string.movie_status_current
        "cancelled", "canceled" -> if (isSeries) R.string.series_status_cancelled else R.string.movie_status_cancelled
        "released" -> if (isSeries) R.string.series_status_released else R.string.movie_status_released
        "planned" -> if (isSeries) R.string.series_status_planned else R.string.movie_status_planned
        "rumored" -> if (isSeries) R.string.series_status_rumored else R.string.movie_status_rumored
        "in production" -> if (isSeries) R.string.series_status_in_production else R.string.movie_status_in_production
        "post production" -> if (isSeries) R.string.series_status_post_production else R.string.movie_status_post_production
        else -> return text.uppercase()
    }
    return stringResource(id).uppercase()
}

fun formatHeroRuntime(runtime: String?): String? {
    val normalized = runtime?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
    val totalMinutes = parseRuntimeMinutes(normalized) ?: return runtime
    // TMDB answers with runtime 0, not null, for a title whose length it does not know yet --
    // common for anything newly added. Formatting that produced a literal "0m" next to the
    // genre. No runtime is the honest reading of zero, and callers already drop a null.
    if (totalMinutes <= 0) return null

    val wholeHours = totalMinutes / 60
    val remainingMinutes = totalMinutes % 60
    return when {
        wholeHours > 0 && remainingMinutes > 0 -> "${wholeHours}h ${remainingMinutes}m"
        wholeHours > 0 -> "${wholeHours}h"
        else -> "${remainingMinutes}m"
    }
}
