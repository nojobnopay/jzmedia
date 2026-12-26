package org.jzmedia.tv.playback

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.OnlineAlternative
import org.jzmedia.tv.ui.Muted
import org.jzmedia.tv.ui.TvAction
import org.jzmedia.tv.ui.generated.DesignTokens
import java.util.Locale

internal fun comparisonLabel(candidate: OnlineAlternative): String {
    val quality = candidate.quality.summary.ifBlank { "未取得画质信息" }
    val network = candidate.throughputKbps?.takeIf { it > 0 }?.let {
        String.format(Locale.ROOT, "\n下载速度 %.2f Mbps", it / 1000)
    }.orEmpty()
    return "切换到 ${candidate.sourceName.take(32)} · ${candidate.lineLabel.take(32)}\n$quality$network"
}

/** Opening this panel is an explicit request. It never reuses a stall probe or changes lines on its own. */
@Composable
internal fun QualityComparison(video: VideoStats, search: OnlineAlternativeSearch, dismiss: () -> Unit,
                               select: (OnlineAlternative) -> Unit) {
    val closeFocus = remember { FocusRequester() }
    DisposableEffect(search) {
        search.probe()
        onDispose { search.cancelSelection(); search.clear() }
    }
    LaunchedEffect(search.selecting, search.busy) {
        withFrameNanos { }
        closeFocus.requestFocus()
    }
    Column(Modifier.fillMaxHeight().fillMaxWidth(.58f).background(DesignTokens.SurfaceRaised).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("比较画质", style = MaterialTheme.typography.headlineSmall)
        Text("正在播放 · " + video.summary.ifEmpty { "等待画面" }, color = Muted)
        TvAction(if (search.selecting) "取消切换" else "返回播放", dismiss,
            Modifier.fillMaxWidth().focusRequester(closeFocus), icon = "arrow-left", fillContent = true)
        LazyColumn(contentPadding = PaddingValues(6.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            search.notice?.let { item { Text(it, color = Muted) } }
            items(search.items, key = { it.identity.toString() }) { target ->
                TvAction(comparisonLabel(target), { select(target) }, Modifier.fillMaxWidth(),
                    enabled = !search.selecting, fillContent = true, maxLines = 7)
            }
            if (!search.busy && !search.selecting) item {
                TvAction("重新比较", search::probe, Modifier.fillMaxWidth(), icon = "refresh", fillContent = true)
            }
        }
    }
}
