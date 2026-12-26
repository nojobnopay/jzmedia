package org.jzmedia.tv.data

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import java.net.URISyntaxException
import org.json.JSONArray
import org.json.JSONObject

internal enum class LiveQuality(val id: String, val label: String) {
    AUTO("auto", "自动"), HD("hd", "高清优先"), SMOOTH("smooth", "流畅优先"),
}

internal data class LiveLine(val id: String, val name: String, val height: Int?, val available: Boolean,
                             val quality: MediaQuality = MediaQuality(height = height))

internal data class LiveChannel(
    val id: String, val number: Int, val name: String, val group: String, val aliases: List<String>,
    val favorite: Boolean, val lastPlayed: Long, val lines: List<LiveLine>,
) {
    val available get() = lines.any { it.available }
}

internal data class LiveSummary(val ready: Int, val pending: Int, val failed: Int)
internal data class LiveOfficialPage(
    val name: String, val url: String, val aliases: List<String>, val customHost: String? = null,
)
internal data class LiveCatalog(
    val enabled: Boolean, val channels: List<LiveChannel>, val summary: LiveSummary? = null,
    val officialPages: List<LiveOfficialPage> = emptyList(),
)
internal data class LiveSession(val id: String, val line: String, val media: String)

// Legacy servers do not mark the administrator's pages. Keep the original
// exact list for unmarked links, including the one reviewed public query.
private val officialUrls = setOf(
    "https://web.guangdianyun.tv/tv/2747?uin=3568",
    "https://tv.hoolo.tv/", "https://tv.hoolo.tv/xhmz/", "https://tv.hoolo.tv/hzsh/",
    "https://tv.hoolo.tv/utv/", "https://tv.hoolo.tv/hzse/",
    "https://www.csztv.com/zhibo1.shtml", "https://www.csztv.com/zhibo2.shtml",
    "https://www.csztv.com/zhibo3.shtml", "https://www.csztv.com/zhibo4.shtml",
)

private val domainLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val domainSuffix = Regex("[a-z]{2,63}|xn--[a-z0-9-]+")
private val localSuffixes = setOf("local", "localhost", "internal", "home", "lan", "arpa",
    "localdomain", "invalid", "onion", "test", "example")
private val mediaExtensions = setOf("m3u", "m3u8", "ts", "mp4", "mpd", "flv", "mkv", "aac", "mp3", "mov")
private val credentialKey = Regex("auth|token|password|secret|session|cookie|ticket|signature|^(?:sig|pass|key|apikey)$")

/** Check the exact authority before handing a public page to the browser, without resolving it on the TV. */
private fun customPageHost(url: String): String? {
    if (url.length > 4096 || !url.startsWith("https://") ||
        url.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return null
    val uri = try { URI(url) } catch (_: URISyntaxException) { return null }
    val host = uri.host ?: return null
    if (uri.rawAuthority != host && uri.rawAuthority != "$host:443") return null
    if (host.length > 253 || host.any { it.code > 127 } || uri.rawFragment != null) return null
    val labels = host.lowercase().split('.')
    if (labels.size < 2 || labels.any { !domainLabel.matches(it) } ||
        !domainSuffix.matches(labels.last()) || labels.last() in localSuffixes) return null
    val query = uri.query.orEmpty()
    if ((uri.path + query).any { it == '\\' || it.isISOControl() }) return null
    if (uri.path.trimEnd('/').substringAfterLast('.', "").lowercase() in mediaExtensions) return null
    for (part in query.split('&')) {
        val key = part.substringBefore('=').lowercase().filter { it in 'a'..'z' || it in '0'..'9' }
        if (credentialKey.containsMatchIn(key)) return null
    }
    return host.lowercase()
}

private fun officialPages(rows: JSONArray?): List<LiveOfficialPage> {
    if (rows == null) return emptyList()
    return (0 until rows.length()).mapNotNull { i ->
        val page = rows.optJSONObject(i) ?: return@mapNotNull null
        val name = (page.opt("name") as? String)?.trim().orEmpty()
        val url = page.opt("url") as? String ?: return@mapNotNull null
        if (name.isEmpty() || name.any { it.isISOControl() || it.category == CharCategory.FORMAT }) return@mapNotNull null
        val customHost = if (page.opt("custom") == true) {
            customPageHost(url) ?: return@mapNotNull null
        } else {
            if (url !in officialUrls) return@mapNotNull null
            null
        }
        val aliases = page.optJSONArray("aliases") ?: JSONArray()
        LiveOfficialPage(name, url, (0 until aliases.length()).mapNotNull { aliases.opt(it) as? String }, customHost)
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
                it.getBoolean("available"), MediaQuality.parse(it, live = true))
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
