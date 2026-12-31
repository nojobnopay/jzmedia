package org.jzmedia.tv.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.jzmedia.tv.data.OnlineEntry
import java.text.Normalizer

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

private val episodeLabel = Regex("""^(?:第\s*|(?:S\d+)?EP?\s*)?(\d+)(?:\s*[集话話期]|$|[\s·:(-])""", RegexOption.IGNORE_CASE)

internal fun onlineEpisodeNumber(label: String): Int? =
    episodeLabel.find(Normalizer.normalize(label, Normalizer.Form.NFKC).trim())?.groupValues?.get(1)?.toIntOrNull()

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
    var error by remember { mutableStateOf("") }
    EpisodeJumpDialog(error, onEdit = { error = "" }, onJump = { number ->
        val index = onlineEpisodeJumpIndex(entries, number)
        if (index < 0) error = "当前线路没有这一集，请重新输入。" else onJump(index)
    }, onClose = onClose)
}
