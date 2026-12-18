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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.ui.generated.DesignTokens

/** Preview the provider's taxonomy locally. Only confirmation changes the catalogue request. */
@Composable
internal fun OnlineCategoryDialog(tree: OnlineTaxonomy, selected: String, remembered: Map<String, String>,
                                  searchMode: Boolean, onSelect: (String) -> Unit, onClose: () -> Unit) {
    val roots = remember(tree) { onlineRootChoices(tree) }
    val applied = tree.rootByCategory[selected].orEmpty()
    var preview by remember(tree) { mutableStateOf(applied) }
    var inChildren by remember(tree) { mutableStateOf(false) }
    val visited = remember(tree) { mutableMapOf<String, String>() }
    val root = roots.first { it.id == preview }
    val children = remember(tree, root, searchMode) {
        onlineCategoryChoices(tree.channels.firstOrNull { it.id == root.id }, searchMode)
    }
    val child = visited[root.id] ?: if (root.id == applied) selected else remembered[root.id]
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val scale = LocalDensity.current.fontScale.coerceIn(1f, 1.5f)
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
            Row(Modifier.fillMaxHeight().widthIn(max = 480.dp * scale).fillMaxWidth()) {
                CategoryColumn("分类", "上下切换", roots, applied, preview, active = !inChildren, isRoot = true,
                    modifier = Modifier.weight(.36f).background(DesignTokens.Background),
                    onFocus = { preview = it },
                    onSide = { if (root.hasChildren) inChildren = true },
                    onConfirm = {
                        if (it.hasChildren) { preview = it.id; inChildren = true } else onSelect(it.id)
                    })
                key(root.id) {
                    val hint = when {
                        inChildren -> "左键回到分类，确定后应用"
                        !root.hasChildren -> "确定后应用"
                        else -> "右键进入细类，返回取消"
                    }
                    CategoryColumn(root.label, hint, children, selected, child, active = inChildren, isRoot = false,
                        modifier = Modifier.weight(.64f).background(DesignTokens.Surface),
                        onFocus = { visited[root.id] = it }, onSide = { inChildren = false },
                        onConfirm = { onSelect(it.id) })
                }
            }
        }
    }
}

@Composable
private fun CategoryColumn(title: String, hint: String, options: List<OnlineCategoryChoice>, appliedId: String,
                           entryId: String?, active: Boolean, isRoot: Boolean, modifier: Modifier,
                           onFocus: (String) -> Unit, onSide: () -> Unit, onConfirm: (OnlineCategoryChoice) -> Unit) {
    // Freeze the entry only for this transfer. Subsequent up/down events own focus.
    val entry = remember(active, options) { options.indexOfFirst { it.id == entryId }.coerceAtLeast(0) }
    val list = rememberLazyListState(entry)
    val requester = remember { FocusRequester() }
    var ready by remember(active) { mutableStateOf(false) }
    Column(modifier.fillMaxHeight().padding(horizontal = 12.dp, vertical = 18.dp)
        .onPreviewKeyEvent {
            val event = it.nativeKeyEvent
            val direction = if (isRoot) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            if (event.keyCode != direction) false else {
                if (active && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) onSide()
                true
            }
        }, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(title, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.headlineSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        val lineHeight = MaterialTheme.typography.titleMedium.lineHeight
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val gap = 4.dp
            val itemHeight = maxOf(44.dp, with(LocalDensity.current) { lineHeight.toDp() } + 16.dp)
            val viewport = with(LocalDensity.current) {
                val pitch = itemHeight.roundToPx() + gap.roundToPx()
                val rows = ((constraints.maxHeight + gap.roundToPx()) / pitch).coerceAtLeast(1)
                (rows * pitch - gap.roundToPx()).toDp()
            }
            LazyColumn(Modifier.height(viewport), state = list, verticalArrangement = Arrangement.spacedBy(gap)) {
                itemsIndexed(options, key = { _, option -> option.id }) { index, option ->
                    val applied = option.id == appliedId
                    val preview = isRoot && option.id == entryId
                    var focused by remember { mutableStateOf(false) }
                    Button({ onConfirm(option) }, Modifier.fillMaxWidth().height(itemHeight)
                        .then(if (index == entry) Modifier.focusRequester(requester) else Modifier)
                        .focusProperties {
                            left = FocusRequester.Cancel
                            right = FocusRequester.Cancel
                            if (index == 0) up = FocusRequester.Cancel
                            if (index == options.lastIndex) down = FocusRequester.Cancel
                        }
                        .onFocusChanged {
                            focused = it.isFocused
                            if (focused && active && ready) onFocus(option.id)
                        }
                        .semantics { selected = applied },
                        colors = tvButtonColors(surface = if (preview) DesignTokens.SurfaceRaised else Color.Transparent),
                        scale = ButtonDefaults.scale(focusedScale = 1f), shape = tvButtonShape(),
                        contentPadding = PaddingValues(end = 10.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Spacer(Modifier.width(3.dp).height(22.dp)
                                .background(if (applied) Accent else Color.Transparent, RoundedCornerShape(2.dp)))
                            Text(option.label, Modifier.weight(1f).then(if (focused) Modifier.basicMarquee() else Modifier),
                                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (option.hasChildren) TvIcon("chevron-right", Modifier.size(18.dp))
                            if (!isRoot && applied) Text("已选", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
        Text(hint, Modifier.padding(horizontal = 8.dp), color = Muted, style = MaterialTheme.typography.bodyMedium)
    }
    LaunchedEffect(active, entry) {
        if (!active) return@LaunchedEffect
        if (list.layoutInfo.visibleItemsInfo.none { it.index == entry }) list.scrollToItem(entry)
        withFrameNanos { }
        requester.requestFocus()
        ready = true
    }
}
