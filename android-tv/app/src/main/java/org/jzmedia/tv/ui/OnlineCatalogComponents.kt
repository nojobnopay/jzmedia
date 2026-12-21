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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.OnlineLibraryEntry
import org.jzmedia.tv.data.OnlineSearchItem
import org.jzmedia.tv.playback.playbackTime
import org.jzmedia.tv.ui.generated.DesignTokens

@Composable
internal fun OnlineCatalogCard(api: JzApi, item: OnlineSearchItem, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val caption = listOf(item.year, item.category).filter(String::isNotBlank).joinToString(" · ")
    PosterWallCard(item.title, caption, onClick, modifier) {
        Poster(api, item.posterPath.orEmpty(), item.title, Modifier.fillMaxSize(), showPlaceholderLabel = false)
        PosterBottomLabel(item.remarks)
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
