package org.jzmedia.tv.ui

import org.jzmedia.tv.data.queryPath
import org.jzmedia.tv.data.rows
import org.json.JSONObject

internal const val LOCAL_EPISODE_PAGE_SIZE = 50
internal data class LocalEpisodePosition(val page: Int, val id: Long)

internal fun localSeasonPath(route: TvRoute, page: Int, version: String, includeIndex: Boolean = true) =
    queryPath("/api/tv/shows/${route.id}/seasons/${route.season}", mapOf(
        "offset" to page * LOCAL_EPISODE_PAGE_SIZE, "limit" to LOCAL_EPISODE_PAGE_SIZE,
        "version" to version, "include_index" to if (includeIndex) 1 else null))

internal fun seasonHasLast(row: JSONObject): Boolean {
    if (row.has("last_played_episode_id")) return row.optLong("last_played_episode_id") > 0
    // Before the index API, progress was only guaranteed inside the loaded page.
    return row.optInt("total") > row.rows("episodes").size || row.rows("episodes").any {
        (it.optJSONObject("progress")?.optDouble("position", 0.0) ?: 0.0) > 0
    }
}

/** A null number requests the actual last playback. A page offset counts files, never episode numbers. */
internal suspend fun locateLocalEpisode(
    current: JSONObject, currentPage: Int, number: Int?, loadPage: suspend (Int) -> JSONObject,
): LocalEpisodePosition? {
    val targetId = current.optLong("last_played_episode_id")
    if (number == null && current.has("last_played_episode_id") && targetId <= 0) return null
    fun matches(id: Long, first: Int, end: Int): Boolean = id > 0 &&
        if (number == null) id == targetId else first >= 0 && number in first..maxOf(first, end)
    val index = current.optJSONArray("episode_index")
    val total = current.optInt("total", current.rows("episodes").size)
    if (index != null && index.length() == total && (number != null || targetId > 0)) {
        for (i in 0 until index.length()) {
            val file = index.optJSONArray(i) ?: continue
            val id = file.optLong(0)
            if (matches(id, file.optInt(1, -1), file.optInt(2))) {
                return LocalEpisodePosition(i / LOCAL_EPISODE_PAGE_SIZE, id)
            }
        }
        return null
    }
    // Old servers ignore include_index. Only scan on explicit request, stopping
    // as soon as the ordered list reaches (or passes) the requested number.
    var latest: LocalEpisodePosition? = null
    var latestTime = -1L
    for (page in 0..(total - 1).coerceAtLeast(0) / LOCAL_EPISODE_PAGE_SIZE) {
        val result = if (page == currentPage) current else loadPage(page)
        val files = result.rows("episodes")
        if (files.isEmpty()) break
        for (file in files) {
            val id = file.optLong("id")
            val first = file.optInt("episode", -1)
            if (number != null && first > number) return null
            if (matches(id, first, file.optInt("episode_end"))) return LocalEpisodePosition(page, id)
            if (number != null || targetId > 0 || id <= 0) continue
            val progress = file.optJSONObject("progress") ?: continue
            val stamp = progress.optLong("last_played_at")
            if (progress.optDouble("position", 0.0) > 0 &&
                (stamp > latestTime || stamp == latestTime && id > (latest?.id ?: 0L))) {
                latest = LocalEpisodePosition(page, id)
                latestTime = stamp
            }
        }
    }
    return latest
}

internal fun seasonPageSummary(row: JSONObject, page: Int, version: String): String {
    val files = row.optInt("total").coerceAtLeast(0)
    val count = if (version.isBlank()) row.optInt("distinct_count", -1) else row.rows("versions")
        .firstOrNull { it.optInt("version").toString() == version }?.optInt("distinct", -1) ?: -1
    val pages = (files - 1).coerceAtLeast(0) / LOCAL_EPISODE_PAGE_SIZE + 1
    return listOfNotNull(if (count >= 0) "$count 集" else null,
        if (files != count) "$files 个文件" else null,
        if (pages > 1) "${page + 1}/$pages 页" else null).joinToString(" · ")
}

internal fun watchedAction(kind: String, watched: Boolean): String {
    val scope = when (kind) {
        "show" -> "整剧全部版本"
        "season" -> "本季全部版本"
        else -> ""
    }
    return "标记$scope${if (watched) "未看" else "已看"}"
}
