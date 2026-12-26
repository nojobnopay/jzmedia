package org.jzmedia.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.jzmedia.tv.data.HomeWatchlist
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.WatchlistItem
import org.jzmedia.tv.data.homeWatchlist

internal const val WATCHLIST_ALL = "home-watchlist:all"
internal val WatchlistItem.homeKey: String
    get() = "home-watchlist:${target.library}:${target.kind}:${target.id}"

@Composable
internal fun rememberHomeWatchlist(api: JzApi, library: Long, order: HomeLoadOrder): HomeWatchlist? {
    if (!api.supportsLocalWatchlist) return HomeWatchlist(emptyList())
    var preview by remember(api, library) { mutableStateOf<HomeWatchlist?>(null) }
    LaunchedEffect(api, library, order) {
        order.awaitRecent()
        val loaded = try {
            api.homeWatchlist(library)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { HomeWatchlist(emptyList(), incomplete = true) }
        ensureActive()
        preview = loaded
    }
    return preview
}

@Composable
internal fun HomeWatchlistRail(api: JzApi, preview: HomeWatchlist, state: LazyListState, memory: FocusMemory,
                               first: FocusRequester, all: FocusRequester, navigate: (TvRoute) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            TvIcon("heart")
            Text("我的想看", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            if (preview.incomplete) Text(
                if (preview.items.isEmpty()) "暂时无法读取清单" else "部分媒体库读取失败",
                style = MaterialTheme.typography.bodyMedium, color = Muted)
            TvAction("查看全部", { navigate(TvRoute("watchlist")) },
                Modifier.focusMemory(memory, WATCHLIST_ALL, all), icon = "forward")
        }
        if (preview.items.isNotEmpty()) {
            LazyRow(state = state, horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(8.dp)) {
                itemsIndexed(preview.items, key = { _, entry -> entry.homeKey }) { index, entry ->
                    WatchlistCard(api, entry, Modifier
                        .focusProperties { if (index == preview.items.lastIndex) right = all }
                        .focusMemory(memory, entry.homeKey, first.takeIf { index == 0 }), navigate)
                }
            }
        }
    }
}
