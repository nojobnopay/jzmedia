package org.jzmedia.tv.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import org.jzmedia.tv.data.LiveChannel
import org.jzmedia.tv.data.LiveOfficialPage
import org.jzmedia.tv.data.LiveQuality
import org.jzmedia.tv.playback.LivePlaybackController
import org.jzmedia.tv.playback.LivePlaybackState
import org.jzmedia.tv.playback.OFFICIAL_GROUP
import org.jzmedia.tv.playback.PlaybackConfirmPress
import org.jzmedia.tv.playback.adjacentLiveChannel
import org.jzmedia.tv.playback.liveGroupChannels
import org.jzmedia.tv.playback.liveGroupPages
import org.jzmedia.tv.playback.liveGroups
import org.jzmedia.tv.ui.generated.DesignTokens

private fun openInBrowser(context: Context, page: LiveOfficialPage): Boolean = try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(page.url)).addCategory(Intent.CATEGORY_BROWSABLE))
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
internal fun TvLivePlayer(controller: LivePlaybackController, onClose: () -> Unit, onPlayingChanged: (Boolean) -> Unit) {
    val state = controller.state
    val context = LocalContext.current
    DisposableEffect(controller) { onDispose { controller.close() } }
    LaunchedEffect(state.playing) { onPlayingChanged(state.playing) }
    LivePlayerContent(state, controller::tune, controller::toggleFavorite, controller::reload, onClose,
        openPage = { openInBrowser(context, it) }) {
        AndroidView(factory = { PlayerView(it).apply {
            player = controller.player
            useController = false
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        } }, modifier = Modifier.fillMaxSize(), update = {
            it.keepScreenOn = state.playing || (state.loading && !state.checking)
        }, onRelease = { it.keepScreenOn = false; it.player = null })
    }
}

private enum class LivePanel { NONE, CHANNELS, SETTINGS }

@Composable
internal fun LivePlayerContent(state: LivePlaybackState,
                               tune: (LiveChannel, LiveQuality, String?) -> Unit,
                               favorite: (LiveChannel) -> Unit, reload: () -> Unit,
                               close: () -> Unit, openPage: (LiveOfficialPage) -> Boolean,
                               video: @Composable () -> Unit = {}) {
    val channel = state.channel
    val needsAction = state.error != null || state.checking
    val hasPages = state.officialPages.isNotEmpty()
    val groups = if (hasPages) liveGroups + OFFICIAL_GROUP else liveGroups
    var panel by remember(channel == null && !hasPages) { mutableStateOf(LivePanel.NONE) }
    var group by remember(hasPages) { mutableStateOf(liveGroups.first()) }
    var query by remember { mutableStateOf("") }
    var draft by remember { mutableStateOf<String?>(null) }
    var digits by remember { mutableStateOf("") }
    var toast by remember { mutableStateOf("") }
    var banner by remember { mutableStateOf(true) }
    val focus = remember { FocusRequester() }
    val primaryAction = remember { FocusRequester() }
    val confirm = remember { PlaybackConfirmPress() }
    val focusedChannels = remember { mutableMapOf<String, String>() }
    val choices = remember(state.channels, group, query) { liveGroupChannels(state.channels, group, query) }
    val pages = remember(state.officialPages, group, query) { liveGroupPages(state.officialPages, group, query) }
    var pendingPage by remember(pages) { mutableStateOf<LiveOfficialPage?>(null) }
    fun showPages() {
        group = OFFICIAL_GROUP
        panel = LivePanel.CHANNELS
    }
    fun open(page: LiveOfficialPage) {
        pendingPage = null
        digits = ""
        if (openPage(page)) close() // Stop playback even if the browser does not cover the whole TV.
        else toast = "无法打开浏览器，请在手机或电脑上打开 JZMedia 的官网直播。"
    }
    fun choosePage(page: LiveOfficialPage) {
        if (page.customHost == null) return open(page)
        digits = ""
        toast = ""
        pendingPage = page
    }
    fun select(next: LiveChannel, mode: LiveQuality = state.quality, line: String? = null) {
        panel = LivePanel.NONE
        digits = ""
        toast = ""
        focusedChannels[group] = next.id
        tune(next, mode, line)
    }
    fun submitNumber() {
        val next = state.channels.firstOrNull { it.number == digits.toIntOrNull() }
        if (next == null || !next.available) {
            toast = if (next == null) "没有频道 $digits" else "${next.name} 暂无可用线路"
            digits = ""
        } else {
            group = liveGroups.first()
            select(next)
        }
    }
    fun step(direction: Int) {
        val rows = if (choices.any { it.id == state.selected }) choices else state.channels
        adjacentLiveChannel(rows, state.selected, direction)?.let { if (it.id != state.selected) select(it) }
    }
    LaunchedEffect(digits) { if (digits.isNotEmpty()) { delay(1400); submitNumber() } }
    LaunchedEffect(toast) { if (toast.isNotEmpty()) { delay(2500); toast = "" } }
    LaunchedEffect(state.selected, state.line, state.loading, panel) {
        banner = true
        if (!state.loading) { delay(4500); banner = false }
    }
    LaunchedEffect(panel, needsAction, hasPages) {
        if (panel == LivePanel.NONE) {
            withFrameNanos { }
            if (needsAction) primaryAction.requestFocus() else focus.requestFocus()
        }
    }
    BackHandler {
        when {
            pendingPage != null -> pendingPage = null
            digits.isNotEmpty() -> digits = ""
            panel != LivePanel.NONE -> panel = LivePanel.NONE
            else -> close()
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        val code = key.keyCode
        if (confirm.consume(code, key.action == KeyEvent.ACTION_UP)) return@onPreviewKeyEvent true
        if (key.action != KeyEvent.ACTION_DOWN || draft != null || pendingPage != null ||
            (channel == null && panel == LivePanel.NONE)) return@onPreviewKeyEvent false
        val digit = when (code) {
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> code - KeyEvent.KEYCODE_0
            in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> code - KeyEvent.KEYCODE_NUMPAD_0
            else -> null
        }
        if (digit != null && channel != null) {
            if (key.repeatCount == 0) digits = (digits + digit).takeLast(9)
            return@onPreviewKeyEvent true
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (digits.isNotEmpty()) { confirm.handle(code); submitNumber(); true }
                else if (panel == LivePanel.NONE && state.error == null) {
                    confirm.handle(code); panel = LivePanel.CHANNELS; true
                } else false
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (key.repeatCount == 0) {
                    val left = code == KeyEvent.KEYCODE_DPAD_LEFT
                    panel = when (panel) {
                        LivePanel.NONE -> if (left) LivePanel.CHANNELS else LivePanel.SETTINGS
                        LivePanel.CHANNELS -> {
                            val next = groups.indexOf(group) + if (left) -1 else 1
                            group = groups[(next + groups.size) % groups.size]
                            LivePanel.CHANNELS
                        }
                        LivePanel.SETTINGS -> LivePanel.NONE
                    }
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> {
                if (panel != LivePanel.NONE) false
                else {
                    if (key.repeatCount == 0) step(if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_CHANNEL_UP) -1 else 1)
                    true
                }
            }
            else -> false
        }
    }) {
        video()
        val confirming = pendingPage
        if (panel == LivePanel.NONE) {
            Box(Modifier.fillMaxSize().focusRequester(focus).focusable(enabled = !needsAction))
            if (needsAction) {
                Column(Modifier.align(Alignment.Center).widthIn(max = 540.dp)
                    .background(DesignTokens.Surface, RoundedCornerShape(DesignTokens.CardRadius)).padding(28.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text(channel?.name ?: "电视直播", style = MaterialTheme.typography.headlineMedium)
                    Text(state.error ?: state.message)
                    val offerPages = channel == null && hasPages
                    if (offerPages) TvAction(OFFICIAL_GROUP, ::showPages, Modifier.focusRequester(primaryAction), primary = true)
                    val retryLabel = when {
                        state.checking -> "立即刷新"
                        offerPages -> "刷新频道"
                        else -> "重试"
                    }
                    TvAction(retryLabel, {
                        if (channel == null) reload() else select(channel, line = state.line.takeIf { state.manual })
                    }, if (offerPages) Modifier else Modifier.focusRequester(primaryAction), icon = "refresh")
                    if (channel != null) Text("左键选台 · 右键更换线路 · 返回退出", color = Muted)
                }
            } else if (state.loading || banner) {
                Column(Modifier.align(Alignment.BottomStart).padding(32.dp)
                    .background(DesignTokens.Background.copy(alpha = .9f), RoundedCornerShape(DesignTokens.CardRadius))
                    .padding(horizontal = 22.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    if (channel != null) {
                        Text("${channel.number}   ${channel.name}", style = MaterialTheme.typography.headlineMedium, maxLines = 1,
                            overflow = TextOverflow.Ellipsis)
                        val line = channel.lines.firstOrNull { it.id == state.line }
                        Text(listOfNotNull(channel.group, line?.name, state.resolution.takeIf { it.isNotEmpty() }).joinToString(" · "))
                    }
                    if (state.loading) Text(state.message)
                    if (channel != null) Text("上下换台 · 确定选台 · 右键设置 · 返回退出", color = Muted)
                }
            }
        } else if (confirming != null) {
            ConfirmLivePage(confirming, Modifier.align(Alignment.Center), { open(confirming) }, { pendingPage = null })
        } else if (panel == LivePanel.CHANNELS) {
            key(group, query) {
                LiveChannelPanel(group, choices, pages, state.selected, focusedChannels[group], query,
                    onFocus = { focusedChannels[group] = it }, onSelect = { select(it) }, onSearch = { draft = query },
                    showPages = if (hasPages && group != OFFICIAL_GROUP) ::showPages else null, onPage = ::choosePage,
                    onSettings = { panel = LivePanel.SETTINGS })
            }
        } else if (channel != null) {
            LiveSettings(state, channel, Modifier.align(Alignment.CenterEnd),
                onFavorite = { favorite(channel) }, onTune = { mode, line -> select(channel, mode, line) },
                onReload = { if (state.error != null) panel = LivePanel.NONE; reload() })
        }
        if (digits.isNotBlank() || toast.isNotBlank()) {
            Text(digits.ifBlank { toast }, Modifier.align(Alignment.TopEnd).padding(32.dp)
                .background(DesignTokens.Background.copy(alpha = .88f), RoundedCornerShape(DesignTokens.CardRadius))
                .padding(20.dp), style = MaterialTheme.typography.headlineMedium)
        }
    }
    draft?.let { input ->
        OnlineSearchKeyboardDialog(input, { draft = onlineSearchInput(it) }, onSubmit = {
            query = input.trim()
            draft = null
            group = "搜索"
        }, onClose = { draft = null }, title = "搜索直播频道", fieldName = "频道名称、别名或号码")
    }
}

@Composable
private fun ConfirmLivePage(page: LiveOfficialPage, modifier: Modifier, onOpen: () -> Unit, onCancel: () -> Unit) {
    val requester = remember { FocusRequester() }
    Column(modifier.widthIn(max = 540.dp).fillMaxWidth()
        .background(DesignTokens.Surface, RoundedCornerShape(DesignTokens.CardRadius)).padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(page.name, style = MaterialTheme.typography.headlineMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("打开后将停止当前直播。请确认浏览器要访问的网站。", color = Muted)
        Text(requireNotNull(page.customHost), style = MaterialTheme.typography.titleMedium)
        TvAction("前往官网", onOpen, Modifier.focusRequester(requester), primary = true)
        TvAction("取消", onCancel)
    }
    LaunchedEffect(Unit) { withFrameNanos { }; requester.requestFocus() }
}

@Composable
private fun LiveChannelPanel(group: String, channels: List<LiveChannel>, pages: List<LiveOfficialPage>,
                             playing: String?, lastFocused: String?,
                             query: String, onFocus: (String) -> Unit, onSelect: (LiveChannel) -> Unit,
                             showPages: (() -> Unit)?, onPage: (LiveOfficialPage) -> Unit,
                             onSearch: () -> Unit, onSettings: () -> Unit) {
    val target = remember {
        listOf(lastFocused, playing).firstOrNull { id ->
            channels.any { it.id == id && it.available } || pages.any { it.url == id }
        } ?: channels.firstOrNull { it.available }?.id ?: pages.firstOrNull()?.url
    }
    val requester = remember { FocusRequester() }
    val index = channels.indexOfFirst { it.id == target }.takeIf { it >= 0 }
        ?: pages.indexOfFirst { it.url == target }.takeIf { it >= 0 }?.plus(channels.size) ?: 0
    val list = rememberLazyListState(initialFirstVisibleItemIndex = index.coerceAtLeast(0))
    Column(Modifier.fillMaxHeight().widthIn(max = 380.dp).fillMaxWidth()
        .background(DesignTokens.Background.copy(alpha = .92f)).padding(horizontal = 24.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$group · ${channels.size + pages.size} 个频道", style = MaterialTheme.typography.headlineMedium)
        Text(if (pages.isNotEmpty()) "标有“官网”的频道将在浏览器打开" else "左右切换分类 · 上下选台 · 确定播放", color = Muted)
        TvAction(if (group == "搜索" && query.isNotBlank()) "搜索 · $query" else "搜索频道", onSearch,
            if (target == null) Modifier.focusRequester(requester) else Modifier, maxLines = 1, icon = "search")
        if (showPages != null) TvAction(OFFICIAL_GROUP, showPages)
        if (channels.isEmpty() && pages.isEmpty()) Text(when (group) {
            "搜索" -> if (query.isBlank()) "输入频道名称、别名或号码" else "没有匹配的频道"
            "收藏" -> "在播放设置中收藏常看的频道"
            "最近" -> "播放频道后会出现在这里"
            else -> "此分类还没有频道"
        }, color = Muted)
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, contentPadding = PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(channels, key = { it.id }) { channel ->
                val label = "${channel.number}   ${channel.name}" + when {
                    !channel.available -> " · 暂不可用"
                    channel.favorite -> " · 已收藏"
                    else -> ""
                }
                TvAction(label, { onSelect(channel) }, Modifier.fillMaxWidth()
                    .then(if (target == channel.id) Modifier.focusRequester(requester) else Modifier)
                    .onFocusChanged { if (it.isFocused) onFocus(channel.id) }, selected = channel.id == playing,
                    enabled = channel.available, fillContent = true, focusScale = 1.03f)
            }
            items(pages, key = { it.url }) { page ->
                TvAction("${page.name} · 官网", { onPage(page) }, Modifier.fillMaxWidth()
                    .then(if (target == page.url) Modifier.focusRequester(requester) else Modifier)
                    .onFocusChanged { if (it.isFocused) onFocus(page.url) }, fillContent = true, focusScale = 1.03f)
            }
        }
        if (playing != null) TvAction("播放设置", onSettings, icon = "settings")
    }
    LaunchedEffect(Unit) { withFrameNanos { }; requester.requestFocus() }
}

@Composable
private fun LiveSettings(state: LivePlaybackState, channel: LiveChannel, modifier: Modifier,
                         onFavorite: () -> Unit, onTune: (LiveQuality, String?) -> Unit, onReload: () -> Unit) {
    val requester = remember { FocusRequester() }
    LazyColumn(modifier.fillMaxHeight().widthIn(max = 350.dp).fillMaxWidth()
        .background(DesignTokens.Background.copy(alpha = .92f)), contentPadding = PaddingValues(24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text(channel.name, style = MaterialTheme.typography.headlineMedium)
            Text(state.resolution.ifBlank { "等待画面" }, color = Muted)
        }
        item {
            TvAction(when {
                state.favoritePending -> "正在保存…"
                channel.favorite -> "取消收藏"
                else -> "收藏频道"
            }, onFavorite, Modifier.focusRequester(requester))
            if (state.notice.isNotBlank()) Text(state.notice, color = DesignTokens.Error)
        }
        item { Text("画质偏好", style = MaterialTheme.typography.titleMedium) }
        items(LiveQuality.entries) { quality ->
            TvAction(quality.label, { onTune(quality, null) }, Modifier.fillMaxWidth(),
                selected = quality == state.quality, fillContent = true)
        }
        item { Text("播放线路", style = MaterialTheme.typography.titleMedium) }
        item { TvAction("自动选线", { onTune(state.quality, null) }, Modifier.fillMaxWidth(), selected = !state.manual, fillContent = true) }
        items(channel.lines, key = { "line:${it.id}" }) { line ->
            TvAction(line.name + if (!line.available) " · 暂不可用" else "",
                { onTune(state.quality, line.id) }, Modifier.fillMaxWidth(),
                selected = line.id == state.line, enabled = line.available, fillContent = true)
        }
        item(key = "refresh") {
            TvAction(if (state.refreshing) "正在刷新…" else "刷新频道", onReload, icon = "refresh")
            if (state.catalogNote.isNotBlank()) Text(state.catalogNote, color = Muted)
        }
    }
    LaunchedEffect(Unit) { withFrameNanos { }; requester.requestFocus() }
}
