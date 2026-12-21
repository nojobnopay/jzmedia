package org.jzmedia.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.OnlineEntry
import org.jzmedia.tv.ui.generated.DesignTokens

internal const val EPISODE_GAP = 8

internal data class OnlineEpisodeGrid(val columns: Int, val rows: Int, val buttonHeight: Float) {
    val capacity get() = columns * rows
}

/** Width includes the side margins. Height excludes the hero, lines, toolbar, footer and their gaps. */
internal fun onlineEpisodeGrid(width: Float, height: Float, fontScale: Float): OnlineEpisodeGrid {
    val scale = fontScale.coerceAtLeast(1f)
    val buttonHeight = 44f * scale
    val columns = ((width - EPISODE_GAP) / (90f * scale + EPISODE_GAP)).toInt().coerceAtLeast(1)
    val rows = ((height + EPISODE_GAP) / (buttonHeight + EPISODE_GAP)).toInt().coerceAtLeast(1)
    return OnlineEpisodeGrid(columns, rows, buttonHeight)
}

/** Only the visible page is materialised. All returned positions refer to the unmodified provider line. */
internal class OnlineEpisodePage(private val count: Int, capacity: Int, anchor: Int, private val reversed: Boolean) {
    private fun position(index: Int) = if (reversed) count - 1 - index else index
    private val start = position(anchor.coerceIn(0, (count - 1).coerceAtLeast(0))).coerceAtLeast(0) / capacity * capacity
    private val end = minOf(start + capacity, count)
    val positions = (start until end).map(::position)
    val previous = if (start > 0) position(start - capacity) else null
    val next = if (end < count) position(end) else null
}

private val episodeLabel = Regex("""^(?:第\s*|(?:S\d+)?EP?\s*)?(\d+)\s*(?:集|话|話|期)?(?:$|[ ·:：-])""", RegexOption.IGNORE_CASE)

internal fun onlineEpisodeNumber(label: String): Int? =
    episodeLabel.find(label.trim())?.groupValues?.get(1)?.toIntOrNull()

/** A special or a gap must not shift the destination. For unnumbered providers jump by position. */
internal fun onlineEpisodeJumpIndex(entries: List<OnlineEntry>, number: Int): Int {
    var numbered = false
    entries.forEachIndexed { index, entry ->
        val actual = onlineEpisodeNumber(entry.label) ?: return@forEachIndexed
        if (actual == number) return index
        numbered = true
    }
    return if (!numbered && number in 1..entries.size) number - 1 else -1
}

@Composable
internal fun OnlineEpisodeJumpDialog(entries: List<OnlineEntry>, onJump: (Int) -> Unit, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    var value by remember { mutableStateOf("") }
    var invalid by remember { mutableStateOf(false) }
    fun edit(input: String) {
        value = input.filter { it in '0'..'9' }.take(8)
        invalid = false
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.imePadding().widthIn(max = 520.dp).fillMaxWidth(.9f).heightIn(max = tvDialogMaxHeight(.94f))
            .background(Panel, RoundedCornerShape(DesignTokens.DialogRadius)).verticalScroll(rememberScrollState())
            .padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("跳至集数", style = MaterialTheme.typography.headlineSmall)
            OnlineKeyboardInput("输入集号", value, ::edit, keyboardType = KeyboardType.Number, inlineLabel = true)
            if (invalid) Text("当前线路没有这一集，请重新输入。", color = DesignTokens.Error)
            listOf("12345", "67890").forEach { digits ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    digits.forEach { digit ->
                        TvAction(digit.toString(), { edit(value + digit) },
                            (if (digit == '1') Modifier.focusRequester(first) else Modifier).weight(1f), centerLabel = true)
                    }
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction("跳转", {
                    val index = value.toIntOrNull()?.let { onlineEpisodeJumpIndex(entries, it) } ?: -1
                    if (index < 0) invalid = true else onJump(index)
                }, primary = true)
                TvAction("退格", { edit(value.dropLast(1)) }, icon = "backspace")
                TvAction("清空", { edit("") })
                TvAction("取消", onClose)
            }
        }
        LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
    }
}
