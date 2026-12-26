package org.jzmedia.tv.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import kotlin.math.roundToInt

private val GridInset = 8.dp
private val GridGap = 16.dp

// The heading scrolls with the artwork. Keep the saved grid position detached
// while the request is pending so a one-item loading state cannot clamp it.
@Composable
internal fun PosterGrid(
    state: PosterGridState,
    hasPosters: Boolean,
    header: @Composable () -> Unit,
    content: LazyListScope.(Int) -> Unit,
) {
    PosterList(if (hasPosters) state.list else rememberLazyListState(), { state.columns = it }) { columns ->
        item(key = "header") { header() }
        content(columns)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PosterList(
    state: LazyListState,
    onColumns: (Int) -> Unit,
    showPosters: Boolean = true,
    content: LazyListScope.(Int) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val caption = with(density) {
            MaterialTheme.typography.titleSmall.lineHeight.toDp() * 2 +
                MaterialTheme.typography.labelSmall.lineHeight.toDp()
        } + MediaCardTextGap + MediaCardArtworkGap + MediaCardPadding * 2
        // One full poster plus half its neighbour, each with its own caption.
        // Keep the 2:3 aspect ratio and let the number of columns absorb rounding.
        val target = ((maxHeight - caption * 2 - GridGap) / 2.25f + MediaCardPadding * 2)
            .coerceIn(126.dp, 168.dp)
        val available = maxWidth - GridInset * 2 + GridGap
        val columns = (available / (target + GridGap)).roundToInt().coerceAtLeast(1)
        val artwork = (available / columns - GridGap - MediaCardPadding * 2) * 1.5f
        val spec = remember(density, artwork, caption) {
            with(density) { PosterScrollSpec(artwork.toPx(), caption.toPx(), GridGap.toPx(), GridInset.toPx()) }
        }
        SideEffect { onColumns(columns) }
        CompositionLocalProvider(LocalBringIntoViewSpec provides if (showPosters) spec else LocalBringIntoViewSpec.current) {
            LazyColumn(
                state = state,
                contentPadding = PaddingValues(GridInset),
                verticalArrangement = Arrangement.spacedBy(if (showPosters) GridGap else 8.dp),
            ) {
                content(columns)
            }
        }
    }
}

// Compose a whole row at once. Otherwise a D-pad search beyond the visible
// area can choose the first card before the rest of that row is available.
internal fun <T> LazyListScope.posterRows(
    entries: List<T>, columns: Int, identity: (T) -> Any,
    card: @Composable RowScope.(Int, T) -> Unit,
) {
    items((entries.size + columns - 1) / columns, key = { identity(entries[it * columns]) }) { line ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GridGap)) {
            repeat(columns) { column ->
                val index = line * columns + column
                if (index < entries.size) {
                    val entry = entries[index]
                    key(identity(entry)) { card(index, entry) }
                } else Spacer(Modifier.weight(1f))
            }
        }
    }
}

internal class PosterGridState(val list: LazyListState) {
    var columns = 1

    suspend fun revealPoster(index: Int) {
        val line = index / columns + 1 // full-width heading
        if (list.layoutInfo.visibleItemsInfo.none { it.index == line }) list.scrollToItem(line)
    }
}

@Composable
internal fun rememberPosterGridState(): PosterGridState {
    val list = rememberLazyListState()
    return remember(list) { PosterGridState(list) }
}

private class PosterScrollSpec(
    private val artwork: Float,
    private val caption: Float,
    private val gap: Float,
    private val inset: Float,
) : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
        if (size < artwork) {
            // Heading and page buttons only move when they approach an edge.
            return offset - offset.coerceIn(inset, (containerSize - size - inset).coerceAtLeast(inset))
        }
        // Use the same anchor across short and wrapped titles. When a previous
        // picture cannot fit, leave a preview of the next row at the bottom.
        val room = containerSize - maxOf(size, artwork + caption) - inset
        val previous = caption + gap + artwork * .5f
        val top = if (room >= caption + gap + artwork * .2f) minOf(room, previous) else inset
        return offset - top
    }
}
