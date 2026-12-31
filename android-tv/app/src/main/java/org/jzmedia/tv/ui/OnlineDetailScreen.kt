package org.jzmedia.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.OnlineCacheDetail
import org.jzmedia.tv.data.OnlineDetail
import org.jzmedia.tv.data.OnlineEntry
import org.jzmedia.tv.data.OnlineIdentity
import org.jzmedia.tv.data.OnlineItemState
import org.jzmedia.tv.playback.playbackTime
import org.jzmedia.tv.ui.generated.DesignTokens


internal fun onlineDetailPosterWidthDp(widthDp: Float): Float = if (widthDp < 700f) 96f else 120f
internal fun onlineDetailInitialFocusKey(hasPrimary: Boolean, playableSource: Boolean, starting: Boolean): String =
    if (hasPrimary && playableSource && !starting) "detail:play" else "detail:more"

internal fun OnlineDetail.openingLine(preferred: String?): String =
    lines.firstOrNull { it.id == preferred }?.id
        ?: lines.firstOrNull { line -> line.entries.any { it.supported } }?.id
        ?: lines.firstOrNull()?.id.orEmpty()

internal fun onlineDetailFocusAllowed(lastKey: String, pendingKey: String?, allowInitialFocus: Boolean): Boolean =
    pendingKey != null || lastKey.isNotBlank() || allowInitialFocus

internal fun onlineDetailFocusCurrent(expectedDetail: Long, actualDetail: Long, expectedShared: Long, actualShared: Long): Boolean =
    expectedDetail == actualDetail && expectedShared == actualShared

internal fun onlineDetailScrollDistance(offset: Float, size: Float, viewport: Float, headerHeight: Float,
                                        margin: Float, focusKey: String): Float = seasonFocusScrollDistance(
    offset, size, viewport, headerHeight, margin,
    focusKey.startsWith("detail:entry:") || focusKey.startsWith("detail:unavailable:"),
)

internal fun onlineEpisodeIndex(entries: List<OnlineEntry>, identity: OnlineIdentity?): Int =
    if (identity == null) -1 else entries.indexOfFirst { it.supported && it.identity == identity }

internal fun onlineEpisodeKey(lineId: String, entry: OnlineEntry, index: Int): String =
    entry.identity?.let { "detail:entry:$lineId:${it.episodeId ?: "movie"}" }
        ?: "detail:unavailable:$lineId:$index"

internal fun onlineEntryUnavailableReason(entry: OnlineEntry): String = when (entry.reason) {
    "cache_not_ready" -> "尚未完成本地缓存，请在网页管理缓存"
    "host_not_allowed", "target_host_not_allowed" -> "媒体主机尚未加入此来源允许列表"
    else -> "当前线路不支持直接播放，请选择其他线路"
}

internal fun onlineDetailNeedsHosts(detail: OnlineDetail): Boolean = detail.lines.any { line ->
    line.entries.any { it.reason == "host_not_allowed" || it.reason == "target_host_not_allowed" }
}

internal fun onlineDetailHostReturnFocus(detail: OnlineDetail?): String =
    if (detail != null && onlineDetailNeedsHosts(detail)) "detail:hosts" else "detail:more"

/** A late record may suggest a line only while the viewer has not acted. */
internal fun onlineResumeLineCandidate(
    detail: OnlineDetail, item: OnlineItemState?, currentLine: String, starting: Boolean, userInteracted: Boolean,
): String? {
    val record = item ?: return null
    if (starting || userInteracted || !record.available || record.itemId != detail.item.id) return null
    val identity = record.lastProgress?.identity ?: return null
    if (identity.sourceId != detail.source.id || identity.itemId != detail.item.id ||
        identity.lineId == null || identity.lineId == currentLine ||
        (detail.item.kind == "tv") != (identity.kind == "episode")) return null
    return identity.lineId.takeIf { detail.findEntry(identity) != null }
}

/** Owned by the page, not SavedState; survives closing the local player. */
internal class OnlineDetailUiState {
    var episodeAnchor by mutableIntStateOf(0)
        private set
    var reversed by mutableStateOf(false)
        private set
    var focusedEpisodeKey by mutableStateOf("")
        private set
    var userInteracted by mutableStateOf(false)
        private set
    var lastFocusKey: String = ""
    var scrollIndex: Int = 0
    var scrollOffset: Int = 0
    private var boundItem: String = ""
    private var boundLine: String = ""
    internal var pendingFocus: String? = null
    internal var focusRevision by mutableIntStateOf(0)
        private set
    internal var focusVersion: Long = 0
    private var automaticFocusKey: String? = null
    private var lastFocusMemory: FocusMemory? = null
    private var lastSharedRevision: Long = 0
    private var pendingFocusMemory: FocusMemory? = null
    private var pendingSharedRevision: Long = 0

    fun reset() {
        selectEpisode(0); reversed = false
        lastFocusKey = ""; scrollIndex = 0; scrollOffset = 0
        boundItem = ""; boundLine = ""; pendingFocus = null; focusRevision++; focusVersion++
        userInteracted = false; automaticFocusKey = null; lastFocusMemory = null; pendingFocusMemory = null
    }

    fun bind(itemId: String, lineId: String, entryCount: Int = 0) {
        if (boundItem != itemId) {
            reset(); boundItem = itemId; boundLine = lineId
        } else if (boundLine != lineId) {
            boundLine = lineId
            selectEpisode(if (reversed) entryCount - 1 else 0)
        }
    }

    fun selectEpisode(index: Int, key: String = "") {
        episodeAnchor = index.coerceAtLeast(0)
        focusedEpisodeKey = key
    }

    fun currentPosition(entries: List<OnlineEntry>, lineId: String): Int {
        if (focusedEpisodeKey.isBlank()) return episodeAnchor
        val current = entries.getOrNull(episodeAnchor)
        if (current != null && onlineEpisodeKey(lineId, current, episodeAnchor) == focusedEpisodeKey) return episodeAnchor
        return entries.indices.firstOrNull { onlineEpisodeKey(lineId, entries[it], it) == focusedEpisodeKey } ?: episodeAnchor
    }


    fun updateReversed(value: Boolean) { reversed = value }
    fun focus(key: String, memory: FocusMemory? = null) {
        pendingFocus = key; pendingFocusMemory = memory; pendingSharedRevision = memory?.revision ?: 0; focusRevision++
    }
    // The cache-only action disappears on the live page. Keep the selected
    // episode and sort order, but resolve focus against the new page's actions.
    fun restoreFocusKey(localCache: Boolean): String =
        (pendingFocus ?: lastFocusKey).takeUnless { !localCache && it == "detail:online" }.orEmpty()
    fun clearPendingFocus() { pendingFocus = null; pendingFocusMemory = null }
    fun focusContextCurrent(memory: FocusMemory): Boolean = when {
        pendingFocus != null && pendingFocusMemory === memory -> pendingSharedRevision == memory.revision
        pendingFocus != null -> true // A record may prepare a focus before the detail view is mounted.
        lastFocusMemory === memory -> lastSharedRevision == memory.revision
        else -> true // Returning from playback creates a fresh page focus owner.
    }
    fun markUserInteraction() { userInteracted = true }
    fun expectAutomaticFocus(key: String) { automaticFocusKey = key }
    fun cancelAutomaticFocus(key: String) { if (automaticFocusKey == key) automaticFocusKey = null }
    fun isExpectedAutomaticFocus(key: String): Boolean = automaticFocusKey == key
    fun focused(key: String, memory: FocusMemory? = null) {
        val automatic = isExpectedAutomaticFocus(key)
        if (!automatic) { userInteracted = true; memory?.focused(key) }
        automaticFocusKey = null
        lastFocusKey = key; focusVersion++
        if (memory != null) { lastFocusMemory = memory; lastSharedRevision = memory.revision }
    }
}

/** Native online detail has its own focus/scroll lifecycle while playback retains the owner state. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun OnlineDetailScreen(
    api: JzApi,
    detail: OnlineDetail,
    item: OnlineItemState?,
    lineId: String,
    autoplay: Boolean,
    starting: Boolean,
    playableSource: Boolean,
    mutationBusy: Boolean,
    notice: String,
    ui: OnlineDetailUiState,
    focusMemory: FocusMemory,
    allowInitialFocus: (() -> Boolean)?,
    onSelectLine: (String) -> Unit,
    onPlay: (OnlineEntry) -> Unit,
    onFavorite: (OnlineItemState) -> Unit,
    onAutoplayChange: (Boolean) -> Unit,
    onCheckHosts: () -> Unit = {},
    hostDialogOpen: Boolean = false,
    localCache: Boolean = false,
    canOpenOnline: Boolean = false,
    onOpenOnline: () -> Unit = {},
    cache: OnlineCacheDetail? = null,
    cacheActions: OnlineCacheActions? = null,
    onRefreshCache: () -> Unit = {},
    onRetryFailed: () -> Unit = {},
) {
    val list = rememberLazyListState(ui.scrollIndex, ui.scrollOffset)
    val heroActions = rememberLazyListState()
    val lines = rememberLazyListState()
    val toolbar = rememberLazyListState()
    var jumpDialog by remember(detail.item.id, lineId) { mutableStateOf(false) }
    var descriptionDialog by remember { mutableStateOf(false) }
    var entryInfoDialog by remember { mutableStateOf(false) }
    var focusedOverflow by remember { mutableStateOf(false) }
    var headerHeightPx by remember { mutableIntStateOf(0) }
    var heroHeightPx by remember { mutableIntStateOf(0) }
    var linesHeightPx by remember { mutableIntStateOf(0) }
    val line = detail.lines.firstOrNull { it.id == lineId }
    val entries = line?.entries.orEmpty()
    val showLines = !localCache || detail.lines.size != 1
    val anchor = ui.currentPosition(entries, lineId)
    val selected = entries.getOrNull(anchor)?.takeIf { ui.focusedEpisodeKey == onlineEpisodeKey(lineId, it, anchor) }
    val selectedTask = cache?.entryFor(selected?.identity)
    val activeTask = remember(cache, lineId) {
        cache?.entries?.firstOrNull { it.state == "downloading" && it.identity.lineId == lineId }
    }
    val progress = item?.lastProgress?.takeIf { it.identity.sourceId == detail.source.id && it.identity.itemId == detail.item.id }
    val progressLine = progress?.identity?.lineId?.let { id -> detail.lines.firstOrNull { it.id == id } }
    val progressIndex = progressLine?.let { onlineEpisodeIndex(it.entries, progress?.identity) } ?: -1
    val resume = progress?.takeIf { it.identity.lineId == lineId }?.let { detail.findEntry(it.identity) }
    val primary = resume ?: entries.firstOrNull { it.supported && it.identity != null }
    val primaryLabel = when {
        primary == null -> "暂无可播放内容"
        resume != null && progress?.completed == true -> "重新播放 · ${primary.label}"
        resume != null -> "继续播放 · ${primary.label}"
        detail.item.kind == "tv" -> "播放 · ${primary.label}"
        else -> "播放"
    }
    val canReadDescription = detail.description.isNotBlank() || detail.attribution.isNotEmpty()
    val canGoOnline = localCache && canOpenOnline
    val failures = cache?.failures.orEmpty()
    val failed = remember(detail, failures) { failedPositions(detail, failures.mapTo(mutableSetOf()) { it.identity }) }
    val canRetry = cache?.retryIds?.isNotEmpty() == true && api.viewing?.mode != "children"
    val retrying = cacheActions?.retrying == true
    val cacheMessage = cacheActions?.message.orEmpty()
    val heroFocusKeys = buildList {
        add("detail:play")
        if (canRetry) add("detail:retry")
        add("detail:favorite")
        if (localCache) add("detail:refresh")
        if (detail.item.kind == "tv") add("detail:autoplay")
        if (canGoOnline) add("detail:online")
        if (onlineDetailNeedsHosts(detail)) add("detail:hosts")
        add("detail:more")
    }
    fun unavailable(entry: OnlineEntry): String = when {
        !entry.supported || entry.identity == null -> onlineEntryUnavailableReason(entry)
        !playableSource -> "来源暂不可播放"
        starting -> "正在准备播放，请稍候"
        else -> ""
    }
    val selectedInfo = selected?.let { entry ->
        val reason = when {
            !localCache || entry.reason != "cache_not_ready" -> unavailable(entry)
            selectedTask?.state == "failed" && canRetry -> "可在上方重试本作品的失败项"
            selectedTask?.state in listOf("failed", "paused") || selectedTask == null -> "请在网页管理缓存"
            else -> ""
        }
        val resumeLabel = when {
            progress == null || entry.identity != progress.identity -> ""
            progress.completed -> "上次观看 · 已看完"
            else -> "上次观看 ${playbackTime(progress.position)}"
        }
        listOf(entry.label, if (localCache) onlineEpisodeStatus(selectedTask) else "", reason, resumeLabel)
            .filter(String::isNotBlank).joinToString(" · ")
    }
    val contextText = when {
        selectedInfo != null -> selectedInfo
        activeTask != null -> listOf(activeTask.label, onlineEpisodeStatus(activeTask))
            .filter(String::isNotBlank).joinToString(" · ")
        localCache && failures.isNotEmpty() -> "共 ${failures.size} 项缓存失败" +
            if (canRetry) "，重试包含本作品所有线路" else "，请在网页管理缓存"
        localCache -> "仅播放已缓存的内容，未缓存的分集需确认联网"
        else -> "选择播放项查看完整名称"
    }

    LaunchedEffect(detail.item.id, lineId) { ui.bind(detail.item.id, lineId, entries.size) }
    LaunchedEffect(canRetry, failed.isEmpty()) {
        if (localCache && ui.pendingFocus == null &&
            (ui.lastFocusKey == "detail:retry" && !canRetry || ui.lastFocusKey == "detail:failed" && failed.isEmpty()) &&
            ui.focusContextCurrent(focusMemory)) ui.focus("detail:refresh", focusMemory)
    }
    DisposableEffect(ui, detail.item.id) {
        onDispose { ui.scrollIndex = list.firstVisibleItemIndex; ui.scrollOffset = list.firstVisibleItemScrollOffset }
    }

    val parentScrollSpec = LocalBringIntoViewSpec.current
    val marginPx = with(LocalDensity.current) { 16.dp.toPx() }
    val scrollSpec = remember(parentScrollSpec, headerHeightPx, marginPx, ui) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float =
                onlineDetailScrollDistance(offset, size, containerSize, headerHeightPx.toFloat(), marginPx,
                    ui.pendingFocus ?: ui.lastFocusKey)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
        if (event.type == KeyEventType.KeyDown) ui.markUserInteraction()
        false
    }) {
        val density = LocalDensity.current
        val viewportWidth = maxWidth
        val scale = density.fontScale.coerceAtLeast(1f)
        val heading = if (showLines) 2 else 1
        fun heightDp(px: Int, fallback: Float) = if (px == 0) fallback else px / density.density
        val reserved = heightDp(heroHeightPx, if (localCache) 170f else 220f) +
            (if (showLines) heightDp(linesHeightPx, 56f) else 0f) +
            heightDp(headerHeightPx, 94f) +
            (heading + 2) * EPISODE_GAP
        val grid = onlineEpisodeGrid(viewportWidth.value, maxHeight.value - reserved, scale)
        val columns = grid.columns
        val page = OnlineEpisodePage(entries.size, grid.capacity, anchor, ui.reversed)
        val positions = page.positions
        val rows = positions.chunked(columns)
        // Only inspect this page. An absent task still represents an uncached episode.
        val pageStates = if (localCache && detail.item.kind == "tv" && cache != null)
            positions.mapTo(mutableSetOf()) { cache.entryFor(entries[it].identity)?.state ?: "uncached" }
        else emptySet()
        val pageReady = pageStates.size == 1 && "ready" in pageStates && positions.all { entries[it].supported }
        val controls = buildList {
            if (page.previous != null || page.next != null) {
                add("detail:previous"); add("detail:next")
                if (detail.item.kind == "tv") add("detail:jump")
            }
            if (failed.isNotEmpty()) add("detail:failed")
            if (entries.size > 1) add("detail:reverse")
            if (progressIndex >= 0) add("detail:locate")
            if (focusedOverflow && selected != null) add("detail:full-name")
        }
        // Toolbar buttons survive page changes. Keep their requesters bound even when
        // Compose skips recomposing the header while a new episode grid is mounted.
        val controlsFocus = remember(detail.item.id) { mutableMapOf<String, FocusRequester>() }
        val pageFocus = remember(lineId, positions) { mutableMapOf<String, FocusRequester>() }
        fun requester(key: String): FocusRequester {
            val owners = if (key.startsWith("detail:entry:") || key.startsWith("detail:unavailable:"))
                pageFocus else controlsFocus
            return owners.getOrPut(key) { FocusRequester() }
        }
        fun Modifier.detailFocus(key: String): Modifier = focusRequester(requester(key))
            .onFocusChanged { if (it.isFocused) ui.focused(key, focusMemory) }
        fun itemIndex(key: String): Int? = when {
            key in heroFocusKeys -> 0
            key.startsWith("detail:line:") && showLines -> 1
            key in controls -> heading
            else -> positions.indexOfFirst { onlineEpisodeKey(lineId, entries[it], it) == key }
                .takeIf { it >= 0 }?.let { heading + 1 + it / columns }
        }
        fun jumpTo(index: Int) {
            ui.selectEpisode(index)
            ui.focus(onlineEpisodeKey(lineId, entries[index], index), focusMemory)
        }
        LaunchedEffect(ui.focusRevision, detail.item.id, lineId, positions, localCache, allowInitialFocus, hostDialogOpen) {
            if (hostDialogOpen) return@LaunchedEffect
            val pending = ui.pendingFocus
            val requestRevision = ui.focusRevision
            fun discard() {
                if (ui.focusRevision == requestRevision && ui.pendingFocus == pending) ui.clearPendingFocus()
            }
            val requested = ui.restoreFocusKey(localCache)
            if (!onlineDetailFocusAllowed(requested, pending, allowInitialFocus?.invoke() != false)) {
                discard(); return@LaunchedEffect
            }
            val wanted = requested.ifBlank {
                if (primary == null && failed.isNotEmpty()) "detail:failed"
                else onlineDetailInitialFocusKey(primary != null, playableSource, starting)
            }
            val before = ui.focusVersion
            val sharedBefore = focusMemory.revision
            val initial = requested.isBlank()
            // On a page transition the request ticket accounts for Android briefly
            // focusing the top bar while the old controls are unmounted.
            fun stillCurrent(): Boolean = ui.focusRevision == requestRevision && ui.pendingFocus == pending &&
                if (initial && allowInitialFocus != null) before == ui.focusVersion && allowInitialFocus()
                else ui.focusContextCurrent(focusMemory) &&
                    onlineDetailFocusCurrent(before, ui.focusVersion, sharedBefore, focusMemory.revision)
            withFrameNanos { }
            if (!stillCurrent()) { discard(); return@LaunchedEffect }
            if (descriptionDialog || entryInfoDialog || jumpDialog) return@LaunchedEffect
            val index = itemIndex(wanted)
            if (index != null && list.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                list.scrollToItem(index)
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
                withFrameNanos { }
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
            }
            val heroIndex = heroFocusKeys.indexOf(wanted)
            if (heroIndex >= 0) {
                heroActions.scrollToItem(heroIndex)
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
                withFrameNanos { }
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
            } else if (wanted.startsWith("detail:line:")) {
                val selected = detail.lines.indexOfFirst { "detail:line:${it.id}" == wanted }
                if (selected >= 0) {
                    lines.scrollToItem(selected)
                    if (!stillCurrent()) { discard(); return@LaunchedEffect }
                    withFrameNanos { }
                    if (!stillCurrent()) { discard(); return@LaunchedEffect }
                }
            } else if (wanted in controls) {
                toolbar.scrollToItem(controls.indexOf(wanted))
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
                withFrameNanos { }
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
            }
            if (!stillCurrent()) { discard(); return@LaunchedEffect }
            ui.expectAutomaticFocus(wanted)
            val restored = runCatching { requester(wanted).requestFocus() }.getOrDefault(false)
            if (!restored) ui.cancelAutomaticFocus(wanted)
            if (restored) ui.clearPendingFocus()
            else if (ui.pendingFocus != null || ui.lastFocusKey.isNotBlank()) {
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
                list.scrollToItem(0)
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
                withFrameNanos { }
                if (!stillCurrent()) { discard(); return@LaunchedEffect }
                ui.expectAutomaticFocus("detail:more")
                if (runCatching { requester("detail:more").requestFocus() }.getOrDefault(false)) ui.clearPendingFocus()
                else ui.cancelAutomaticFocus("detail:more")
            }
        }
        CompositionLocalProvider(LocalBringIntoViewSpec provides scrollSpec) {
        LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = EPISODE_GAP.dp),
            verticalArrangement = Arrangement.spacedBy(EPISODE_GAP.dp)) {
            item(key = "detail:hero") {
                val posterWidth = if (localCache) 86.dp else onlineDetailPosterWidthDp(viewportWidth.value).dp
                val count = remember(entries, localCache, detail.item.kind, cache, lineId) {
                    if (!localCache) "" else {
                        val tasks = cache?.entries?.count { it.identity.lineId == lineId } ?: entries.size
                        val ready = entries.count { it.supported }
                        val unit = if (detail.item.kind == "tv") "集" else "项"
                        when (tasks) {
                            0 -> "尚未缓存"
                            entries.size -> "已缓存 $ready / $tasks $unit"
                            else -> "共 ${entries.size} $unit · 缓存任务完成 $ready / $tasks"
                        }
                    }
                }
                val metadata = listOf(if (localCache) "本地缓存" else if (detail.item.kind == "tv") "剧集" else "电影",
                    detail.year, detail.source.name, count).filter(String::isNotBlank).joinToString(" · ")
                DetailHero(detail.item.title, metadata, if (localCache) "" else detail.description,
                    modifier = Modifier.onSizeChanged { heroHeightPx = it.height },
                    backdrop = {
                        if (!localCache) DetailBackdrop(api, detail.backdropPath.orEmpty(), Modifier.matchParentSize())
                    }, poster = {
                    Poster(api, detail.posterPath.orEmpty(), detail.item.title,
                        Modifier.width(posterWidth).height(posterWidth * 1.5f))
                }) {
                    val figures = remember(detail.metrics, localCache) { onlineMetricSummary(detail.metrics, localCache) }
                    if (figures.isNotEmpty()) Text(figures, style = MaterialTheme.typography.labelLarge,
                        color = DesignTokens.TextStrong)
                    LazyRow(state = heroActions, horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(8.dp)) {
                        item(key = "detail:play") {
                            TvAction(primaryLabel, { ui.markUserInteraction(); primary?.let(onPlay) }, Modifier.widthIn(max = 240.dp).detailFocus("detail:play"),
                                enabled = primary != null && playableSource && !starting, icon = if (starting) "loading" else "play", primary = true)
                        }
                        if (canRetry) item(key = "detail:retry") {
                            val scope = if (detail.item.kind == "tv") "本剧" else "本片"
                            TvAction(if (retrying) "重试中…" else "重试${scope}失败项 (${failures.size})",
                                {
                                    ui.markUserInteraction()
                                    // Move before the retry button can disappear, including on a fast reply.
                                    if (!runCatching { requester("detail:refresh").requestFocus() }.getOrDefault(false))
                                        ui.focus("detail:refresh", focusMemory)
                                    onRetryFailed()
                                },
                                Modifier.detailFocus("detail:retry"), icon = if (retrying) "loading" else "refresh")
                        }
                        item(key = "detail:favorite") {
                            TvAction(if (item?.favorite == true) "取消收藏" else "收藏", { ui.markUserInteraction(); item?.let(onFavorite) },
                                Modifier.detailFocus("detail:favorite"), enabled = item != null && !mutationBusy,
                                icon = if (item?.favorite == true) "heart-filled" else "heart")
                        }
                        if (localCache) item(key = "detail:refresh") {
                            TvAction(if (cacheActions?.refreshing == true) "刷新中…" else "刷新缓存状态",
                                { ui.markUserInteraction(); onRefreshCache() },
                                Modifier.detailFocus("detail:refresh"), icon = "refresh")
                        }
                        if (detail.item.kind == "tv") item(key = "detail:autoplay") {
                            TvAction("在线剧集连播 · ${if (autoplay) "开启" else "关闭"}",
                                { ui.markUserInteraction(); onAutoplayChange(!autoplay) },
                                Modifier.detailFocus("detail:autoplay"), selected = autoplay, icon = "next", fillSelection = false)
                        }
                        if (canGoOnline) item(key = "detail:online") {
                            TvAction(if (detail.item.kind == "movie") "联网查看线路" else "联网查看分集",
                                { ui.markUserInteraction(); onOpenOnline() },
                                Modifier.detailFocus("detail:online"), enabled = !starting, icon = "forward")
                        }
                        if (onlineDetailNeedsHosts(detail)) item(key = "detail:hosts") {
                            TvAction("检查媒体主机", { ui.markUserInteraction(); onCheckHosts() },
                                Modifier.detailFocus("detail:hosts"), enabled = playableSource && !starting, icon = "info")
                        }
                        item(key = "detail:more") {
                            val label = if (canReadDescription) "完整简介" else if (detail.item.kind == "tv") "剧集信息" else "影片信息"
                            TvAction(label, { ui.markUserInteraction(); descriptionDialog = true },
                                Modifier.detailFocus("detail:more"), icon = "info")
                        }
                    }
                    if (!playableSource) Text("来源暂不可播放，请返回选择其他来源。", color = Muted)
                    if (starting) Text("正在读取续播位置…", color = Muted)
                    if (notice.isNotBlank()) Text(notice, color = DesignTokens.Error)
                }
            }
            if (showLines) item(key = "detail:lines") {
                Row(Modifier.fillMaxWidth().onSizeChanged { linesHeightPx = it.height }, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("播放线路", style = MaterialTheme.typography.headlineSmall)
                    if (detail.lines.isEmpty()) Text("暂无播放线路", color = Muted)
                    else LazyRow(state = lines, modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(8.dp)) {
                        items(detail.lines, key = { it.id }) { selected ->
                            TvAction(selected.label, {
                                ui.markUserInteraction()
                                if (selected.id != lineId) {
                                    ui.bind(detail.item.id, selected.id, selected.entries.size)
                                    onSelectLine(selected.id)
                                }
                            }, Modifier.widthIn(max = 200.dp).detailFocus("detail:line:${selected.id}"),
                                selected = selected.id == lineId, fillSelection = false)
                        }
                    }
                }
            }
            stickyHeader(key = "detail:episode-heading") {
                Column(Modifier.fillMaxWidth().onSizeChanged { headerHeightPx = it.height }
                    .background(MaterialTheme.colorScheme.background)) {
                    Row(Modifier.fillMaxWidth().padding(start = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        val series = detail.item.kind == "tv"
                        Text(if (series) "选集" else "播放项", style = MaterialTheme.typography.headlineSmall)
                        val first = positions.firstOrNull()?.let { onlineEpisodeNumber(entries[it].label) }
                        val last = positions.lastOrNull()?.let { onlineEpisodeNumber(entries[it].label) }
                        val range = when {
                            entries.size <= grid.capacity -> "共 ${entries.size} ${if (series) "集" else "项"}"
                            series && first != null && last != null -> "$first–$last 集"
                            else -> "${positions.first() + 1}–${positions.last() + 1} 项"
                        }
                        Text(range, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = viewportWidth * .32f))
                        LazyRow(state = toolbar, modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End), contentPadding = PaddingValues(8.dp)) {
                            items(controls, key = { it }) { key ->
                                val modifier = Modifier.detailFocus(key)
                                when (key) {
                                    "detail:previous", "detail:next" -> {
                                        val next = key == "detail:next"
                                        val destination = if (next) page.next else page.previous
                                        TvAction(if (next) "下一页" else "上一页", {
                                            if (destination != null) {
                                                ui.markUserInteraction()
                                                val target = OnlineEpisodePage(entries.size, grid.capacity, destination, ui.reversed)
                                                if ((if (next) target.next else target.previous) == null) jumpTo(destination)
                                                else { ui.selectEpisode(destination); ui.focus(key, focusMemory) }
                                            }
                                        }, modifier, enabled = destination != null,
                                            icon = if (next) "chevron-right" else "chevron-left")
                                    }
                                    "detail:jump" -> TvAction("跳至集数", { ui.markUserInteraction(); jumpDialog = true },
                                        modifier, icon = "keyboard")
                                    "detail:failed" -> TvAction("定位失败 (${failed.size})", {
                                        ui.markUserInteraction()
                                        failed.nextFailure(lineId, if (selected != null) anchor else -1)?.let { target ->
                                            val targetLine = detail.lines.first { it.id == target.lineId }
                                            if (target.lineId != lineId) {
                                                ui.bind(detail.item.id, target.lineId)
                                                onSelectLine(target.lineId)
                                            }
                                            ui.selectEpisode(target.index)
                                            ui.focus(onlineEpisodeKey(target.lineId, targetLine.entries[target.index], target.index), focusMemory)
                                        }
                                    }, modifier, icon = "warning")
                                    "detail:reverse" -> TvAction(if (ui.reversed) "正序" else "倒序", {
                                        ui.markUserInteraction()
                                        ui.updateReversed(!ui.reversed)
                                        ui.selectEpisode(if (ui.reversed) entries.lastIndex else 0)
                                        ui.focus(key, focusMemory)
                                    }, modifier, icon = if (ui.reversed) "sort-asc" else "sort-desc")
                                    "detail:locate" -> if (progressLine != null && progressIndex >= 0) {
                                        TvAction("定位上次观看", {
                                            ui.markUserInteraction()
                                            if (progressLine.id != lineId) {
                                                ui.bind(detail.item.id, progressLine.id)
                                                onSelectLine(progressLine.id)
                                            }
                                            ui.selectEpisode(progressIndex)
                                            ui.focus(onlineEpisodeKey(progressLine.id, progressLine.entries[progressIndex], progressIndex), focusMemory)
                                        }, modifier, icon = "history")
                                    }
                                    "detail:full-name" -> TvAction("完整名称", { ui.markUserInteraction(); entryInfoDialog = true },
                                        modifier, icon = "info")
                                }
                            }
                        }
                    }
                    OnlineEpisodeContext(cacheMessage.ifBlank { contextText },
                        if (cacheMessage.isNotBlank()) null else if (selected == null) activeTask?.state else selectedTask?.state,
                        if (pageReady) positions.size else 0,
                        if (cacheMessage.isBlank() && viewportWidth.value >= 790f * scale) pageStates else emptySet()) {
                        focusedOverflow = it && cacheMessage.isBlank()
                    }
                }
            }
            if (positions.isEmpty()) item { Status("当前线路暂无播放项，请选择其他线路。") }
            else items(rows, key = { "detail:row:$lineId:${it.first()}" }) { row ->
                Row(Modifier.fillMaxWidth().padding(horizontal = EPISODE_GAP.dp),
                    horizontalArrangement = Arrangement.spacedBy(EPISODE_GAP.dp)) {
                    row.forEach { index ->
                        val entry = entries[index]
                        val key = onlineEpisodeKey(lineId, entry, index)
                        val reason = unavailable(entry)
                        val task = cache?.entryFor(entry.identity)
                        val continuing = entry.identity != null && progress?.identity == entry.identity
                        val description = listOf(entry.label, if (localCache) onlineEpisodeStatus(task) else "",
                            reason, if (continuing) "上次观看" else "").filter(String::isNotBlank).joinToString("，")
                        OnlineEpisodeButton(entry.label, description, reason.isBlank(), continuing, task, pageReady,
                            Modifier.weight(1f).detailFocus(key).height(grid.buttonHeight.dp)
                                .onFocusChanged { if (it.isFocused) ui.selectEpisode(index, key) }) {
                            ui.markUserInteraction()
                            if (reason.isBlank()) onPlay(entry)
                            else { ui.selectEpisode(index, key); entryInfoDialog = true }
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        }
        if (jumpDialog) OnlineEpisodeJumpDialog(entries,
            onJump = { jumpDialog = false; jumpTo(it) },
            onClose = { jumpDialog = false; ui.focus("detail:jump", focusMemory) })
    }
    if (descriptionDialog) TextDialog(detail.item.title,
        if (canReadDescription) listOf(detail.description).filter(String::isNotBlank) + detail.attribution.map { "${it.label}\n${it.url}" }
        else listOfNotNull("来源 · ${detail.source.name}", detail.year.takeIf { it.isNotBlank() }?.let { "年份 · $it" },
            line?.let { "当前线路 · ${it.label}" }),
        onClose = { descriptionDialog = false; ui.focus("detail:more", focusMemory) })
    if (entryInfoDialog) TextDialog(if (detail.item.kind == "tv") "分集信息" else "播放项信息",
        listOf(selectedInfo ?: contextText),
        onClose = { entryInfoDialog = false; ui.focus(ui.lastFocusKey, focusMemory) })
}
