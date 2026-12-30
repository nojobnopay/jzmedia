package org.jzmedia.tv.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import org.jzmedia.tv.data.OnlineRecommendations
import org.jzmedia.tv.data.OnlineSearchItem
import org.jzmedia.tv.data.OnlineSource

internal enum class OnlineShelf(val label: String, private val empty: String) {
    Trending("正在热播", "近期内容暂无热度数据，可切换片单或来源。"),
    Personalized("猜你喜欢", "还没有匹配的内容。试试在本电视当前模式下收藏或观看喜欢的节目。"),
    TopRated("近期高分", "近期内容暂无符合条件的高分影片，可切换片单或来源。");

    fun items(value: OnlineRecommendations?): List<OnlineSearchItem> = when (this) {
        Trending -> value?.trending
        Personalized -> value?.personalized
        TopRated -> value?.topRated
    }.orEmpty()

    fun summary(value: OnlineRecommendations): String = when {
        value.status == "deferred" -> "服务器正忙，请稍后刷新推荐。"
        value.status == "unsupported" -> "当前来源暂不支持推荐，可切换来源或返回浏览。"
        value.partial && items(value).isEmpty() -> "只读取了部分内容，暂未找到匹配项。可稍后刷新推荐。"
        items(value).isEmpty() -> empty
        else -> "从当前来源近期的 ${value.sampled} 项内容中选出" + if (value.partial) " · 部分资料暂不可用" else ""
    }
}

@Composable
internal fun OnlineRecommendationControls(state: OnlineScreenState, source: OnlineSource,
                                          onSelect: (OnlineShelf) -> Unit, onSource: () -> Unit,
                                          focus: (String) -> Modifier) {
    val value = state.recommendations
    val loading = value == null && state.recommendationError.isBlank()
    Column {
        OnlineActionRow {
            OnlineShelf.entries.forEach { shelf ->
                TvAction(shelf.label, { onSelect(shelf) }, focus("online:shelf:$shelf").rowEdge(first = shelf.ordinal == 0),
                    selected = shelf == state.shelf)
            }
            TvAction("来源 · ${source.name}", onSource, focus("online:source-button").widthIn(max = 200.dp),
                icon = "chevron-down", maxLines = 1)
            TvAction("刷新推荐", { if (!loading) state.resetRecommendations(keepShelf = true) },
                focus("online:refresh-recommendations").rowEdge(last = true), icon = "refresh")
        }
        when {
            value != null -> Text(state.shelf.summary(value), color = Muted)
            loading -> Status("正在读取推荐片单…", icon = "loading")
            else -> Status(state.recommendationError, icon = "error")
        }
    }
}
