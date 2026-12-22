package com.nuvio.tv.ui.screens.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.unit.Density
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.catalogRowLegacyKey
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

private const val RAPID_MOVE_WINDOW_MS = 180L

// The grid receives entire sections as catalogs arrive. Wait for the initial
// list or a scroll so inserting sections doesn't restart off-screen posters.
@OptIn(ExperimentalFoundationApi::class)
internal class HomeGridWindow(private val catalogsReady: () -> Boolean) : LazyLayoutCacheWindow {
    var hasScrolled = false

    override fun Density.calculateAheadWindow(viewport: Int) =
        if (hasScrolled || catalogsReady()) viewport / 2 else 0
    override fun Density.calculateBehindWindow(viewport: Int) = viewport / 2
}

// Retain the previous viewport and prepare the next one between D-pad presses.
@OptIn(ExperimentalFoundationApi::class)
internal val homeRowsWindow = LazyLayoutCacheWindow(aheadFraction = 1f, behindFraction = 1f)

// Classic shows about five portrait posters per row. Keep the next step ready.
@OptIn(ExperimentalFoundationApi::class)
internal val classicPosterWindow = LazyLayoutCacheWindow(aheadFraction = 0.2f, behindFraction = 0.2f)

/** Hold the backdrop only after two quick horizontal moves, until input settles.
 * A row change, including the initial focus assignment, resets the sequence. */
internal suspend fun Flow<Pair<String?, Int>>.trackRapidHorizontalMoves(
    uptimeMs: () -> Long,
    setRapid: (Boolean) -> Unit
) {
    var previousRow: String? = null
    var lastMoveMs: Long? = null
    collectLatest { (row, _) ->
        val now = uptimeMs()
        val horizontal = row != null && previousRow == row
        val rapid = horizontal && lastMoveMs?.let { now - it < RAPID_MOVE_WINDOW_MS } == true
        lastMoveMs = now.takeIf { horizontal }
        previousRow = row
        setRapid(rapid)
        if (rapid) {
            delay(RAPID_MOVE_WINDOW_MS)
            setRapid(false)
        }
    }
}

/** Each subscription starts with a saved snapshot. Only subsequent edits need batching. */
@OptIn(FlowPreview::class)
internal fun <T> Flow<T>.debounceUpdates(timeoutMs: Long): Flow<T> = flow {
    var first = true
    emitAll(this@debounceUpdates.debounce {
        if (first) {
            first = false
            0L
        } else {
            timeoutMs
        }
    })
}

/** Network slots go to the rows on screen, even when the user has reordered add-ons. */
internal fun prioritizeHomeCatalogs(
    catalogs: List<Pair<Addon, CatalogDescriptor>>,
    order: List<String>
): List<Pair<Addon, CatalogDescriptor>> {
    if (catalogs.size < 2 || order.isEmpty()) return catalogs
    val positions = order.withIndex().associate { it.value to it.index }
    return catalogs.sortedBy { (addon, catalog) ->
        positions[catalogRowLegacyKey(addon.id, catalog.apiType, catalog.id)] ?: Int.MAX_VALUE
    }
}

/** In-flight rows already occupy a slot. Only replace them after an empty result or error. */
internal fun nextStartupCatalogs(
    order: List<String>,
    unresolved: Set<String>,
    notRequested: Set<String>,
    slots: Int
): List<String> = order.asSequence()
    .filter { it in unresolved }
    .take(slots)
    .filter { it in notRequested }
    .toList()

/** Never debounce a visible row. Only speculate beyond the viewport once it settles. */
@Composable
internal fun LoadVisibleHomeCatalogs(
    listState: LazyListState,
    ahead: Int,
    request: (String) -> Unit,
    pendingKeyAt: (Int) -> String?
) {
    val currentRequest by rememberUpdatedState(request)
    val currentKeyAt by rememberUpdatedState(pendingKeyAt)
    LaunchedEffect(listState, ahead) {
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) null else (visible.first().index..visible.last().index) to currentKeyAt
        }.collectLatest { viewport ->
            val (visible, keyAt) = viewport ?: return@collectLatest
            for (index in visible) keyAt(index)?.let(currentRequest)
            delay(80L)
            for (offset in 1..ahead) keyAt(visible.last + offset)?.let(currentRequest)
        }
    }
}
