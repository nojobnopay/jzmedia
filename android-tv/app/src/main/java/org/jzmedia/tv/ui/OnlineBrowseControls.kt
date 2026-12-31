package org.jzmedia.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.OnlineHealth
import org.jzmedia.tv.data.OnlineSource
import org.jzmedia.tv.ui.generated.DesignTokens

@Composable
internal fun OnlineActionRow(content: @Composable RowScope.() -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
            content = content)
    }
}

// Keep left/right within each centered row, even when posters span the full width below.
internal fun Modifier.rowEdge(first: Boolean = false, last: Boolean = false) = focusProperties {
    if (first) left = FocusRequester.Cancel
    if (last) right = FocusRequester.Cancel
}

/** The catalogue only mounts buttons. Editing starts in a separate window after explicit confirmation. */
@Composable
internal fun OnlineBrowseToolbar(section: String, searchingTitle: Boolean, sourceEnabled: Boolean, recommendations: Boolean,
                                 onSection: (String) -> Unit, onSearch: () -> Unit, onMore: () -> Unit,
                                 focus: (String) -> Modifier) {
    OnlineActionRow {
        TvAction("搜索", onSearch, focus("online:search").rowEdge(first = true), enabled = sourceEnabled, icon = "search",
            selected = section == "search" && searchingTitle)
        TvAction("浏览", { onSection("search") }, focus("online:tab:search"), selected = section == "search" && !searchingTitle)
        if (recommendations) TvAction("推荐", { onSection("recommendations") }, focus("online:tab:recommendations"),
            selected = section == "recommendations")
        TvAction("本地缓存", { onSection("cache") }, focus("online:tab:cache"), selected = section == "cache")
        TvAction("继续观看", { onSection("continue") }, focus("online:tab:continue"), selected = section == "continue")
        val current = onlineLibrarySections.firstOrNull { it.first == section }
        TvAction(current?.second ?: "更多", onMore, focus("online:tab:more").rowEdge(last = true),
            selected = current != null, icon = "more")
    }
}

@Composable
internal fun OnlineFilters(tree: OnlineTaxonomy, categoryId: String, year: String, source: OnlineSource,
                           searchMode: Boolean, onCategory: () -> Unit, onYear: () -> Unit,
                           onSource: () -> Unit, onClear: () -> Unit, focus: (String) -> Modifier) {
    val unsupported = searchMode && !source.searchFiltersSupported
    val hasCategories = source.browseSupported && !unsupported && tree.channels.isNotEmpty()
    val hasYear = source.browseSupported && !unsupported && (searchMode || source.yearFilterSupported)
    OnlineActionRow {
        if (hasCategories) {
            TvAction(onlineCategoryButtonLabel(tree, categoryId, searchMode), onCategory,
                focus("online:root").rowEdge(first = true).widthIn(max = 280.dp),
                selected = categoryId.isNotBlank(), icon = "chevron-down", maxLines = 1)
        }
        if (hasYear) TvAction(if (year.isBlank()) "全部年份" else "${year}年", onYear,
            focus("online:year").rowEdge(first = !hasCategories), selected = year.isNotBlank(), icon = "chevron-down")
        if (categoryId.isNotBlank() || year.isNotBlank())
            TvAction("清空筛选", onClear, focus("online:clear-filters"), icon = "close")
        TvAction("来源 · ${source.name}", onSource,
            focus("online:source-button").rowEdge(first = !hasCategories && !hasYear, last = true).widthIn(max = 200.dp),
            icon = "chevron-down", maxLines = 1)
    }
    if (unsupported && source.browseSupported)
        Text("当前服务暂不支持搜索内筛选，选择“浏览”可返回目录。", color = Muted)
}

@Composable
internal fun OnlineSourceDialog(sources: List<OnlineSource>, selected: String, health: OnlineHealth?, loading: Boolean,
                                error: String, onSelect: (String) -> Unit, onRefresh: () -> Unit, onClose: () -> Unit) {
    val enabled = sources.filter { it.enabled }
    val initial = enabled.indexOfFirst { it.id == selected }.coerceAtLeast(0)
    val list = rememberLazyListState(initial)
    val requester = remember { FocusRequester() }
    val height = tvDialogMaxHeight(.86f)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.fillMaxWidth(.7f).heightIn(max = height).background(Panel, RoundedCornerShape(DesignTokens.DialogRadius)).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("选择视频源", style = MaterialTheme.typography.headlineSmall)
            LazyColumn(state = list, modifier = Modifier.weight(1f, fill = false), contentPadding = PaddingValues(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(enabled, key = { it.id }) { source ->
                    TvAction(source.name, { onSelect(source.id) },
                        (if (source.id == enabled.getOrNull(initial)?.id) Modifier.focusRequester(requester) else Modifier).fillMaxWidth(),
                        selected = source.id == selected, fillContent = true)
                }
            }
            Text(if (loading) "正在读取最近状态…" else health?.let { "API：${it.api.label}　媒体：${it.media.label}" }
                ?: error.ifBlank { "API／媒体：未观察" }, color = Muted)
            Text("仅显示最近实际请求的状态，不主动探测。", color = Muted, style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TvAction("刷新状态", onRefresh, enabled = !loading, icon = "refresh")
                TvAction("关闭", onClose)
            }
        }
        LaunchedEffect(Unit) { if (enabled.isNotEmpty()) { withFrameNanos { }; requester.requestFocus() } }
    }
}

@Composable
internal fun OnlineYearDialog(value: String, onValue: (String) -> Unit, onApply: () -> Unit, onClose: () -> Unit, error: String) {
    val requester = remember { FocusRequester() }
    val height = tvDialogMaxHeight(.94f)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.imePadding().widthIn(max = 680.dp).fillMaxWidth(.9f).heightIn(max = height)
            .background(Panel, RoundedCornerShape(DesignTokens.DialogRadius)).verticalScroll(rememberScrollState())
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("其他年份", style = MaterialTheme.typography.headlineSmall)
            OnlineKeyboardInput("四位年份，留空为全部", value, onValue, keyboardType = KeyboardType.Number)
            if (error.isNotBlank()) Text(error, color = DesignTokens.Error)
            listOf("12345", "67890").forEachIndexed { rowIndex, digits ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    digits.forEachIndexed { index, digit ->
                        TvAction(digit.toString(), { onValue((value + digit).take(4)) },
                            (if (rowIndex == 0 && index == 0) Modifier.focusRequester(requester) else Modifier).weight(1f), centerLabel = true)
                    }
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction("应用", onApply, icon = "filter")
                TvAction("退格", { onValue(value.dropLast(1)) }, icon = "backspace")
                TvAction("清空", { onValue("") }, icon = "trash")
                TvAction("取消", onClose)
            }
        }
        LaunchedEffect(Unit) { withFrameNanos { }; requester.requestFocus() }
    }
}
