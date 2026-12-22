package com.nuvio.tv.ui.components

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRestorer
import kotlin.math.abs

/** Restore a visible card if Compose cannot restore the previously focused child. */
@Composable
internal fun Modifier.restoreVisibleRowFocus(
    listState: LazyListState,
    itemCount: Int,
    preferredIndex: Int,
    nearest: Boolean = false,
    enabled: Boolean = true,
    requesterAt: (Int) -> FocusRequester?
): Modifier {
    if (!enabled) return focusRestorer()
    // focusRestorer evaluates its fallback during composition. Observing layoutInfo
    // directly there makes each LazyRow measurement schedule another composition.
    val target by remember(listState, itemCount, preferredIndex, nearest) {
        derivedStateOf {
            var fallback: Int? = null
            for (item in listState.layoutInfo.visibleItemsInfo) {
                val index = item.index
                if (index !in 0 until itemCount) continue
                if (index == preferredIndex) return@derivedStateOf index
                if (fallback == null || nearest && abs(index - preferredIndex) < abs(fallback - preferredIndex)) {
                    fallback = index
                }
            }
            fallback
        }
    }
    return focusRestorer(target?.let(requesterAt) ?: FocusRequester.Default)
}
