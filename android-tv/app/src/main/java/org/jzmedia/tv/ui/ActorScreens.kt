package org.jzmedia.tv.ui

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import org.jzmedia.tv.data.ApiException
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.RecentActor
import org.jzmedia.tv.data.SearchHistoryStore
import org.jzmedia.tv.data.actorAvatarPath
import org.jzmedia.tv.data.actorWorkSummary
import org.jzmedia.tv.data.actorWorksPath
import org.jzmedia.tv.data.castAvatarPath
import org.jzmedia.tv.data.rows
import org.jzmedia.tv.data.text
import org.json.JSONObject

@Composable
internal fun ActorCard(api: JzApi, actor: JSONObject, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val name = actor.text("name").ifBlank { "未知演员" }
    val summary = actorWorkSummary(actor)
    Button(onClick, modifier.fillMaxWidth().heightIn(min = 76.dp).semantics { contentDescription = "$name · $summary" },
        contentPadding = PaddingValues(8.dp), shape = tvButtonShape(), scale = tvButtonScale(),
        colors = tvButtonColors()) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Poster(api, actorAvatarPath(actor), name, Modifier.width(44.dp).height(56.dp), placeholderIcon = "person", showPlaceholderLabel = false)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(summary, style = MaterialTheme.typography.labelSmall, color = LocalContentColor.current.copy(alpha = .72f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun ActorWorksScreen(api: JzApi, library: Long, route: TvRoute, memory: FocusMemory,
                     navigate: (TvRoute) -> Unit, back: () -> Unit) {
    var kind by rememberSaveable { mutableStateOf("all") }
    var page by rememberSaveable { mutableStateOf(0) }
    var data by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf("") }
    var attempt by remember { mutableStateOf(0) }
    var resetResults by remember { mutableStateOf(false) }
    var focusResults by remember { mutableStateOf(false) }
    // 网页人物页同款：头像+简介+作品。简介仅 tmdb: key 经 persons 接口取，
    // name: key 无简介可取（简介区直接隐藏）；头像简介缺失不挡作品。
    var person by remember { mutableStateOf<JSONObject?>(null) }
    var bioOpen by remember { mutableStateOf(false) }
    val grid = rememberPosterGridState()
    val firstResult = remember { FocusRequester() }
    val scopeAllButton = remember { FocusRequester() }
    val previousButton = remember { FocusRequester() }
    val retryButton = remember { FocusRequester() }
    val context = LocalContext.current
    val history = remember(context, api) {
        if (api.viewing?.mode == "private") api.privateHistory
        else SearchHistoryStore(context.applicationContext, api.viewing?.mode ?: "normal")
    }
    val rows = data?.rows().orEmpty()
    LaunchedEffect(api, library, route.actorKey, kind, page, attempt) {
        data = null; error = ""
        try {
            val response = api.get(actorWorksPath(route.actorKey, kind, library, page))
            coroutineContext.ensureActive()
            data = response
            val actorName = response.optJSONObject("actor")?.text("name").orEmpty().ifBlank { route.title }
            history.recordActor(api.baseUrl, library, RecentActor(route.actorKey, actorName))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            coroutineContext.ensureActive()
            error = if (e is ApiException && e.status == 404)
                "演员资料已失效，或服务器尚不支持演员作品。请返回重新选择；旧版服务器请先更新。"
            else e.message ?: "演员作品读取失败，请重试"
        }
    }
    LaunchedEffect(data, error) {
        if (memory.leaving) return@LaunchedEffect
        val restoringResult = !memory.restored && memory.restoreKey.startsWith("work:")
        if (error.isNotBlank()) {
            if (focusResults || restoringResult) {
                withFrameNanos { }
                if (retryButton.requestFocus(FocusDirection.Enter)) memory.restored = true
            }
            focusResults = false
            return@LaunchedEffect
        }
        if (data == null) return@LaunchedEffect
        val savedIndex = rows.indexOfFirst { "work:${it.text("kind")}:${it.optLong("id")}" == memory.restoreKey }
        if (restoringResult && savedIndex >= 0 && !focusResults && !resetResults) {
            withFrameNanos { }
            if (!memory.restored) grid.revealPoster(savedIndex)
        } else if (focusResults || resetResults || restoringResult) {
            if (rows.isNotEmpty()) grid.list.scrollToItem(0)
            withFrameNanos { }
            if (focusResults || restoringResult) {
                val target = if (rows.isNotEmpty()) firstResult else if (page > 0) previousButton else scopeAllButton
                if (target.requestFocus(FocusDirection.Enter)) memory.restored = true
            }
        }
        resetResults = false; focusResults = false
    }
    fun turnPage(next: Int) { if (next != page) { data = null; error = ""; page = next; focusResults = true } }
    LaunchedEffect(api, route.actorKey, route.title) {
        person = null
        val key = route.actorKey
        if (!key.startsWith("tmdb:")) return@LaunchedEffect
        val tid = key.removePrefix("tmdb:").toLongOrNull()?.takeIf { it > 0 } ?: return@LaunchedEffect
        try {
            // 网页点击进人物页同款：本地先读，无档先建档，简介空再后台补。
            var p: JSONObject? = try { api.get("/api/persons/$tid") }
            catch (e: ApiException) { if (e.status == 404) null else throw e }
            coroutineContext.ensureActive()
            if (p == null) {
                api.post("/api/persons/ensure", JSONObject().put("tmdb_id", tid).put("name", route.title))
                coroutineContext.ensureActive()
                p = try { api.get("/api/persons/$tid") }
                catch (e: ApiException) { if (e.status == 404) null else throw e }
                coroutineContext.ensureActive()
            }
            person = p
            if (p != null && p.optString("biography").isBlank()) {
                try { person = api.post("/api/persons/$tid/refresh", JSONObject()) }
                catch (e: Exception) { Log.d("JzActor", "person bio refresh unavailable: ${e.message}") }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { Log.d("JzActor", "person header unavailable: ${e.message}") }
    }
    val actor = data?.optJSONObject("actor")
    val name = actor?.text("name").orEmpty().ifBlank { route.title.ifBlank { "演员作品" } }
    val avatar = actor?.let(::actorAvatarPath).orEmpty().ifBlank { person?.let(::castAvatarPath).orEmpty() }
    val bio = person?.text("biography").orEmpty().trim()
    if (bioOpen && bio.isNotBlank()) TextDialog("人物简介", listOf(bio)) { bioOpen = false }

    PosterGrid(grid, rows.isNotEmpty(), header = {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            if (avatar.isNotBlank()) CastAvatar(api, avatar, name, Modifier.size(if (bio.isBlank()) 56.dp else 76.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.headlineMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(data?.let { "本库 ${it.optInt("total")} 部作品 · 第 ${page + 1} 页" } ?: "本库作品",
                            color = Muted, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (bio.isNotBlank()) TvAction("完整简介", { bioOpen = true },
                        Modifier.focusMemory(memory, "works-bio"), icon = "info")
                    listOf("all" to "全部", "movie" to "电影", "show" to "电视剧").forEach { (value, label) ->
                        TvAction(label, {
                            if (kind != value || page != 0) {
                                kind = value; page = 0; data = null; error = ""; resetResults = true; focusResults = false
                            }
                        }, Modifier.focusMemory(memory, "works-scope:$value", if (value == "all") scopeAllButton else null), selected = kind == value)
                    }
                }
                if (bio.isNotBlank()) Text(bio, color = Muted, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }) { columns ->
        when {
            error.isNotBlank() -> item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Status(error, icon = "error")
                    TvAction("重试", { focusResults = true; attempt++ }, Modifier.focusMemory(memory, "retry-works", retryButton), icon = "refresh")
                }
            }
            data == null -> item { Status("正在读取演员作品…", icon = "loading") }
            rows.isEmpty() -> item { Status(if (page > 0) "这一页已没有作品，请返回上一页。" else "当前媒体库中没有这一类型的作品。") }
            else -> posterRows(rows, columns, { row -> "${row.text("kind")}:${row.optLong("id")}" }) { index, row ->
                val resultKind = row.text("kind")
                MediaCard(api, row, { navigate(TvRoute(resultKind, row.optLong("id"))) },
                    Modifier.weight(1f).focusMemory(memory, "work:$resultKind:${row.optLong("id")}", if (index == 0) firstResult else null),
                    listOf(if (resultKind == "show") "电视剧" else "电影", row.text("year")).filter { it.isNotBlank() }.joinToString(" · "))
            }
        }
        if (page > 0 || data?.optBoolean("has_more") == true) item {
            Row(Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                if (page > 0) TvAction("上一页", { turnPage(page - 1) }, Modifier.focusMemory(memory, "previous-works", previousButton), icon = "back")
                if (data?.optBoolean("has_more") == true) TvAction("下一页", { turnPage(page + 1) }, Modifier.focusMemory(memory, "next-works"), icon = "forward")
            }
        }
    }
}
