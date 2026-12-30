package org.jzmedia.tv.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.OnlineLibraryEntry
import org.jzmedia.tv.data.OnlineMetrics
import org.jzmedia.tv.data.OnlineSearchItem
import org.jzmedia.tv.playback.playbackTime
import org.jzmedia.tv.ui.generated.DesignTokens
import java.util.Locale

private fun clickCount(count: Long, compact: Boolean): String {
    if (!compact || count < 1_000_000L) return String.format(Locale.ROOT, "%,d", count)
    val (unit, divisor) = if (count >= 100_000_000L) "亿" to 100_000_000.0 else "万" to 10_000.0
    return String.format(Locale.ROOT, "%.1f", count / divisor).removeSuffix(".0") + unit
}

internal fun onlineMetricLabels(metrics: OnlineMetrics, compact: Boolean): List<String> = buildList {
    (metrics.doubanScore ?: metrics.sourceScore)?.let { score ->
        val label = if (metrics.doubanScore != null) "豆瓣" else "站评"
        val number = if (score < .05) "<0.1" else String.format(Locale.ROOT, "%.1f", score)
        add("$label $number")
    }
    metrics.weeklyClicks?.let { add("周点击 ${clickCount(it, compact)}") }
    metrics.totalClicks?.let { add("总点击 ${clickCount(it, compact)}") }
}

internal fun onlineMetricSummary(metrics: OnlineMetrics, cached: Boolean): String {
    val labels = onlineMetricLabels(metrics, compact = false)
    if (labels.isEmpty()) return ""
    return labels.joinToString(" · ", prefix = if (cached) "缓存时的片源数据 · " else "片源数据 · ")
}

internal fun onlineCatalogCaption(item: OnlineSearchItem): String {
    val reason = item.reasonLabel
    val repeated = reason == "片源周点击靠前" && item.metrics.weeklyClicks != null ||
        reason == "片源总点击靠前" && item.metrics.totalClicks != null ||
        reason.startsWith("片源标注豆瓣 ") && item.metrics.doubanScore != null
    if (reason.isNotBlank() && !repeated) return reason
    return listOf(item.year, item.category).filter(String::isNotBlank).joinToString(" · ")
}

@Composable
internal fun OnlineCatalogCard(api: JzApi, item: OnlineSearchItem, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val labels = remember(item.metrics) { onlineMetricLabels(item.metrics, compact = true) }
    PosterWallCard(item.title, onlineCatalogCaption(item), onClick, modifier) {
        Poster(api, item.posterPath.orEmpty(), item.title, Modifier.fillMaxSize(), showPlaceholderLabel = false)
        if (labels.isEmpty()) PosterBottomLabel(item.remarks)
        else Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.End) {
            // Reserve the bottom label first, including when the TV uses a larger font.
            Box(Modifier.weight(1f)) {
                Column(Modifier.padding(4.dp).background(DesignTokens.Background.copy(alpha = .90f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 5.dp, vertical = 3.dp), horizontalAlignment = Alignment.End) {
                    labels.forEach { label ->
                        Text(label, color = DesignTokens.TextStrong, style = MaterialTheme.typography.labelSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Box { PosterBottomLabel(item.remarks) }
        }
    }
}

@Composable
internal fun OnlineRecordCard(api: JzApi, row: OnlineLibraryEntry, actions: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().background(DesignTokens.Surface, RoundedCornerShape(DesignTokens.CardRadius)).padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(78.dp).aspectRatio(2f / 3f).clip(RoundedCornerShape(DesignTokens.CornerRadius))) {
            val online = if (row.available) row.posterPath.orEmpty() else ""
            val cached = if (row.available) row.cachedPosterPath.orEmpty() else ""
            Poster(api, cached.ifBlank { online }, row.item.title, Modifier.fillMaxSize(),
                fallbackPosterPath = online, showPlaceholderLabel = false)
            row.progress?.let { progress ->
                if (progress.completed) PosterProgress(1f)
                else progress.duration?.let { PosterProgress((progress.position / it).toFloat()) }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(row.item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val metadata = listOf(row.source.name, row.episodeLabel).filter(String::isNotBlank).joinToString(" · ")
            if (metadata.isNotBlank()) Text(metadata, color = Muted, style = MaterialTheme.typography.labelMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            row.progress?.let { progress ->
                val time = if (progress.completed) "已播放完毕" else "上次播放到 ${playbackTime(progress.position)}" +
                    (progress.duration?.let { " / ${playbackTime(it)}" } ?: "")
                Text(time, color = Muted, style = MaterialTheme.typography.labelMedium)
            }
            if (!row.available) Text(onlineAvailabilityReason(row.reason), color = Muted)
            actions()
        }
    }
}
