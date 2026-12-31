package org.jzmedia.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.OnlineCacheItem
import org.jzmedia.tv.ui.generated.DesignTokens
import java.util.Locale

internal fun cachePercent(fraction: Float?): String =
    fraction?.takeIf { it.isFinite() }?.let { "${(it.coerceIn(0f, 1f) * 100).toInt()}%" }.orEmpty()

internal fun cacheBytes(bytes: Long): String {
    if (bytes < 1024) return "${bytes.coerceAtLeast(0)} B"
    var value = bytes.toDouble()
    val units = listOf("B", "KiB", "MiB", "GiB", "TiB")
    var scale = 0
    while (value >= 1024 && scale < units.lastIndex) { value /= 1024; scale++ }
    return String.format(Locale.ROOT, "%.1f", value).removeSuffix(".0") + " " + units[scale]
}

internal data class CacheBadge(
    val label: String, val icon: String, val color: Color, val fraction: Float? = null,
    val showsCount: Boolean = false,
)

internal fun cacheFailureLabel(item: OnlineCacheItem): String {
    val count = item.stateCounts["failed"] ?: 0
    return when {
        count <= 0 -> ""
        item.kind == "movie" && item.totalCount == 1 -> "缓存失败"
        item.kind == "movie" -> "$count 条线路失败"
        else -> "$count 集失败"
    }
}

internal fun cacheBadge(item: OnlineCacheItem): CacheBadge {
    fun count(state: String) = item.stateCounts[state] ?: 0
    val movie = item.kind == "movie"
    val task = item.activeEntry
    return when {
        count("downloading") > 0 -> {
            val active = task?.takeIf { it.state == "downloading" }
            val label = active?.label?.takeUnless { movie || it.isBlank() } ?: "正在缓存"
            CacheBadge(label, "download", DesignTokens.Download, active?.fraction)
        }
        count("paused") > 0 -> CacheBadge("已暂停", "pause", DesignTokens.TextDim,
            task?.takeIf { it.state == "paused" }?.fraction)
        count("queued") > 0 -> CacheBadge("等待下载", "clock", DesignTokens.TextDim)
        count("deleting") > 0 -> CacheBadge("删除中", "trash", DesignTokens.TextDim)
        item.totalCount > 0 && item.readyCount == item.totalCount -> CacheBadge(
            if (movie) "已缓存" else "${item.readyCount}/${item.totalCount} 集", "check-circle", DesignTokens.Success,
            showsCount = !movie)
        else -> CacheBadge("${item.readyCount}/${item.totalCount} ${if (movie) "条线路" else "集"}",
            "download", DesignTokens.TextDim, showsCount = true)
    }
}

@Composable
internal fun OnlineCacheCard(api: JzApi, item: OnlineCacheItem, onClick: () -> Unit, modifier: Modifier) {
    val badge = cacheBadge(item)
    val failure = cacheFailureLabel(item)
    val percent = cachePercent(badge.fraction)
    val caption = when {
        item.kind == "movie" && (item.totalCount == 1 || badge.showsCount) -> "电影"
        item.kind == "movie" -> "${item.readyCount}/${item.totalCount} 条线路"
        badge.showsCount -> "剧集"
        else -> "${item.readyCount}/${item.totalCount} 集"
    }
    PosterWallCard(item.title, "${item.sourceName} · $caption", onClick, modifier.semantics {
        contentDescription = listOf(item.title, onlineCacheSummary(item), percent).filter(String::isNotBlank).joinToString("，")
    }) {
        Poster(api, item.posterPath.orEmpty(), item.title, Modifier.fillMaxSize(), showPlaceholderLabel = false)
        if (failure.isNotEmpty()) {
            Row(Modifier.align(Alignment.TopEnd).padding(6.dp)
                .background(Color.Black.copy(alpha = .88f), MaterialTheme.shapes.small)
                .padding(horizontal = 6.dp, vertical = 3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                CompositionLocalProvider(LocalContentColor provides DesignTokens.Warning) {
                    TvIcon("warning", Modifier.size(15.dp))
                    Text(failure, style = MaterialTheme.typography.labelSmall, maxLines = 2)
                }
            }
        }
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = .95f))))
            .padding(start = 6.dp, end = 6.dp, top = 18.dp, bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            CompositionLocalProvider(LocalContentColor provides badge.color) { TvIcon(badge.icon, Modifier.size(16.dp)) }
            Text(badge.label, Modifier.weight(1f), color = DesignTokens.TextStrong,
                style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (percent.isNotEmpty()) Text(percent, color = DesignTokens.TextStrong,
                style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
        badge.fraction?.let { PosterProgress(it, badge.color) }
    }
}
