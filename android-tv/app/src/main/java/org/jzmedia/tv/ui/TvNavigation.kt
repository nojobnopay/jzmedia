package org.jzmedia.tv.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import org.jzmedia.tv.R
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text

private data class NavigationItem(val kind: String, val label: String)
private val ChannelItems = listOf(
    NavigationItem("search", "搜索"), NavigationItem("home", "首页"), NavigationItem("movies", "电影"),
    NavigationItem("shows", "电视剧"), NavigationItem("collections", "合集"),
)

@Composable
internal fun TvNavigation(section: String, libraryName: String, memory: FocusMemory, viewingLabel: String? = null,
                          showOnline: Boolean = false, showLive: Boolean = false, showWatchlist: Boolean = false, homeDown: FocusRequester? = null,
                          modifier: Modifier = Modifier,
                          open: (String) -> Unit) {
    val channels = ChannelItems + listOfNotNull(
        NavigationItem("watchlist", "想看").takeIf { showWatchlist },
        NavigationItem("online", "在线").takeIf { showOnline },
        NavigationItem("live", "直播").takeIf { showLive },
    )
    val tools = listOf(NavigationItem("libraries", libraryName)) +
        listOfNotNull(viewingLabel?.let { NavigationItem("viewing", it) }) + NavigationItem("settings", "设置")
    val allItems = channels + tools
    val labelStyle = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val textWidthsPx = remember(allItems, labelStyle, density, measurer) {
        allItems.associate { item ->
            val textWidth = measurer.measure(AnnotatedString(item.label), labelStyle, maxLines = 1, softWrap = false).size.width
            item.kind to textWidth
        }
    }
    val brandWidth = 76.dp
    val state = rememberLazyListState()
    LaunchedEffect(allItems) {
        if (!memory.restored && memory.restoreKey.startsWith("nav:")) {
            val index = allItems.indexOfFirst { "nav:${it.kind}" == memory.restoreKey }
            // A non-focusable spacer separates the channels from the tools.
            val rowIndex = if (index < channels.size) index else index + 1
            withFrameNanos { }
            if (index >= 0 && !memory.restored && state.layoutInfo.visibleItemsInfo.none { it.index == rowIndex }) {
                state.scrollToItem(rowIndex)
            }
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth().height(52.dp)) {
        val outerPadding = 8.dp
        val minimumSpacer = 16.dp
        fun buttonWidths(padding: Dp, minimum: Dp) = with(density) {
            // Compose rounds the icon, gap, and each side of the padding independently.
            val chrome = 24.dp.roundToPx() + 8.dp.roundToPx() + padding.roundToPx() * 2
            textWidthsPx.mapValues { (kind, text) ->
                val width = (text + chrome + 1).coerceAtLeast(minimum.roundToPx())
                (if (kind == "libraries") width.coerceAtMost(176.dp.roundToPx()) else width).toDp()
            }
        }
        fun rowWidth(widths: Map<String, Dp>, gap: Dp) = with(density) {
            (widths.values.sumOf { it.roundToPx() } + outerPadding.roundToPx() * 2 + gap.roundToPx() * allItems.size).toDp()
        }
        val regular = buttonWidths(12.dp, 80.dp)
        val compact = rowWidth(regular, 8.dp) + minimumSpacer > maxWidth
        val buttonPadding = if (compact) 6.dp else 12.dp
        val gap = if (compact) 4.dp else 8.dp
        val widths = if (compact) buttonWidths(buttonPadding, 68.dp) else regular
        val required = rowWidth(widths, gap)
        val showBrand = maxWidth >= required + minimumSpacer + brandWidth + gap + 32.dp
        val brandSpace = if (showBrand) brandWidth + gap else 0.dp
        val spacerWidth = (maxWidth - required - brandSpace).coerceAtLeast(minimumSpacer)
        LazyRow(state = state, modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            contentPadding = PaddingValues(horizontal = outerPadding, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(gap)) {
            items(channels, key = { it.kind }) { item ->
                NavigationButton(item, widths.getValue(item.kind), buttonPadding, labelStyle, section == item.kind, memory,
                    downTarget = homeDown.takeIf { item.kind == "home" }) { open(item.kind) }
            }
            item(key = "tools-space") { Spacer(Modifier.width(spacerWidth)) }
            items(tools, key = { it.kind }) { item ->
                NavigationButton(item, widths.getValue(item.kind), buttonPadding, labelStyle, section == item.kind, memory) { open(item.kind) }
            }
            if (showBrand) item(key = "brand") {
                Image(painterResource(R.drawable.jz_wordmark), contentDescription = "jzmedia",
                    modifier = Modifier.width(brandWidth).height(23.dp))
            }
        }
    }
}

@Composable
private fun NavigationButton(item: NavigationItem, width: Dp, padding: Dp, labelStyle: TextStyle, isSelected: Boolean,
                             memory: FocusMemory, downTarget: FocusRequester? = null, click: () -> Unit) {
    Button(click, Modifier.width(width).height(40.dp)
        .tvSelected(isSelected)
        .focusProperties { if (downTarget != null) down = downTarget }
        .focusMemory(memory, "nav:${item.kind}"),
        contentPadding = PaddingValues(horizontal = padding, vertical = 4.dp),
        scale = tvButtonScale(), shape = tvButtonShape(),
        colors = tvButtonColors(surface = if (isSelected) Panel else Color.Transparent)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            TvNavIcon(if (item.kind == "viewing") "eye" else item.kind, Modifier.size(24.dp))
            Text(item.label, style = labelStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
