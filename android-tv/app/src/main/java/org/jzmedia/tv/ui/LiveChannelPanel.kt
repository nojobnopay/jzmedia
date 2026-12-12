package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.LiveChannel
import org.jzmedia.tv.data.LiveOfficialPage
import org.jzmedia.tv.playback.LivePlaybackState
import org.jzmedia.tv.ui.generated.DesignTokens

private const val SEARCH = "搜索"
private val ItemHeight = 44.dp
private val ItemGap = 3.dp

/** Keep browsing positions for the lifetime of the player, including a trip to full screen. */
internal class LiveGuideMemory {
    val focused = mutableMapOf<String, String>()
    val lists = mutableMapOf<String, LazyListState>()
    var searchRequest by mutableIntStateOf(0)
        private set

    fun resetSearch() {
        focused.remove(SEARCH)
        lists.remove(SEARCH)
        searchRequest++
    }
}

@Composable
internal fun LiveChannelPanel(groups: List<String>, group: String, channels: List<LiveChannel>,
                              pages: List<LiveOfficialPage>, state: LivePlaybackState, query: String,
                              memory: LiveGuideMemory, onGroup: (String) -> Unit,
                              onSelect: (LiveChannel) -> Unit, onSearch: () -> Unit,
                              onPage: (LiveOfficialPage) -> Unit, onSettings: () -> Unit) {
    val rail = remember(groups) { (listOf(SEARCH) + groups).associateWith { FocusRequester() } }
    val entry = remember { FocusRequester() }
    val list = memory.lists.getOrPut(group) { LazyListState() }
    var inRail by remember(memory.searchRequest) { mutableStateOf(false) }
    val count = channels.size + pages.size
    var position by remember(group, query) { mutableIntStateOf(0) }
    val target = remember(group, channels, pages, inRail, memory.searchRequest) {
        val saved = memory.focused[group]
        listOfNotNull(saved, state.selected).firstOrNull { id ->
            channels.any { it.id == id && it.available } || pages.any { it.url == id }
        } ?: channels.firstOrNull { it.available }?.id ?: pages.firstOrNull()?.url
    }
    fun enterList() {
        if (target != null) inRail = false
        else if (group == SEARCH) onSearch()
    }
    // Group previews never take focus away from the rail. A saved item can be beyond
    // the composed portion of a long list, particularly after a numeric channel jump.
    LaunchedEffect(group, channels, pages, inRail, memory.searchRequest) {
        if (inRail) return@LaunchedEffect
        if (target == null) {
            rail.getValue(group).requestFocus()
        } else {
            val index = channels.indexOfFirst { it.id == target }.takeIf { it >= 0 }
                ?: (channels.size + pages.indexOfFirst { it.url == target })
            if (list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
            withFrameNanos { }
            entry.requestFocus()
        }
    }

    Row(Modifier.fillMaxHeight().widthIn(max = 464.dp).fillMaxWidth()) {
        Column(Modifier.width(128.dp).fillMaxHeight()
            .background(DesignTokens.Background.copy(alpha = .96f))
            .padding(start = 18.dp, end = 10.dp, top = 16.dp, bottom = 16.dp)
            .onPreviewKeyEvent {
                val event = it.nativeKeyEvent
                if (event.keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) false else {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) enterList()
                    true
                }
            }) {
            fun category(name: String) = Modifier.focusRequester(rail.getValue(name))
                .onFocusChanged {
                    if (it.isFocused) {
                        inRail = true
                        onGroup(name)
                    }
                }
            GuideButton(onSearch, category(SEARCH), selected = group == SEARCH) {
                TvIcon("search", Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(SEARCH, style = MaterialTheme.typography.bodyLarge)
            }
            Column(Modifier.weight(1f).padding(vertical = 10.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(ItemGap)) {
                for (name in groups) {
                    GuideButton({ onGroup(name); enterList() }, category(name), selected = name == group) {
                        Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                    }
                }
            }
            if (state.channel != null) {
                GuideButton(onSettings, Modifier.onFocusChanged { if (it.isFocused) inRail = true }) {
                    TvIcon("settings", Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("设置", style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        Column(Modifier.weight(1f).fillMaxHeight().background(DesignTokens.Surface.copy(alpha = .93f))
            .padding(horizontal = 12.dp, vertical = 16.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = ItemHeight).padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val title = when (group) {
                    SEARCH -> if (query.isBlank()) "搜索频道" else "搜索 · $query"
                    "全部", "央视", "卫视" -> "${group}频道"
                    "最近" -> "最近观看"
                    "收藏" -> "我的收藏"
                    else -> group
                }
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (count > 0) Text(if (inRail || position == 0) "$count 个频道" else "$position / $count",
                    style = MaterialTheme.typography.bodyMedium, color = Muted)
            }
            if (count == 0) {
                Box(Modifier.fillMaxWidth().weight(1f).padding(20.dp), contentAlignment = Alignment.Center) {
                    Text(when (group) {
                        SEARCH -> if (query.isBlank()) "按确定键输入台名或台号" else "没有匹配的频道，按确定键重新搜索"
                        "收藏" -> "全屏时按右键，在播放设置中收藏频道"
                        "最近" -> "看过的频道会出现在这里"
                        else -> "此分类还没有频道"
                    }, style = MaterialTheme.typography.bodyLarge, color = Muted, textAlign = TextAlign.Center)
                }
            } else key(group, query) {
                GuideChannelList(Modifier.weight(1f), channels, pages, list, state, onSelect, onPage) { id, index ->
                    Modifier.then(if (id == target) Modifier.focusRequester(entry) else Modifier)
                        .focusProperties {
                            left = rail.getValue(group)
                            right = FocusRequester.Cancel
                            if (index == 0) up = FocusRequester.Cancel
                            if (index == count - 1) down = FocusRequester.Cancel
                        }
                        .onFocusChanged {
                            if (it.isFocused) {
                                memory.focused[group] = id
                                position = index + 1
                            }
                        }
                }
            }
            Box(Modifier.heightIn(min = ItemHeight).padding(horizontal = 10.dp), contentAlignment = Alignment.CenterStart) {
                Text(when {
                    inRail && group == SEARCH -> "确定键搜索台名或台号"
                    inRail && target == null -> "上下选择分类"
                    inRail -> "上下选分类    右键进入列表"
                    position > channels.size -> "左键选分类    确定键打开官网"
                    else -> "左键选分类    确定键播放"
                }, color = Muted, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun GuideChannelList(modifier: Modifier, channels: List<LiveChannel>, pages: List<LiveOfficialPage>,
                             list: LazyListState, state: LivePlaybackState, onSelect: (LiveChannel) -> Unit,
                             onPage: (LiveOfficialPage) -> Unit, row: (String, Int) -> Modifier) {
    // Show whole rows even when screen density or text scaling changes.
    val density = LocalDensity.current
    val lineHeight = MaterialTheme.typography.titleMedium.lineHeight
    BoxWithConstraints(modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        val viewport = with(density) {
            val gap = ItemGap.roundToPx()
            val pitch = maxOf(ItemHeight.roundToPx(), lineHeight.roundToPx() + 2 * 8.dp.roundToPx()) + gap
            val rows = ((constraints.maxHeight + gap) / pitch).coerceAtLeast(1)
            (rows * pitch - gap).toDp()
        }
        LazyColumn(Modifier.height(viewport).fillMaxWidth(), state = list,
            verticalArrangement = Arrangement.spacedBy(ItemGap)) {
            itemsIndexed(channels, key = { _, channel -> channel.id }) { index, channel ->
                val now = channel.id == state.selected
                val status = when {
                    !channel.available -> "暂不可用"
                    now && state.playing -> "在播"
                    now && state.error != null -> "出错"
                    now && state.loading -> "加载中"
                    else -> ""
                }
                ChannelRow(channel.number.toString().padStart(2, '0'), channel.name, row(channel.id, index),
                    status, now, channel.favorite, channel.available) { onSelect(channel) }
            }
            itemsIndexed(pages, key = { _, page -> page.url }) { index, page ->
                ChannelRow("官网", page.name, row(page.url, index + channels.size)) { onPage(page) }
            }
        }
    }
}

@Composable
private fun GuideButton(onClick: () -> Unit, modifier: Modifier, selected: Boolean = false,
                        enabled: Boolean = true, content: @Composable RowScope.() -> Unit) {
    Button(onClick, modifier.fillMaxWidth().heightIn(min = ItemHeight).semantics { this.selected = selected }
        .focusProperties { canFocus = enabled }, enabled = enabled,
        colors = tvButtonColors(surface = if (selected) DesignTokens.SurfaceRaised else Color.Transparent),
        scale = ButtonDefaults.scale(focusedScale = 1f), shape = tvButtonShape(),
        contentPadding = PaddingValues(0.dp)) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (selected) Box(Modifier.align(Alignment.CenterStart).width(3.dp).height(22.dp)
                .background(Accent, RoundedCornerShape(2.dp)))
            Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                content = content)
        }
    }
}

@Composable
private fun ChannelRow(number: String, name: String, modifier: Modifier, status: String = "",
                       current: Boolean = false, favorite: Boolean = false, available: Boolean = true,
                       onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    GuideButton(onClick, modifier.onFocusChanged { focused = it.isFocused }
        .semantics { if (favorite) stateDescription = "已收藏" },
        selected = current, enabled = available) {
        val color = LocalContentColor.current
        Text(number, Modifier.width(42.dp), style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.End, color = color.copy(alpha = .76f), maxLines = 1)
        Spacer(Modifier.width(14.dp))
        Text(name, Modifier.weight(1f).then(if (focused) Modifier.basicMarquee() else Modifier),
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (favorite) {
            Spacer(Modifier.width(6.dp))
            TvIcon("heart-filled", Modifier.size(16.dp))
        }
        if (status.isNotEmpty()) {
            Spacer(Modifier.width(8.dp))
            if (status == "在播") {
                CompositionLocalProvider(LocalContentColor provides Accent) { TvIcon("play", Modifier.size(16.dp)) }
            }
            Text(status, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.width(4.dp))
        }
    }
}
