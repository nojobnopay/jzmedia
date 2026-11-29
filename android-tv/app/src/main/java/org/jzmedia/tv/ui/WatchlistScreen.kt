package org.jzmedia.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.WatchlistPage
import org.jzmedia.tv.data.WatchlistTarget
import org.jzmedia.tv.data.rows
import org.jzmedia.tv.data.setWatchlist
import org.jzmedia.tv.data.text
import org.jzmedia.tv.data.watchlist
import org.jzmedia.tv.data.watchlistMembership

private data class WatchlistLibrary(val id: Long, val name: String)

@Composable
internal fun WatchlistScreen(api: JzApi, libraryId: Long, libraryName: String, memory: FocusMemory,
                             selectLibrary: (Long, String) -> Unit, navigate: (TvRoute) -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    var retry by remember { mutableIntStateOf(0) }
    var result by remember { mutableStateOf<WatchlistPage?>(null) }
    var error by remember { mutableStateOf("") }
    var libraryChoices by remember { mutableStateOf<List<WatchlistLibrary>?>(null) }
    var library by remember { mutableStateOf<WatchlistLibrary?>(null) }
    var focusResults by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()
    val first = remember { FocusRequester() }
    val refresh = remember { FocusRequester() }

    LaunchedEffect(api, libraryId, libraryName, page, retry) {
        library = null
        libraryChoices = null
        error = ""
        result = null
        try {
            val selected = if (libraryId > 0) WatchlistLibrary(libraryId, libraryName) else {
                val available = api.get("/api/media-libraries").rows()
                    .filter { it.optBoolean("enabled", true) && it.optLong("id") > 0 }
                    .map { WatchlistLibrary(it.optLong("id"), it.text("name")) }
                ensureActive()
                if (available.size != 1) {
                    libraryChoices = available
                    return@LaunchedEffect
                }
                available.single()
            }
            library = selected
            val loaded = api.watchlist(selected.id, page)
            ensureActive()
            result = loaded
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { ensureActive(); error = e.message ?: "想看清单读取失败" }
    }

    LaunchedEffect(result, error, libraryChoices, focusResults) {
        val restoring = !memory.restored && memory.restoreKey.startsWith("watchlist:")
        if (memory.leaving || (!restoring && !focusResults)) return@LaunchedEffect
        val rows = result?.items
        if (rows == null && error.isBlank() && libraryChoices == null) return@LaunchedEffect
        val index = if (!focusResults) rows?.indexOfFirst { it.target.focusKey == memory.restoreKey } ?: -1 else -1
        if (index >= 0) {
            withFrameNanos { }
            if (!memory.restored && grid.layoutInfo.visibleItemsInfo.none { it.index == index }) grid.scrollToItem(index)
        } else {
            if (!rows.isNullOrEmpty()) grid.scrollToItem(0)
            withFrameNanos { }
            val target = if (rows.isNullOrEmpty()) refresh else first
            if (target.requestFocus(FocusDirection.Enter)) memory.restored = true
        }
        focusResults = false
    }

    fun turnPage(next: Int) {
        result = null
        page = next
        focusResults = true
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            val subtitle = library?.let { "${it.name} · ${api.viewing?.label ?: "普通模式"} · 第 ${page + 1} 页" }.orEmpty()
            Box(Modifier.weight(1f)) { SectionHeading("想看", subtitle) }
            TvAction("刷新", { retry++ }, Modifier.focusMemory(memory, "watchlist-refresh", refresh), icon = "refresh")
        }
        val rows = result?.items.orEmpty()
        val choices = libraryChoices
        when {
            error.isNotBlank() -> Status(error, { retry++ })
            choices != null && choices.isEmpty() -> Status("暂无可用的媒体库。")
            choices != null -> {
                Status("选择要查看想看的媒体库。")
                LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(choices, key = { it.id }) { choice ->
                        TvAction(choice.name, { selectLibrary(choice.id, choice.name) },
                            Modifier.fillMaxWidth().focusMemory(memory, "watchlist-library:${choice.id}"),
                            icon = "library", fillContent = true)
                    }
                }
            }
            result == null -> Status("正在读取想看清单…", icon = "loading")
            rows.isEmpty() -> {
                Status(if (page > 0) "这一页已没有条目。" else "在本地电影或剧集详情选择「加入想看」。")
                if (page > 0) TvAction("上一页", { turnPage(page - 1) }, icon = "back")
            }
            else -> LazyVerticalGrid(state = grid, columns = GridCells.Adaptive(150.dp),
                contentPadding = PaddingValues(8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp)) {
                itemsIndexed(rows, key = { _, entry -> entry.target.focusKey }) { index, entry ->
                    MediaCard(api, entry.row, { navigate(TvRoute(entry.target.kind, entry.target.id)) },
                        Modifier.focusMemory(memory, entry.target.focusKey, first.takeIf { index == 0 }),
                        subtitle = listOf(entry.row.text("year").takeUnless { it == "0" }.orEmpty(),
                            if (entry.target.kind == "movie") "电影" else "剧集").filter(String::isNotBlank).joinToString(" · "))
                }
                if (page > 0 || result?.hasMore == true) item(span = { GridItemSpan(maxLineSpan) }) {
                    Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (page > 0) TvAction("上一页", { turnPage(page - 1) }, icon = "back")
                        if (result?.hasMore == true) TvAction("下一页", { turnPage(page + 1) }, icon = "forward")
                    }
                }
            }
        }
    }
}

internal data class WatchlistAction(val label: String, val saved: Boolean, val error: String, val activate: () -> Unit)

@Composable
internal fun rememberWatchlistAction(api: JzApi, target: WatchlistTarget, refresh: Int): WatchlistAction {
    var saved by remember(api, target, refresh) { mutableStateOf<Boolean?>(null) }
    var busy by remember(api, target, refresh) { mutableStateOf(true) }
    var error by remember(api, target, refresh) { mutableStateOf("") }
    var attempt by remember(api, target) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(api, target, refresh, attempt) {
        busy = true
        error = ""
        try { saved = api.watchlistMembership(target) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "想看状态读取失败" }
        finally { busy = false }
    }

    return WatchlistAction(label = when {
        busy && saved == null -> "读取想看…"
        busy -> "保存想看…"
        saved == true -> "移出想看"
        saved == false -> "加入想看"
        else -> "重试想看"
    }, saved = saved == true, error = error) {
        if (!busy) {
            val expected = saved
            busy = true
            error = ""
            if (expected == null) attempt++ else scope.launch {
                try { saved = api.setWatchlist(target, !expected) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    // A lost response does not tell us whether the server committed the change.
                    saved = null
                    error = e.message ?: "想看状态保存失败"
                } finally { busy = false }
            }
        }
    }
}
