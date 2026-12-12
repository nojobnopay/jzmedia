package org.jzmedia.tv.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal enum class LiveQuality(val id: String, val label: String) {
    AUTO("auto", "自动"), HD("hd", "高清优先"), SMOOTH("smooth", "流畅优先"),
}

internal data class LiveLine(val id: String, val name: String, val height: Int?, val available: Boolean)

internal data class LiveChannel(
    val id: String, val number: Int, val name: String, val group: String, val aliases: List<String>,
    val favorite: Boolean, val lastPlayed: Long, val lines: List<LiveLine>,
) {
    val available get() = lines.any { it.available }
}

internal data class LiveSummary(val ready: Int, val pending: Int, val failed: Int)
internal data class LiveOfficialPage(val name: String, val url: String, val aliases: List<String>)
internal data class LiveCatalog(
    val enabled: Boolean, val channels: List<LiveChannel>, val summary: LiveSummary? = null,
    val officialPages: List<LiveOfficialPage> = emptyList(),
)
internal data class LiveSession(val id: String, val line: String, val media: String)

// External browser navigation is separate from authenticated media requests. Only
// these public landing pages are eligible, never a subscription or signed stream.
private val officialUrls = setOf(
    "https://web.guangdianyun.tv/tv/2747?uin=3568",
    "https://tv.hoolo.tv/", "https://tv.hoolo.tv/xhmz/", "https://tv.hoolo.tv/hzsh/",
    "https://tv.hoolo.tv/utv/", "https://tv.hoolo.tv/hzse/",
)

private fun officialPages(rows: JSONArray?): List<LiveOfficialPage> {
    if (rows == null) return emptyList()
    return (0 until rows.length()).mapNotNull { i ->
        val page = rows.optJSONObject(i) ?: return@mapNotNull null
        val name = (page.opt("name") as? String)?.trim().orEmpty()
        val url = page.opt("url") as? String ?: return@mapNotNull null
        if (name.isEmpty() || url !in officialUrls) return@mapNotNull null
        val aliases = page.optJSONArray("aliases") ?: JSONArray()
        LiveOfficialPage(name, url, (0 until aliases.length()).mapNotNull { aliases.opt(it) as? String })
    }.distinctBy { it.url }
}

private val liveId = Regex("[A-Za-z0-9_-]{1,128}")
private fun checkedId(id: String): String = id.also { require(liveId.matches(it)) }
private fun sessionPath(id: String): String {
    require(ONLINE_OPAQUE.matches(id))
    return "/api/live/sessions/$id"
}

internal fun parseLiveCatalog(json: JSONObject): LiveCatalog {
    val channels = json.getJSONArray("channels").objects().map { row ->
        val aliases = row.optJSONArray("aliases") ?: JSONArray()
        val lines = row.rows("lines").map {
            LiveLine(checkedId(it.getString("id")), it.getString("name"), it.optInt("height").takeIf { h -> h > 0 },
                it.getBoolean("available"))
        }.filter { it.available }
        require(lines.distinctBy { it.id }.size == lines.size)
        LiveChannel(checkedId(row.getString("id")), row.getInt("number"), row.getString("name"), row.getString("group"),
            List(aliases.length()) { aliases.getString(it) },
            row.getBoolean("favorite"), row.optLong("last_played"), lines)
    }
    require(channels.distinctBy { it.id }.size == channels.size)
    val summary = json.optJSONObject("summary")?.let {
        LiveSummary(it.getInt("ready"), it.getInt("pending"), it.getInt("failed"))
    }
    val enabled = json.getBoolean("enabled")
    return LiveCatalog(enabled, channels.filter { it.available }.sortedBy { it.number }, summary,
        if (enabled) officialPages(json.optJSONArray("official_pages")) else emptyList())
}

internal fun liveErrorMessage(error: Exception, fallback: String): String = when ((error as? ApiException)?.code) {
    "live_disabled" -> "电视直播已关闭，请在网页设置中重新开启。"
    "live_channel_missing" -> "频道已下线，请刷新频道。"
    "live_no_line" -> "没有可用线路，请重试或更换频道。"
    "live_unreachable" -> "直播线路暂时不可用，请检查网络或更换频道。"
    "live_access_revoked" -> "直播源或观看权限已变化，请刷新频道。"
    else -> (error as? ApiException)?.message ?: fallback
}

/** Only server-issued identifiers enter URLs. HLS resources are checked again on every request. */
internal class LiveApi(private val api: JzApi) {
    suspend fun catalog(): LiveCatalog = parseLiveCatalog(api.requestLive("GET", "/api/live/channels"))

    suspend fun favorite(channel: String, enabled: Boolean): Boolean =
        api.requestLive("PUT", "/api/live/channels/${checkedId(channel)}/favorite",
            JSONObject().put("enabled", enabled)).getBoolean("favorite")

    suspend fun create(channel: String, quality: LiveQuality, line: String?, excluded: Set<String>): LiveSession {
        val body = JSONObject().put("channel_id", checkedId(channel)).put("quality", quality.id)
        if (line != null) body.put("line_id", checkedId(line))
        if (excluded.isNotEmpty()) body.put("exclude_line_ids", JSONArray(excluded.map(::checkedId)))
        val json = api.requestLive("POST", "/api/live/sessions", body)
        val id = json.getString("session_id")
        val path = sessionPath(id)
        try {
            val selected = checkedId(json.getString("line_id"))
            require(json.getString("channel_id") == channel && selected !in excluded && (line == null || line == selected))
            require(json.getString("transport") == "hls" && json.getString("media_url") == "$path/media")
            return LiveSession(id, selected, "$path/media")
        } catch (error: Exception) {
            withContext(NonCancellable) { withTimeoutOrNull(2000) { runCatching { release(id) } } }
            throw ApiException(0, "直播会话与所选频道不符，请重新加载频道")
        }
    }

    suspend fun release(id: String) {
        api.requestLive("DELETE", sessionPath(id))
    }

    suspend fun probe(channel: String) {
        api.requestLive("POST", "/api/live/channels/${checkedId(channel)}/probe", JSONObject())
    }

    suspend fun feedback(id: String, event: String, height: Int?, startupMs: Long? = null) {
        val body = JSONObject().put("event", event)
        height?.takeIf { it > 0 }?.let { body.put("height", it) }
        startupMs?.let { body.put("startup_ms", it) }
        api.requestLive("POST", "${sessionPath(id)}/feedback", body)
    }
}
