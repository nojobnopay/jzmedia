package org.jzmedia.tv.ui

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.Icon
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.OnlineCacheEntry
import org.jzmedia.tv.ui.generated.DesignIcons
import org.jzmedia.tv.ui.generated.DesignTokens

private val ready = DesignTokens.Success
private val downloading = DesignTokens.Download
private val failed = DesignTokens.Warning

private fun cacheIcon(state: String?) = when (state) {
    "ready" -> "play"
    "failed" -> "warning"
    "downloading" -> "download"
    "queued" -> "clock"
    "paused" -> "pause"
    "deleting" -> "delete"
    else -> null
}

internal fun onlineEpisodeStatus(task: OnlineCacheEntry?): String = when (task?.state) {
    "ready" -> "已缓存"
    "failed" -> "缓存失败"
    "queued" -> "排队中"
    "paused" -> listOf("已暂停", cachePercent(task.fraction)).filter(String::isNotBlank).joinToString(" ")
    "deleting" -> "删除中"
    "downloading" -> buildString {
        append("下载中")
        val percent = cachePercent(task.fraction)
        if (percent.isNotEmpty()) append(" $percent")
        else if (task.downloadedBytes > 0) append(" ${cacheBytes(task.downloadedBytes)}")
        if (task.speedBytesPerSecond > 0) append("  ${cacheBytes(task.speedBytesPerSecond)}/s")
    }
    else -> "未缓存"
}

@Composable
internal fun OnlineEpisodeButton(
    label: String, description: String, available: Boolean, continuing: Boolean,
    task: OnlineCacheEntry?, pageReady: Boolean, modifier: Modifier, onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val status = task?.state
    val border = when (status) {
        "failed" -> failed.copy(alpha = .5f)
        "downloading" -> downloading
        else -> null
    }
    val surface = when (status) {
        "failed" -> failed.copy(alpha = .16f).compositeOver(DesignTokens.Background)
        "downloading" -> downloading.copy(alpha = .19f).compositeOver(DesignTokens.Background)
        else -> if (available) Panel else DesignTokens.Surface
    }
    val fill = task?.fraction?.takeIf { status == "downloading" }
    val frame = if (!focused && border != null)
        Modifier.border(1.dp, border, RoundedCornerShape(DesignTokens.CornerRadius)) else Modifier
    Button(onClick = onClick, modifier = modifier.onFocusChanged { focused = it.isFocused }
        .semantics { contentDescription = description }.tvSelected(continuing && available).then(frame),
        colors = tvButtonColors(surface = surface), shape = tvButtonShape(),
        scale = tvButtonScale(), contentPadding = PaddingValues(0.dp)) {
        val foreground = when {
            focused -> LocalContentColor.current
            status == "failed" -> failed
            !available && status != "downloading" -> Muted
            else -> LocalContentColor.current
        }
        Row(Modifier.fillMaxSize().drawBehind {
            if (fill != null) {
                val height = if (focused) 3.dp.toPx() else size.height
                drawRect(if (focused) downloading else downloading.copy(alpha = .42f),
                    topLeft = Offset(0f, size.height - height), size = Size(size.width * fill, height))
            }
        }.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally)) {
            if (!pageReady) cacheIcon(status)?.let { name ->
                Icon(DesignIcons.get(name), null, Modifier.size(17.dp),
                    if (status == "ready" && !focused) ready else foreground)
            }
            // Four-digit episode labels share a row with the cache icon, even in the last column.
            val compact = label.count { it in '0'..'9' } >= 4
            Text(label, style = if (compact) MaterialTheme.typography.labelMedium else MaterialTheme.typography.titleSmall, maxLines = 2,
                overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, color = foreground)
        }
    }
}

private val legendLabels = listOf("failed" to "失败", "queued" to "排队中", "paused" to "已暂停")

@Composable
internal fun OnlineEpisodeContext(
    text: String, status: String?, pageReadyCount: Int, legendStates: Set<String>, onOverflow: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth().padding(8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        cacheIcon(status)?.let {
            Icon(DesignIcons.get(it), null, Modifier.size(17.dp), when (status) {
                "failed" -> failed
                "downloading" -> downloading
                "ready" -> ready
                else -> Muted
            })
        }
        EpisodeContextText(text, Modifier.weight(1f), lines = 1, onOverflow = onOverflow)
        if (pageReadyCount > 0) {
            Text("本页 ${pageReadyCount} 集均已缓存", color = ready, style = MaterialTheme.typography.bodyMedium,
                maxLines = 1)
        }
        legendLabels.forEach { (state, label) ->
            if (state in legendStates) {
                Icon(DesignIcons.get(requireNotNull(cacheIcon(state))), null, Modifier.padding(start = 10.dp).size(16.dp),
                    if (state == "failed") failed else Muted)
                Text(label, color = Muted, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            }
        }
    }
}
