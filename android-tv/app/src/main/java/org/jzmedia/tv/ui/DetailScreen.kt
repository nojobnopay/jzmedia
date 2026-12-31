package org.jzmedia.tv.ui

import org.jzmedia.tv.ui.generated.DesignTokens
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.castActorKey
import org.jzmedia.tv.data.detailBackdropPath
import org.jzmedia.tv.data.detailCastList
import org.jzmedia.tv.data.episodeTitle
import org.jzmedia.tv.data.mediaRatingLabel
import org.jzmedia.tv.data.mediaTitle
import org.jzmedia.tv.data.posterPath
import org.jzmedia.tv.data.rows
import org.jzmedia.tv.data.text
import org.jzmedia.tv.data.watchlistTarget
import org.jzmedia.tv.playback.PlaybackRequest
import org.jzmedia.tv.playback.LocalAutoplay
import org.jzmedia.tv.playback.localAutoplayLabel
import org.jzmedia.tv.playback.playbackTime
import org.jzmedia.tv.playback.resumePosition
import org.json.JSONArray
import org.json.JSONObject

/** Local and online details share a compact heading; only local media supply widescreen artwork. */
@Composable
internal fun DetailHero(
    title: String, metadata: String, synopsis: String,
    modifier: Modifier = Modifier,
    poster: @Composable () -> Unit,
    backdrop: @Composable BoxScope.() -> Unit = {},
    actions: @Composable () -> Unit,
) {
    val gradient = remember { Brush.horizontalGradient(listOf(DesignTokens.SurfaceRaised, DesignTokens.Background)) }
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(DesignTokens.DialogRadius)).background(gradient)) {
        backdrop()
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(22.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            poster()
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (metadata.isNotBlank()) Text(metadata, style = MaterialTheme.typography.labelLarge, color = Muted,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (synopsis.isNotBlank()) Text(synopsis, Modifier.widthIn(max = 640.dp), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                actions()
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun DetailScreen(api: JzApi, route: TvRoute, refresh: Int, memory: FocusMemory, navigate: (TvRoute) -> Unit,
                 play: (PlaybackRequest) -> Unit, onBack: () -> Unit, onProtection: (String, Long) -> Unit = { _, _ -> },
                 mediaLibrary: Long = 0, fromSeason: Boolean = false) {
    var data by remember { mutableStateOf<JSONObject?>(null) }
    var similar by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var error by remember { mutableStateOf("") }
    var similarError by remember { mutableStateOf("") }
    var similarSettled by remember { mutableStateOf(false) }
    var actionError by remember { mutableStateOf("") }
    var actionBusy by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    var page by rememberSaveable { mutableStateOf(0) }
    var selectedVersion by rememberSaveable { mutableStateOf(route.versionId ?: 0L) }
    var seasonVersion by rememberSaveable { mutableStateOf("") }
    var focusedEpisodeId by rememberSaveable { mutableStateOf(0L) }
    var focusAfterLoad by remember { mutableStateOf<String?>(null) }
    var focusTicket by remember { mutableStateOf(0) }
    var requestedFocus by remember { mutableStateOf<String?>(null) }
    var episodeHeaderHeight by remember { mutableStateOf(0) }
    var choosingVersion by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    var confirmWatched by remember(route, refresh) { mutableStateOf(false) }
    var jumpDialog by remember(route, seasonVersion, page, refresh) { mutableStateOf(false) }
    var locating by remember(route, seasonVersion, page, refresh) { mutableStateOf<Int?>(null) }
    var jumpError by remember(route, seasonVersion, page, refresh) { mutableStateOf("") }
    val context = LocalContext.current
    val preference = remember(api, api.viewing?.mode, context) { LocalAutoplay(context, api) }
    var autoNext by remember(preference, refresh) { mutableStateOf(preference.enabled) }
    var textDialog by remember { mutableStateOf<Pair<String, List<String>>?>(null) }
    val scope = rememberCoroutineScope()
    // Keep scroll state while data is reloaded and when returning from a child episode.
    val listState = rememberLazyListState()
    val windowInfo = LocalWindowInfo.current
    val contentWidth = with(LocalDensity.current) { windowInfo.containerSize.width.toDp().value.toInt() } - 80
    val collectionColumns = (contentWidth / 168).coerceAtLeast(1)
    val seasonColumns = seasonGridColumns(contentWidth)
    val episodeColumns = episodeGridColumns(contentWidth - 16)
    val requesters = remember { mutableMapOf<String, FocusRequester>() }
    fun targetModifier(key: String): Modifier {
        val requester = requesters.getOrPut(key) { FocusRequester() }
        return Modifier.focusMemory(memory, key, requester).composed {
            LaunchedEffect(requestedFocus) {
                if (requestedFocus == key) {
                    withFrameNanos { }
                    if (requester.requestFocus(FocusDirection.Enter)) {
                        memory.restored = true
                        requestedFocus = null
                    }
                }
            }
            Modifier
        }
    }
    LaunchedEffect(api, route, refresh, attempt, page, seasonVersion) {
        error = ""; data = null
        try {
            data = api.get(when (route.kind) {
                "movie" -> "/api/movies/${route.id}"
                "show" -> "/api/tv/shows/${route.id}"
                "season" -> localSeasonPath(route, page, seasonVersion)
                "episode" -> "/api/tv/episodes/${route.id}"
                else -> "/api/collections/${route.id}"
            })
            if (route.kind == "movie") {
                val version = detailMovieVersion(route, data!!.rows("versions").map { it.optLong("id") }, selectedVersion)
                if (version == null) error = "匹配的电影版本已不可用，请返回片单重新选择。"
                else selectedVersion = version
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "详情读取失败" }
    }
    LaunchedEffect(api, route, refresh, attempt) {
        similarSettled = false
        similar = emptyList()
        similarError = ""
        if (route.kind != "movie" && route.kind != "show") {
            similarSettled = true
            return@LaunchedEffect
        }
        try {
            similar = api.get(if (route.kind == "movie") "/api/movies/${route.id}/similar?limit=12" else "/api/tv/shows/${route.id}/similar?limit=12").rows()
            similarSettled = true
        }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { similarError = "相关推荐暂时不可用"; similarSettled = true }
    }
    if (error.isNotBlank()) {
        LaunchedEffect(error) { requestedFocus = "retry" }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("影片详情", style = MaterialTheme.typography.headlineMedium)
            Status(error, icon = "error")
            TvAction("重试", { focusAfterLoad = "detail:primary"; attempt++ }, targetModifier("retry"), icon = "refresh")
        }
        return
    }
    val row = data ?: run {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("影片详情", style = MaterialTheme.typography.headlineMedium)
            Status("正在读取详情…", icon = "loading")
        }
        return
    }
    val rowLibrary = row.optLong("media_library_id")
    val watchlist = if (api.supportsLocalWatchlist && (mediaLibrary == 0L || mediaLibrary == rowLibrary)) {
        watchlistTarget(route.kind, route.id, rowLibrary)?.let { rememberWatchlistAction(api, it, refresh) }
    } else null
    val title = when (route.kind) {
        "season" -> "${row.text("show_title")} · ${row.text("name").ifBlank { "第 ${route.season} 季" }}"
        "episode" -> "${row.text("show_title")} · ${episodeTitle(row)}"
        else -> mediaTitle(row)
    }
    val overview = row.text("overview_display").ifBlank { row.text("overview") }
    val versions = row.rows("versions")
    val movieVersion = versions.firstOrNull { it.optLong("id") == selectedVersion }
    val playableId = if (route.kind == "movie") selectedVersion else route.id
    val canPlay = route.kind in listOf("movie", "episode")
    val next = row.optJSONObject("next_episode")
    val offline = knownOffline(row) || (route.kind == "movie" && knownOffline(movieVersion))
    var selectedProgress by remember(api, route, playableId, refresh, attempt) { mutableStateOf<JSONObject?>(null) }
    LaunchedEffect(api, route, playableId, refresh, attempt, offline) {
        if (route.kind == "movie" && playableId > 0 && !offline) {
            selectedProgress = try { api.get("/api/stream/progress?version_id=$playableId&kind=movie") }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }
    val nextOffline = knownOffline(next)
    val seasons = row.rows("seasons")
    val episodeRows = row.rows("episodes")
    val episodes = episodeRows.map { episodeButtonModel(it, versions.size > 1 && seasonVersion.isBlank(), row.optLong("last_played_episode_id")) }
    val focusedEpisode = episodes.firstOrNull { it.id == focusedEpisodeId } ?: episodes.firstOrNull()
    val watched = when (route.kind) {
        "show", "season" -> row.optInt("episode_count") > 0 && row.optInt("watched_count") >= row.optInt("episode_count")
        else -> row.optInt("watched") == 1
    }
    val bulk = route.kind == "season" || route.kind == "show"
    val markLabel = watchedAction(route.kind, watched)
    val canMark = !bulk || row.optInt("episode_count") > 0
    val primaryKey = detailPrimaryFocusKey(route.kind, row, movieVersion)
    fun focusEpisodePage(destination: Int, target: String) {
        focusAfterLoad = target
        if (page == destination) focusTicket++ else page = destination
    }
    // Scope the lookup to this exact response. Switching version/page, closing
    // the dialog or leaving the screen cancels any legacy page reads.
    LaunchedEffect(row, locating) {
        val number = locating ?: return@LaunchedEffect
        jumpError = ""
        try {
            val destination = locateLocalEpisode(row, page, number.takeIf { it >= 0 }) { requestedPage ->
                api.get(localSeasonPath(route, requestedPage, seasonVersion, includeIndex = false))
            }
            if (locating != number || data !== row) return@LaunchedEffect
            if (destination == null) {
                jumpError = if (number < 0) "本季当前版本没有可定位的观看进度。"
                    else "当前列表没有第 $number 集，请检查版本或集号。"
            } else {
                jumpDialog = false
                focusEpisodePage(destination.page, "episode:${destination.id}")
            }
            locating = null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            jumpError = "分集定位失败，请重试。"
            locating = null
        }
    }
    LaunchedEffect(row, similarSettled, similar, focusTicket) {
        // The loading/error header and loaded hero contain different back nodes.
        // Carry the current back focus across that replacement as well as a route restore.
        // 屏幕返回键已取消（遥控器返回由全局 BackHandler 兜底）；残留的 "back"
        // 记忆键（老版本存的）一律落到 primary，不再是有效目标。
        val saved = focusAfterLoad ?: memory.restoreKey.takeUnless { memory.restored } ?: return@LaunchedEffect
        if (!detailFocusReady(saved, similarSettled)) return@LaunchedEffect
        val available = detailFocusKeys(route.kind, row, page, movieVersion) + similar.map { "similar:${it.optLong("id")}" } +
            listOfNotNull("watchlist".takeIf { watchlist != null })
        val target = resolveDetailFocusKey(saved, primaryKey, available, episodes.firstOrNull()?.let { "episode:${it.id}" })
        if (saved.startsWith("episode:") && saved != "episode:first" && saved !in available) {
            jumpError = "分集列表已变化，请重新定位。"
        }
        if (target.startsWith("nav:")) {
            focusAfterLoad = null
            return@LaunchedEffect
        }
        val afterHero = 1 + if (actionError.isBlank()) 0 else 1
        val gridStart = afterHero + 1 // 季、集或合集成员的标题行
        val index = when {
            target.startsWith("season:") -> gridStart + seasons.indexOfFirst { "season:${it.optInt("season")}" == target }.coerceAtLeast(0) / seasonColumns
            target.startsWith("episode:") -> gridStart + episodes.indexOfFirst { "episode:${it.id}" == target }.coerceAtLeast(0) / episodeColumns
            target.startsWith("member:") -> gridStart + row.rows("members").indexOfFirst { "member:${it.optLong("id")}" == target }.coerceAtLeast(0) / collectionColumns
            target.startsWith("cast:") -> {
                // 电影可直接从头图区进入演职员，其他页面各自计算标题和内容行。
                var castIndex = afterHero
                if (route.kind == "show") castIndex += 1 + ((seasons.size + seasonColumns - 1) / seasonColumns) +
                    if (seasons.isEmpty()) 1 else 0
                if (route.kind == "season") {
                    // 选集标题和结束吸顶的空行各占一个 item。
                    castIndex += 2 + ((episodes.size + episodeColumns - 1) / episodeColumns)
                    if (page > 0 || row.optBoolean("has_more")) castIndex++
                }
                if (route.kind == "episode") castIndex += 1
                if (route.kind == "collection") {
                    val members = row.rows("members")
                    castIndex += 1 + ((members.size + collectionColumns - 1) / collectionColumns) +
                        if (members.isEmpty()) 1 else 0
                }
                val extras = row.rows("extras")
                if (extras.isNotEmpty()) castIndex += 1 + extras.size
                castIndex
            }
            target in setOf("play", "restart", "version", "overview", "watchlist", "more", "autoplay") -> 0
            target.startsWith("season-tool:") -> afterHero
            else -> null
        }
        withFrameNanos { }
        // CastWall restores its own focused card as soon as the saved row is composed.
        if (target.startsWith("cast:") && memory.restored) return@LaunchedEffect
        // The late recommendation row can appear after the saved scroll position
        // was clamped to the shorter detail-only list. Make its focus target real.
        val restoredIndex = if (target.startsWith("similar:")) (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0) else index
        if (restoredIndex != null && listState.layoutInfo.visibleItemsInfo.none { it.index == restoredIndex }) listState.scrollToItem(restoredIndex)
        requestedFocus = target
        focusAfterLoad = null
    }
    fun markWatched() {
        if (!canMark || actionBusy) return
        actionBusy = true; actionError = ""
        scope.launch {
            try {
                if (route.kind == "movie") api.patch("/api/movies/${route.id}", JSONObject().put("watched", !watched))
                else api.post(when (route.kind) {
                    "show" -> "/api/tv/shows/${route.id}/watched"
                    "season" -> "/api/tv/shows/${route.id}/seasons/${route.season}/watched"
                    else -> "/api/tv/episodes/${route.id}/watched"
                }, JSONObject().put("watched", !watched))
                focusAfterLoad = "more"; attempt++
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { actionError = e.message ?: "观看状态保存失败" }
            finally { actionBusy = false }
        }
    }
    fun requestMarkWatched() {
        if (bulk) confirmWatched = true else markWatched()
    }
    val parentScrollSpec = LocalBringIntoViewSpec.current
    val focusMargin = with(LocalDensity.current) { 16.dp.toPx() }
    val scrollSpec = remember(parentScrollSpec, focusMargin, route.kind, episodeHeaderHeight) {
        if (route.kind !in listOf("show", "season")) parentScrollSpec else object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float {
                if (route.kind == "season") {
                    // Keep the compact hero in view until scrolling is necessary.
                    // Only episode buttons must stay below the pinned context.
                    return seasonFocusScrollDistance(offset, size, containerSize, episodeHeaderHeight.toFloat(),
                        focusMargin, memory.key.startsWith("episode:"))
                }
                // TV's default pivot can place a tall card flush with the viewport
                // bottom. Include its focused scale when choosing the scroll target.
                val margin = minOf(focusMargin, ((containerSize - size) / 2f).coerceAtLeast(0f))
                return parentScrollSpec.calculateScrollDistance(offset - margin, size + margin * 2, containerSize)
            }
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides scrollSpec) {
        LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 32.dp)) {
            item(key = "hero") {
                val posterWidth = if (contentWidth < 700) 104.dp else 144.dp
                val metadata = listOf(row.text("year").ifBlank { row.text("show_year") }.takeUnless { it == "0" }.orEmpty(),
                    row.text("origin_country_name"), mediaRatingLabel(row), row.text("library_name"))
                    .filter(String::isNotBlank).joinToString(" · ")
                DetailHero(title, metadata, overview,
                    modifier = Modifier.onFocusChanged { if (it.hasFocus) scope.launch { listState.scrollToItem(0) } },
                    backdrop = { DetailBackdrop(api, detailBackdropPath(route.kind, row, route.id), Modifier.matchParentSize()) },
                    poster = {
                        Box {
                            Poster(api, posterPath(row), title, Modifier.width(posterWidth).height(posterWidth * 1.5f),
                                fallbackPosterPath = detailFallbackPoster(row))
                            if (watched) WatchedBadge(Modifier.align(Alignment.TopStart).padding(5.dp))
                        }
                    },
                ) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (canPlay) {
                            val label = when {
                                offline -> "文件离线"
                                route.kind == "movie" -> moviePlayLabel(selectedProgress)
                                else -> "播放 / 继续观看"
                            }
                            TvAction(label, { if (!offline) play(PlaybackRequest(route.kind, playableId, title, true)) },
                                targetModifier("play"), enabled = !offline, icon = if (offline) "error" else "play", primary = true)
                        }
                        if (next != null && route.kind in listOf("show", "season")) {
                            val label = episodeTitle(next).substringBefore("  ")
                            val hasProgress = (next.optJSONObject("progress")?.optDouble("position") ?: next.optDouble("_pos")) > 0
                            TvAction(if (nextOffline) "$label · 离线" else "${if (hasProgress) "继续观看" else "播放"} · $label", {
                                if (!nextOffline) play(PlaybackRequest("episode", next.optLong("id"), "${row.text("show_title").ifBlank { title }} · ${episodeTitle(next)}", true))
                            }, targetModifier("play"), enabled = !nextOffline, icon = if (nextOffline) "error" else "play", primary = true)
                        }
                        if (route.kind == "movie" && versions.size > 1)
                            TvAction("版本：${versionLabel(movieVersion ?: JSONObject().put("id", selectedVersion))}", { choosingVersion = true },
                                targetModifier("version").widthIn(max = 240.dp), icon = "collections")
                        if (route.kind == "season" && versions.size > 1)
                            TvAction(if (seasonVersion.isBlank()) "全部版本" else "版本 $seasonVersion", { choosingVersion = true }, targetModifier("version"), icon = "collections")
                        if (canPlay) TvAction("从头开始", {
                            if (!offline) play(PlaybackRequest(route.kind, playableId, title, false))
                        }, targetModifier("restart"), enabled = !offline, icon = "replay")
                        if (route.kind == "episode" || bulk && canMark) {
                            TvAction(localAutoplayLabel(autoNext), {
                                autoNext = !autoNext
                                preference.enabled = autoNext
                            }, targetModifier("autoplay"), selected = autoNext, icon = "next")
                        }
                        if (watchlist != null) TvAction(watchlist.label, watchlist.activate, targetModifier("watchlist"),
                            selected = watchlist.saved, icon = "heart")
                        if (overview.isNotBlank()) TvAction("完整简介", { textDialog = "剧情简介" to listOf(overview) }, targetModifier("overview"), icon = "info")
                        TvAction(if (actionBusy) "保存中…" else "更多操作", { moreOpen = true }, targetModifier("more"), enabled = !actionBusy, icon = if (actionBusy) "loading" else "more")
                    }
                    watchlist?.error?.takeIf(String::isNotBlank)?.let { Text(it, color = DesignTokens.Error) }
                    if (offline || (route.kind in listOf("show", "season") && next != null && nextOffline))
                        Text("此文件目前离线，请选择其它分集或版本", color = DesignTokens.Error)
                }
            }
            if (actionError.isNotBlank()) item(key = "action-error") { Status(actionError, ::requestMarkWatched) }
            if (route.kind == "show") {
                item(key = "season-heading") { SectionHeading("选季", "已看 ${row.optInt("watched_count")}/${row.optInt("episode_count")} 个文件") }
                seasonGrid(api, seasons, posterPath(row), seasonColumns, ::targetModifier) { number -> navigate(TvRoute("season", route.id, number, title)) }
                if (seasons.isEmpty()) item { Status("暂时没有已入库的分集") }
            }
            if (route.kind == "season") {
                stickyHeader(key = "episode-heading") {
                    Column(Modifier.fillMaxWidth().onSizeChanged { episodeHeaderHeight = it.height }
                        .background(MaterialTheme.colorScheme.background).padding(vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("选集", style = MaterialTheme.typography.headlineSmall)
                            Text(seasonPageSummary(row, page, seasonVersion), color = Muted, maxLines = 2,
                                modifier = Modifier.widthIn(max = (contentWidth * .32f).dp))
                            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (page > 0 || row.optBoolean("has_more")) {
                                    TvAction("上一页", {
                                        focusEpisodePage(page - 1, if (page > 1) "season-tool:previous" else "episode:first")
                                    }, targetModifier("season-tool:previous"), enabled = page > 0, icon = "chevron-left")
                                    TvAction("下一页", {
                                        val more = row.optInt("total") > (page + 2) * LOCAL_EPISODE_PAGE_SIZE
                                        focusEpisodePage(page + 1, if (more) "season-tool:next" else "episode:first")
                                    }, targetModifier("season-tool:next"), enabled = row.optBoolean("has_more"), icon = "chevron-right")
                                }
                                if (row.optInt("total") > 1) TvAction("跳至集数", {
                                    jumpError = ""; locating = null; jumpDialog = true
                                }, targetModifier("season-tool:jump"), icon = "keyboard")
                                if (seasonHasLast(row)) TvAction("定位上次观看", {
                                    if (locating == null) locating = -1
                                }, targetModifier("season-tool:last"), icon = "history")
                            }
                        }
                        val description = when {
                            !jumpDialog && locating != null -> "正在定位上次观看…"
                            !jumpDialog && jumpError.isNotBlank() -> jumpError
                            else -> focusedEpisode?.description ?: "暂时没有已入库的分集"
                        }
                        Text(description, color = Muted, fontSize = 16.sp, lineHeight = 22.sp,
                            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 8.dp))
                    }
                }
                episodeGrid(episodes, episodeColumns, ::targetModifier, { focusedEpisodeId = it; jumpError = "" }, { navigate(TvRoute("episode", it)) })
                if (page > 0 || row.optBoolean("has_more")) item(key = "episode-pages") {
                    Row(horizontalArrangement = Arrangement.spacedBy(18.dp), modifier = Modifier.padding(8.dp)) {
                        if (page > 0) TvAction("上一页", { focusAfterLoad = "episode:first"; page-- }, targetModifier("previous-page"), icon = "back")
                        if (row.optBoolean("has_more")) TvAction("下一页", { focusAfterLoad = "episode:first"; page++ }, targetModifier("next-page"), icon = "forward")
                    }
                }
                // End the pinned selection context before the synopsis and cast.
                stickyHeader(key = "episode-context-end") { Row(Modifier.height(0.dp)) {} }
            }
            if (route.kind == "episode") item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                    if (fromSeason) item { TvAction("返回选集", onBack, targetModifier("return-season"), icon = "back") }
                    row.optJSONObject("previous_episode")?.let { previous -> item { TvAction("上一集", { navigate(TvRoute("episode", previous.optLong("id"))) }, targetModifier("previous-episode"), icon = "previous") } }
                    next?.let { following ->
                        item { TvAction(if (nextOffline) "下一集 · 离线" else "下一集", {
                            navigate(TvRoute("episode", following.optLong("id")))
                        }, targetModifier("next-episode"), icon = "next") }
                        if (!nextOffline) item { TvAction("播放下一集", {
                            play(PlaybackRequest("episode", following.optLong("id"), episodeTitle(following)))
                        }, targetModifier("play-next-episode"), icon = "play") }
                    }
                    item { TvAction("查看整剧", { navigate(TvRoute("show", row.optLong("show_id"))) }, targetModifier("show"), icon = "tv") }
                }
            }
            if (route.kind == "collection") {
                item { Text("${row.optInt("member_count")} 部影片", color = Muted) }
                val members = row.rows("members")
                items(members.chunked(collectionColumns), key = { "members:${it.first().optLong("id")}" }) { group ->
                    Row(horizontalArrangement = Arrangement.spacedBy(18.dp), modifier = Modifier.padding(8.dp)) {
                        group.forEach { member ->
                            MediaCard(api, member, { navigate(TvRoute("movie", member.optLong("id"))) }, targetModifier("member:${member.optLong("id")}"))
                        }
                    }
                }
                if (members.isEmpty()) item { Status("合集中还没有影片") }
            }
            if (row.rows("extras").isNotEmpty()) {
                item { SectionHeading("花絮与特别内容") }
                items(row.rows("extras"), key = { "extra:${it.optLong("id")}" }) { extra ->
                    TvAction("${extra.text("label").ifBlank { "花絮" }} · ${mediaTitle(extra)}", {
                        if (!knownOffline(extra)) play(PlaybackRequest("extra", extra.optLong("id"), mediaTitle(extra), true))
                    }, targetModifier("extra:${extra.optLong("id")}").fillMaxWidth(), enabled = !knownOffline(extra), icon = "play", fillContent = true)
                }
            }
            val cast = detailCastList(route.kind, row)
            if (cast.isNotEmpty()) item(key = "cast") {
                // 卡片墙与“库中相关推荐”同列宽：占满整列横滚，不套 720dp 文字限宽。
                CastWall(api, cast, row.text("original_language"), memory, { person ->
                    navigate(TvRoute("actor-works",
                        title = person.text("name").ifBlank { "演员作品" },
                        actorKey = castActorKey(person)))
                }, Modifier.padding(top = 8.dp))
            }
            if (row.rows("collections").isNotEmpty()) item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SectionHeading("所属合集")
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(8.dp)) {
                        items(row.rows("collections"), key = { it.optLong("id") }) { collection ->
                            TvAction(collection.text("name"), { navigate(TvRoute("collection", collection.optLong("id"))) }, targetModifier("collection:${collection.optLong("id")}"))
                        }
                    }
                }
            }
            if (similar.isNotEmpty()) item { MediaRail("库中相关推荐", similar, api, memory, "similar") { navigate(TvRoute(route.kind, it.optLong("id"))) } }
            if (similarError.isNotBlank()) item { Status(similarError, { attempt++ }) }
        }
    }
    if (jumpDialog) EpisodeJumpDialog(jumpError, locating != null, onEdit = { jumpError = "" },
        onJump = { number -> if (locating == null) locating = number },
        onClose = {
            locating = null
            jumpDialog = false
            jumpError = ""
            focusEpisodePage(page, "season-tool:jump")
        })
    if (choosingVersion) {
        val choices = if (route.kind == "movie") versions.map { it.optLong("id").toString() to versionLabel(it) }
            else listOf("" to "全部版本") + versions.map { it.optInt("version").toString() to seasonVersionLabel(it) }
        ChoiceDialog("选择版本", choices, if (route.kind == "movie") selectedVersion.toString() else seasonVersion, { choosingVersion = false }) { chosen ->
            if (route.kind == "movie") selectedVersion = chosen.toLong() else if (seasonVersion != chosen) {
                focusAfterLoad = "episode:first"; seasonVersion = chosen; page = 0
            }
            choosingVersion = false
        }
    }
    if (confirmWatched) {
        val warning = if (watched) "所有版本的已看标记都将清除。" else "所有版本的观看断点都将清除，无法恢复。"
        ChoiceDialog("$markLabel？$warning", listOf("cancel" to "取消", "confirm" to markLabel),
            "cancel", { confirmWatched = false }) { chosen ->
            confirmWatched = false
            if (chosen == "confirm") markWatched()
        }
    }
    if (moreOpen) {
        val choices = (if (route.kind != "collection" && canMark) listOf("watched" to markLabel) else emptyList()) +
            (if (api.viewing != null && api.viewing?.mode != "children" && route.kind in listOf("movie", "show", "season", "episode"))
                listOf("protection" to "内容可见性") else emptyList()) +
            listOf("refresh" to "刷新资料")
        ChoiceDialog("更多操作", choices, choices.first().first, { moreOpen = false }) { chosen ->
            moreOpen = false
            when (chosen) {
                "watched" -> requestMarkWatched()
                "refresh" -> { focusAfterLoad = "more"; attempt++ }
                "protection" -> {
                    val kind = if (route.kind == "movie") "movie" else "show"
                    val id = if (route.kind == "episode") row.optLong("show_id") else route.id
                    if (id > 0) onProtection(kind, id)
                }
            }
        }
    }
    textDialog?.let { (heading, lines) -> TextDialog(heading, lines) { textDialog = null } }
}

internal fun moviePlayLabel(progress: JSONObject?): String {
    if (progress == null) return "播放"
    val position = resumePosition(progress.optDouble("position", 0.0), progress.optDouble("duration", 0.0))
    return if (position > 0) "从 ${playbackTime(position)} 继续" else "播放影片"
}

/** Only explicit server knowledge blocks playback; omitted legacy fields remain compatible. */
internal fun knownOffline(row: JSONObject?): Boolean = row != null &&
    (!row.optBoolean("exists", true) || row.optInt("missing") == 1)

/** A matched edition must still belong to this movie when its detail opens or refreshes. */
internal fun detailMovieVersion(route: TvRoute, versions: List<Long>, selected: Long): Long? = when {
    selected in versions -> selected
    route.versionId != null -> null
    else -> versions.firstOrNull() ?: route.id
}

internal fun detailFallbackPoster(row: JSONObject): String =
    posterPath(JSONObject().put("poster_path", row.text("show_poster")))

internal fun seasonFocusScrollDistance(offset: Float, size: Float, viewport: Float, headerHeight: Float,
                                       focusMargin: Float, episodeFocused: Boolean): Float {
    val reserved = if (episodeFocused) headerHeight.coerceIn(0f, (viewport - size).coerceAtLeast(0f)) else 0f
    val margin = focusMargin.coerceIn(0f, ((viewport - reserved - size) / 2f).coerceAtLeast(0f))
    val top = reserved + margin
    val bottom = viewport - margin
    val end = offset + size
    return when {
        offset >= top && end <= bottom -> 0f
        offset < top && end > bottom -> 0f // An oversized target already spans the available viewport.
        offset < top -> offset - top
        else -> end - bottom
    }
}

internal fun detailFocusReady(saved: String, recommendationsSettled: Boolean): Boolean =
    !saved.startsWith("similar:") || recommendationsSettled

internal fun resolveDetailFocusKey(saved: String, primary: String, available: Set<String>, firstEpisode: String?): String = when {
    saved == "episode:first" -> firstEpisode ?: "more"
    saved == "detail:primary" || (saved !in available && !saved.startsWith("nav:")) -> primary
    else -> saved
}

internal fun detailPrimaryFocusKey(kind: String, row: JSONObject, movieVersion: JSONObject? = null): String {
    if (kind in listOf("movie", "episode")) {
        if (!knownOffline(row) && !knownOffline(movieVersion)) return "play"
        return if (kind == "movie" && row.rows("versions").size > 1) "version" else "more"
    }
    val next = row.optJSONObject("next_episode")
    if (kind in listOf("show", "season") && next != null && !knownOffline(next)) return "play"
    if (kind == "show") {
        val seasons = row.rows("seasons")
        val current = seasons.firstOrNull { next != null && it.optInt("season") == next.optInt("season") }
            ?: seasons.firstOrNull { it.optBoolean("has_partial") }
            ?: seasons.firstOrNull { !it.optBoolean("done") } ?: seasons.firstOrNull()
        return current?.let { "season:${it.optInt("season")}" } ?: "more"
    }
    if (kind == "season") {
        val episodes = row.rows("episodes")
        val current = episodes.firstOrNull { !knownOffline(it) && it.optInt("watched") != 1 }
            ?: episodes.firstOrNull { !knownOffline(it) } ?: episodes.firstOrNull()
        return current?.let { "episode:${it.optLong("id")}" } ?: "more"
    }
    return row.rows("members").firstOrNull()?.let { "member:${it.optLong("id")}" } ?: "more"
}

internal fun detailFocusKeys(kind: String, row: JSONObject, page: Int, movieVersion: JSONObject? = null): Set<String> = buildSet {
    add("more")
    if (kind in listOf("movie", "episode") && !knownOffline(row) && !knownOffline(movieVersion)) addAll(listOf("play", "restart"))
    if (kind in listOf("show", "season") && row.optJSONObject("next_episode")?.let { !knownOffline(it) } == true) add("play")
    if (kind in listOf("movie", "season") && row.rows("versions").size > 1) add("version")
    if (kind == "episode" || kind in listOf("show", "season") && row.optInt("episode_count") > 0) add("autoplay")
    if (kind == "show") row.rows("seasons").forEach { add("season:${it.optInt("season")}") }
    if (kind == "season") {
        row.rows("episodes").forEach { add("episode:${it.optLong("id")}") }
        if (page > 0) addAll(listOf("previous-page", "season-tool:previous"))
        if (row.optBoolean("has_more")) addAll(listOf("next-page", "season-tool:next"))
        if (row.optInt("total") > 1) add("season-tool:jump")
        if (seasonHasLast(row)) add("season-tool:last")
    }
    if (kind == "episode") {
        add("show")
        add("return-season")
        if (row.optJSONObject("previous_episode") != null) add("previous-episode")
        row.optJSONObject("next_episode")?.let {
            add("next-episode")
            if (!knownOffline(it)) add("play-next-episode")
        }
    }
    if (kind == "collection") row.rows("members").forEach { add("member:${it.optLong("id")}") }
    if (row.text("overview_display").ifBlank { row.text("overview") }.isNotBlank()) add("overview")
    row.rows("extras").filterNot(::knownOffline).forEach { add("extra:${it.optLong("id")}") }
    row.rows("collections").forEach { add("collection:${it.optLong("id")}") }
    detailCastList(kind, row).forEach { add("cast:${castActorKey(it)}") }
}

private fun versionLabel(row: JSONObject): String = listOf(row.text("edition"), row.text("spec"), row.text("file_path").substringAfterLast('/'))
    .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "版本 ${row.optLong("id")}" }
