package org.jzmedia.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.Text
import org.jzmedia.tv.ui.generated.DesignTokens

/** Both detail screens pin this text just below the controls, above the episode grid. */
@Composable
internal fun EpisodeContextText(text: String, modifier: Modifier, lines: Int, onOverflow: (Boolean) -> Unit = {}) {
    Text(text, modifier, color = Muted, fontSize = 16.sp, lineHeight = 22.sp, minLines = lines, maxLines = lines,
        overflow = TextOverflow.Ellipsis, onTextLayout = { onOverflow(it.hasVisualOverflow) })
}

// Reserve the centered selection mark for the actual last episode, even when
// several files on this page have independent resume positions.
private fun Modifier.episodePosition(episode: EpisodeButtonModel): Modifier {
    val selected = tvSelected(episode.lastPlayed)
    val fraction = episode.watchedFraction ?: return selected
    if (episode.lastPlayed) return selected
    return selected.drawWithContent {
        drawContent()
        val inset = 6.dp.toPx()
        val start = Offset(inset, size.height - 3.dp.toPx())
        val length = (size.width - 2 * inset).coerceAtLeast(0f)
        drawLine(DesignTokens.Border, start, start.copy(x = inset + length), 2.dp.toPx())
        drawLine(Accent, start, start.copy(x = inset + length * fraction), 2.dp.toPx())
    }
}

/** The parent supplies a sticky focused-episode description above these lazy rows. */
internal fun LazyListScope.episodeGrid(
    episodes: List<EpisodeButtonModel>,
    columns: Int,
    focusModifier: (String) -> Modifier,
    onFocused: (Long) -> Unit,
    openEpisode: (Long) -> Unit,
) {
    items(episodes.chunked(columns), key = { "episode-row:${it.first().id}" }) { group ->
        BoxWithConstraints(Modifier.fillMaxWidth().padding(8.dp)) {
            val buttonWidth = ((maxWidth.value - (columns - 1) * EpisodeButtonGap) / columns)
                .coerceAtMost(EpisodeButtonMaximumWidth.toFloat()).dp
            Row(horizontalArrangement = Arrangement.spacedBy(EpisodeButtonGap.dp)) {
                group.forEach { episode ->
                    key(episode.id) {
                        var focused by remember { mutableStateOf(false) }
                        Button(
                            onClick = { openEpisode(episode.id) },
                            modifier = focusModifier("episode:${episode.id}").width(buttonWidth).heightIn(min = 56.dp)
                                .onFocusChanged { focused = it.isFocused; if (it.isFocused) onFocused(episode.id) }
                                .semantics { contentDescription = episode.description }.episodePosition(episode),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 5.dp),
                            shape = tvButtonShape(), scale = tvButtonScale(),
                            colors = tvButtonColors(),
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Center,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)) {
                                Text(episode.number, fontSize = if (episode.number.length > 7) 16.sp else 19.sp, lineHeight = 22.sp, maxLines = 1)
                                if (episode.badge.isNotBlank()) Text(episode.badge, fontSize = 14.sp, lineHeight = 18.sp,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    color = if (episode.watched && !focused) DesignTokens.Success else LocalContentColor.current)
                            }
                        }
                    }
                }
            }
        }
    }
}
