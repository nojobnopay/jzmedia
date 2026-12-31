package org.jzmedia.tv.data

import org.json.JSONObject
import org.json.JSONArray

private val SOURCE_ID = Regex("src_[0-9a-f]{32}")
private val ITEM_ID = Regex("itm_[0-9a-f]{32}")
private val EPISODE_ID = Regex("ep_[0-9a-f]{32}")
private val LINE_ID = Regex("ln_[0-9a-f]{32}")
private val CATALOG_ID = Regex("[A-Za-z0-9_-]{1,128}")
private val ARTWORK_PATH = Regex("/api/online/catalog/artwork/(src_[0-9a-f]{32})/[0-9a-f]{32}")
private const val MAX_LINES = 16
private const val MAX_LINE_ENTRIES = 2000
private const val MAX_CATALOG_ENTRIES = 8000
internal val ONLINE_OPAQUE = Regex("[A-Za-z0-9_-]{32,128}")
internal val ONLINE_SCOPE = Regex("[0-9a-f]{64}")

private fun JSONObject.string(name: String, max: Int = 4096): String = (opt(name) as? String)
    ?.also { require(it.length <= max) } ?: throw IllegalArgumentException("Invalid online text")
private fun JSONObject.boolean(name: String): Boolean = opt(name) as? Boolean
    ?: throw IllegalArgumentException("Invalid online boolean")
private fun JSONObject.number(name: String): Double = (opt(name) as? Number)?.toDouble()
    ?.also { require(it.isFinite()) } ?: throw IllegalArgumentException("Invalid online number")
internal fun JSONObject.integer(name: String): Long {
    val raw = opt(name)
    require(raw is Int || raw is Long) { "Invalid online integer" }
    return (raw as Number).toLong().also { require(it >= 0) }
}
internal fun JSONObject.optionalNumber(name: String): Double? = if (!has(name) || isNull(name)) null else number(name)
internal fun JSONObject.optionalString(name: String): String? = if (!has(name) || isNull(name)) null else string(name)
private fun JSONObject.optionalObject(name: String): JSONObject? = if (!has(name) || isNull(name)) null else getJSONObject(name)
private fun JSONObject.list(name: String, max: Int): List<JSONObject> {
    val array = getJSONArray(name)
    require(array.length() <= max)
    return (0 until array.length()).map { array.getJSONObject(it) }
}
private fun JSONObject.only(allowed: Set<String>) { require(keys().asSequence().all { it in allowed }) }
internal fun checkedOnlineSource(value: String): String = value.also { require(SOURCE_ID.matches(it)) }
internal fun checkedOnlineItem(value: String): String = value.also { require(ITEM_ID.matches(it)) }
internal fun checkedOnlineScope(value: String): String = value.also { require(ONLINE_SCOPE.matches(it)) }
internal fun checkedOnlineSession(value: String): String = value.also { require(ONLINE_OPAQUE.matches(it)) }
internal fun checkedOnlineExternal(value: String): String {
    require(value.none { it.code in 0..31 || it.code == 127 })
    return value.trim().also { require(it.codePointCount(0, it.length) in 1..512) }
}
internal fun checkedOnlineCatalogExternal(value: String): String = value.also {
    require(CATALOG_ID.matches(it))
}
private fun JSONObject.catalogId(name: String): String = if (!has(name)) "" else string(name, 128).also {
    require(it.isEmpty() || CATALOG_ID.matches(it))
}
private fun JSONObject.catalogToken(name: String): String = optionalString(name).orEmpty().also {
    require(it.isEmpty() || ONLINE_SCOPE.matches(it))
}
private fun String.isCatalogueArtwork(sourceId: String?): Boolean {
    val match = ARTWORK_PATH.matchEntire(this) ?: return false
    return sourceId == null || match.groupValues[1] == sourceId
}
private fun JSONObject.artwork(sourceId: String?, itemId: String? = null): String? {
    val path = optionalString("poster_path") ?: return null
    if (path.isEmpty()) return null
    if (itemId != null && path == "/api/online/cache/artwork/$itemId") return path
    require(path.isCatalogueArtwork(sourceId)) { "Invalid online artwork" }
    return path
}
internal fun JSONObject.cacheArtwork(itemId: String, field: String = "poster_path"): String? =
    optionalString(field)?.takeIf { it.isNotEmpty() }?.also { require(it == "/api/online/cache/artwork/$itemId") }

/** Absence is the old-server path; no application-version guess enables it. */
fun supportsOnlineVod(info: JSONObject): Boolean = supportsServerFeature(info, "online_vod")

/** A server identity, never a local media ID or a caller-supplied stream URL. */
data class OnlineIdentity(val sourceId: String, val itemId: String, val kind: String,
                          val episodeId: String? = null, val lineId: String? = null) {
    init {
        checkedOnlineSource(sourceId); checkedOnlineItem(itemId)
        require(kind == "movie" || kind == "episode")
        require((kind == "episode") == (episodeId != null))
        require(episodeId == null || EPISODE_ID.matches(episodeId))
        require(lineId == null || LINE_ID.matches(lineId))
    }
    fun toJson(): JSONObject = JSONObject().put("source_id", sourceId).put("item_id", itemId).put("kind", kind)
        .put("episode_id", episodeId ?: JSONObject.NULL).also { if (lineId != null) it.put("line_id", lineId) }
    companion object {
        fun fromJson(value: JSONObject): OnlineIdentity {
            value.only(setOf("source_id", "item_id", "kind", "episode_id", "line_id"))
            return OnlineIdentity(value.string("source_id"), value.string("item_id"), value.string("kind"),
                value.optionalString("episode_id"), value.optionalString("line_id"))
        }
    }
}

data class OnlineSource(val id: String, val name: String, val provider: String,
                        val priority: Int = 100, val enabled: Boolean = true,
                        val browseSupported: Boolean = false, val yearFilterSupported: Boolean = false,
                        val configurationToken: String = "", val searchFiltersSupported: Boolean = false,
                        val recommendationsSupported: Boolean = false) {
    companion object {
        fun fromJson(value: JSONObject): OnlineSource {
            val capabilities = value.optionalObject("capabilities")
            val configuration = value.catalogToken("configuration_token")
            return OnlineSource(checkedOnlineSource(value.string("id")), value.string("name", 128),
            value.string("provider").also { require(it in setOf("maccms", "open_catalog")) },
            if (value.has("priority")) value.integer("priority").also { require(it <= 1000) }.toInt() else 100,
            if (value.has("enabled")) value.boolean("enabled") else true,
            if (capabilities?.has("browse") == true) capabilities.boolean("browse") else false,
            if (capabilities?.has("year_filter") == true) capabilities.boolean("year_filter") else false,
            configuration,
            if (capabilities?.has("search_filters") == true) capabilities.boolean("search_filters") else false,
            capabilities?.opt("recommendations") == true && configuration.isNotEmpty())
        }
    }
}
data class OnlineSources(val enabled: Boolean, val items: List<OnlineSource>, val scopeToken: String = "") {
    companion object { fun fromJson(value: JSONObject) = OnlineSources(value.boolean("enabled"), value.list("items", 1000).map(OnlineSource::fromJson),
        value.catalogToken("scope_token")) }
}

/** Source figures are optional. A bad field must not hide the rest of the catalogue. */
data class OnlineMetrics(val doubanScore: Double? = null, val sourceScore: Double? = null,
                         val weeklyClicks: Long? = null, val totalClicks: Long? = null) {
    companion object {
        fun fromJson(value: JSONObject): OnlineMetrics {
            fun score(key: String) = (value.opt(key) as? Number)?.toDouble()?.takeIf { it > 0 && it <= 10 }
            fun clicks(key: String): Long? {
                val raw = value.opt(key)
                if (raw !is Int && raw !is Long) return null
                return (raw as Number).toLong().takeIf { it in 1L..999_999_999_999L }
            }
            val total = clicks("total_clicks")
            return OnlineMetrics(score("douban_score"), score("source_score"),
                clicks("weekly_clicks")?.takeIf { total == null || it <= total }, total)
        }
    }
}

data class OnlineSearchItem(val externalId: String, val title: String, val year: String,
                            val kind: String, val description: String, val posterPath: String? = null,
                            val category: String = "", val categoryId: String = "", val parentCategoryId: String = "",
                            val remarks: String = "", val reasonLabel: String = "", val metrics: OnlineMetrics = OnlineMetrics()) {
    companion object { fun fromJson(value: JSONObject, sourceId: String? = null) = OnlineSearchItem(checkedOnlineCatalogExternal(value.string("external_id")),
        value.string("title", 512), value.string("year", 32), value.string("kind").also { require(it in setOf("movie", "tv", "unknown")) },
        value.string("description", 8192), value.artwork(sourceId),
        if (value.has("category")) value.string("category", 128) else "", value.catalogId("category_id"), value.catalogId("parent_category_id"),
        if (value.has("remarks")) value.string("remarks", 512) else "", metrics = OnlineMetrics.fromJson(value)) }
}
data class OnlineRecommendations(val source: OnlineSource, val configurationToken: String, val status: String,
                                 val partial: Boolean, val sampled: Int, val trending: List<OnlineSearchItem>,
                                 val personalized: List<OnlineSearchItem>, val topRated: List<OnlineSearchItem>) {
    companion object {
        fun fromJson(value: JSONObject): OnlineRecommendations {
            val source = OnlineSource.fromJson(value.getJSONObject("source"))
            val status = value.string("status", 16).also { require(it in setOf("ready", "deferred", "unsupported")) }
            fun shelf(key: String) = value.list(key, if (status == "ready") 10 else 0).map {
                OnlineSearchItem.fromJson(it, source.id).copy(reasonLabel = it.string("reason_label", 96).also { text ->
                    require(text.isNotBlank())
                })
            }.also { rows -> require(rows.distinctBy { it.externalId }.size == rows.size) }
            return OnlineRecommendations(source, checkedOnlineScope(value.string("configuration_token", 64)), status,
                value.boolean("partial"), value.integer("sampled").also { require(it <= 300) }.toInt(),
                shelf("trending"), shelf("personalized"), shelf("top_rated"))
        }
    }
}
data class OnlineCategory(val id: String, val name: String, val parentId: String = "") {
    companion object { fun fromJson(value: JSONObject) = OnlineCategory(checkedOnlineCatalogExternal(value.string("id")),
        value.string("name", 128).also { require(it.isNotBlank()) }, value.catalogId("parent_id")) }
}
data class OnlineSearchPage(val source: OnlineSource, val items: List<OnlineSearchItem>,
                            val page: Int, val pageCount: Int, val total: Int,
                            val categories: List<OnlineCategory> = emptyList()) {
    companion object { fun fromJson(value: JSONObject): OnlineSearchPage {
        val source = OnlineSource.fromJson(value.getJSONObject("source"))
        val categories = if (value.has("categories")) value.list("categories", 256).map(OnlineCategory::fromJson) else emptyList()
        require(categories.map { it.id }.distinct().size == categories.size)
        return OnlineSearchPage(source, value.list("items", 100).map { OnlineSearchItem.fromJson(it, source.id) },
            value.integer("page").also { require(it in 1L..1000L) }.toInt(),
            value.integer("page_count").also { require(it <= Int.MAX_VALUE) }.toInt(), value.integer("total").also { require(it <= Int.MAX_VALUE) }.toInt(), categories)
    } }
}

/** A window of the collected search prefix. A missing total is deliberately not zero. */
data class OnlineSearchSession(val sessionId: String, val version: Int, val source: OnlineSource,
                               val configurationToken: String, val query: String, val status: String,
                               val items: List<OnlineSearchItem>, val categories: List<OnlineCategory>,
                               val scanned: Int, val found: Int, val total: Int?, val hasMore: Boolean,
                               val canContinue: Boolean, val errorCode: String, val validatedAt: Long) {
    val complete: Boolean get() = status == "complete"
    companion object {
        fun fromJson(value: JSONObject): OnlineSearchSession {
            val source = OnlineSource.fromJson(value.getJSONObject("source"))
            fun count(name: String) = value.integer(name).also { require(it <= 5000) }.toInt()
            val status = value.string("status", 16).also { require(it in setOf("loading", "partial", "complete", "error")) }
            val categories = value.list("categories", 256).map(OnlineCategory::fromJson)
            val items = value.list("items", 100).map { OnlineSearchItem.fromJson(it, source.id) }
            val scanned = count("scanned")
            val found = count("found")
            val total = if (value.isNull("total")) null else count("total")
            require(found <= scanned && items.size <= found)
            require(categories.map { it.id }.distinct().size == categories.size)
            require(items.map { it.externalId }.distinct().size == items.size)
            require((status == "complete") == (total != null) && (total == null || total == found))
            return OnlineSearchSession(checkedOnlineSearchSession(value.string("session_id")),
                value.integer("version").also { require(it <= Int.MAX_VALUE) }.toInt(), source,
                value.string("configuration_token", 64).also { require(ONLINE_SCOPE.matches(it)) },
                value.string("query", 100).also { require(it.isNotBlank()) }, status, items, categories,
                scanned, found, total, value.boolean("has_more"), value.boolean("can_continue"),
                value.string("error_code", 128), value.integer("validated_at"))
        }
    }
}

internal fun checkedOnlineSearchSession(value: String): String = value.also {
    require(Regex("srch_[0-9a-f]{32}").matches(it))
}
data class OnlineCatalogItem(val id: String, val sourceId: String, val kind: String,
                             val title: String, val externalId: String = "") {
    companion object { fun fromJson(value: JSONObject) = OnlineCatalogItem(checkedOnlineItem(value.string("id")),
        checkedOnlineSource(value.string("source_id")), value.string("kind").also { require(it == "movie" || it == "tv") },
        value.string("title", 512), if (value.has("external_id")) checkedOnlineExternal(value.string("external_id")) else "") }
}
data class OnlineEntry(val label: String, val identity: OnlineIdentity?, val transport: String?,
                       val supported: Boolean, val reason: String) {
    companion object { fun fromJson(value: JSONObject): OnlineEntry {
        val identity = value.optionalObject("identity")?.let(OnlineIdentity::fromJson)
        val supported = value.boolean("supported")
        val transport = value.optionalString("transport")
        require(transport == null || transport in setOf("mp4", "hls"))
        require(!supported || identity != null && transport != null)
        return OnlineEntry(value.string("label", 512), identity, transport, supported, value.string("reason", 128))
    } }
}
data class OnlineLine(val id: String, val label: String, val entries: List<OnlineEntry>) {
    companion object {
        fun fromJson(value: JSONObject) = parse(value, MAX_LINE_ENTRIES)
        internal fun parse(value: JSONObject, maxEntries: Int) =
            OnlineLine(value.string("id").also { require(LINE_ID.matches(it)) },
                value.string("label", 512), value.list("entries", maxEntries).map(OnlineEntry::fromJson))
    }
}
data class OnlineAttribution(val label: String, val url: String) {
    companion object { fun fromJson(value: JSONObject) = OnlineAttribution(value.string("label", 512), value.string("url", 2048)) }
}
enum class OnlineEpisodeDirection(val offset: Int, val label: String) {
    Previous(-1, "上一集"), Next(1, "下一集"),
}
data class OnlineDetail(val source: OnlineSource, val item: OnlineCatalogItem, val description: String,
                       val year: String, val lines: List<OnlineLine>, val attribution: List<OnlineAttribution> = emptyList(),
                       val posterPath: String? = null, val metrics: OnlineMetrics = OnlineMetrics(),
                       val backdropPath: String? = null) {
    fun findEntry(identity: OnlineIdentity): OnlineEntry? = lines.firstOrNull { it.id == identity.lineId }
        ?.entries?.firstOrNull { it.supported && it.identity == identity }
    fun episodeDirections(identity: OnlineIdentity): Set<OnlineEpisodeDirection> =
        OnlineEpisodeDirection.entries.filterTo(mutableSetOf()) { adjacentEpisode(identity, it) != null }

    fun adjacentEpisode(identity: OnlineIdentity, direction: OnlineEpisodeDirection): OnlineEntry? {
        if (identity.kind != "episode" || item.kind != "tv" || item.id != identity.itemId || source.id != identity.sourceId) return null
        val entries = lines.firstOrNull { it.id == identity.lineId }?.entries ?: return null
        val index = entries.indexOfFirst { it.identity == identity }
        if (index < 0) return null
        return entries.getOrNull(index + direction.offset)?.takeIf { it.supported && it.identity != identity && it.identity?.kind == "episode"
            && it.identity.sourceId == identity.sourceId && it.identity.itemId == identity.itemId && it.identity.lineId == identity.lineId }
    }
    companion object {
        fun fromJson(value: JSONObject): OnlineDetail = parse(value, null)
        internal fun fromCacheJson(value: JSONObject, entries: JSONArray): OnlineDetail = parse(value, entries)

        private fun parse(value: JSONObject, tasks: JSONArray?): OnlineDetail {
            val source = OnlineSource.fromJson(value.getJSONObject("source"))
            val item = OnlineCatalogItem.fromJson(value.getJSONObject("item"))
            val extra = tasks?.length() ?: 0
            require(item.sourceId == source.id && extra <= MAX_CATALOG_ENTRIES)
            val rawLines = value.list("lines", MAX_LINES + extra)
            val total = rawLines.sumOf { it.getJSONArray("entries").length().toLong() }
            require(total <= MAX_CATALOG_ENTRIES + extra)
            val lines = rawLines.map { OnlineLine.parse(it, MAX_LINE_ENTRIES + extra) }
            require(lines.all { line -> line.entries.all { entry ->
                val id = entry.identity
                id == null || id.sourceId == source.id && id.itemId == item.id && id.lineId == line.id
            } })
            if (tasks != null && (lines.size > MAX_LINES || total > MAX_CATALOG_ENTRIES ||
                    lines.any { it.entries.size > MAX_LINE_ENTRIES })) {
                // A merged snapshot can retain older episodes or whole lines. Each exact
                // task identity can account for at most one entry beyond the live limits.
                val retained = (0 until extra).mapTo(mutableSetOf()) {
                    OnlineIdentity.fromJson(tasks.getJSONObject(it).getJSONObject("identity"))
                }
                var catalogLines = 0
                var catalogEntries = 0
                for (line in lines) {
                    val count = line.entries.count { it.identity == null || !retained.remove(it.identity) }
                    require(count <= MAX_LINE_ENTRIES)
                    if (count > 0 || line.entries.isEmpty()) catalogLines++
                    catalogEntries += count
                }
                require(catalogLines <= MAX_LINES && catalogEntries <= MAX_CATALOG_ENTRIES)
            }
            val poster = value.artwork(source.id, item.id)
            // Decorative leases are optional, source-bound and never reused from offline snapshots.
            val backdrop = (value.opt("backdrop_path") as? String)?.takeIf {
                tasks == null && it != poster && it.isCatalogueArtwork(source.id)
            }
            return OnlineDetail(source, item, value.string("description", 8192), value.string("year", 32), lines,
                value.list("attribution", 32).map(OnlineAttribution::fromJson), poster, OnlineMetrics.fromJson(value), backdrop)
        }
    }
}

private val ALTERNATIVE_TOKEN = Regex("[A-Za-z0-9_-]{12,128}")
internal fun checkedRecommendation(token: String) = token.also { require(ALTERNATIVE_TOKEN.matches(it)) }

internal data class OnlineAlternative(val identity: OnlineIdentity, val externalId: String, val sourceName: String,
                             val lineLabel: String, val throughputKbps: Double?, val title: String,
                             val entryLabel: String, val recommendation: String,
                             val quality: MediaQuality = MediaQuality()) {
    companion object {
        fun parse(item: JSONObject, current: OnlineIdentity): OnlineAlternative {
            val identity = OnlineIdentity.fromJson(item.getJSONObject("identity"))
            require(identity.kind == current.kind && identity != current && identity.lineId != null)
            return OnlineAlternative(identity, checkedOnlineCatalogExternal(item.string("external_id", 128)),
                item.string("source_name", 128), item.string("line_label", 512), item.optionalNumber("throughput_kbps"),
                item.string("title", 512).also { require(it.isNotBlank()) },
                item.string("entry_label", 512).also { require(it.isNotBlank()) },
                checkedRecommendation(item.string("recommendation_token", 128)), MediaQuality.parse(item))
        }
    }
}

internal data class OnlineAlternativeTask(val id: String, val status: String, val items: List<OnlineAlternative>,
                                          val retryAfterMs: Long) {
    val finished get() = status == "done" || status == "partial"
    companion object {
        fun parse(value: JSONObject, current: OnlineIdentity, expected: String? = null): OnlineAlternativeTask {
            val id = checkedRecommendation(value.string("task_id", 128))
            require(expected == null || id == expected)
            val status = value.string("status", 16).also { require(it in setOf("queued", "running", "partial", "done")) }
            val items = value.list("items", 3).map { OnlineAlternative.parse(it, current) }
            require(items.distinctBy { it.identity }.size == items.size)
            return OnlineAlternativeTask(id, status, items, value.integer("retry_after_ms").also { require(it <= 60_000) })
        }
    }
}

data class OnlineDescriptor(val identity: OnlineIdentity, val sessionId: String, val mediaUrl: String,
                            val transport: String, val durationSeconds: Double?, val expiresAt: Long,
                            val seekable: Boolean = true, val cached: Boolean = false) {
    companion object { fun fromJson(value: JSONObject, expectedIdentity: OnlineIdentity? = null): OnlineDescriptor {
        value.only(setOf("identity", "session_id", "media_url", "transport", "processing", "seekable", "duration_seconds", "time_offset_seconds", "expires_at", "cached"))
        val identity = OnlineIdentity.fromJson(value.getJSONObject("identity"))
        require(expectedIdentity == null || identity == expectedIdentity)
        val session = checkedOnlineSession(value.string("session_id"))
        val media = value.string("media_url")
        require(media == "/api/online/sessions/$session/media")
        require(value.string("processing") == "passthrough" && value.number("time_offset_seconds") == 0.0)
        val transport = value.string("transport").also { require(it in setOf("mp4", "hls")) }
        val duration = value.optionalNumber("duration_seconds")?.also { require(it > 0) }
        return OnlineDescriptor(identity, session, media, transport, duration,
            value.integer("expires_at").also { require(it > 0) }, value.boolean("seekable"),
            value.has("cached") && value.boolean("cached"))
    } }
}

data class OnlineProgress(val identity: OnlineIdentity, val position: Double, val duration: Double?,
                          val paused: Boolean, val completed: Boolean, val updatedAt: Double, val writerRevision: Long) {
    companion object { fun fromJson(value: JSONObject) = OnlineProgress(OnlineIdentity.fromJson(value.getJSONObject("identity")),
        value.number("position").also { require(it >= 0) }, value.optionalNumber("duration")?.also { require(it > 0) },
        value.boolean("paused"), value.boolean("completed"), value.number("updated_at").also { require(it >= 0) },
        value.integer("writer_revision").also { require(it > 0) }) }
}
data class OnlineItemState(val itemId: String, val favorite: Boolean, val lastProgress: OnlineProgress?,
                           val selectedProgress: OnlineProgress?, val available: Boolean, val reason: String,
                           val generation: Long, val scopeToken: String) {
    companion object { fun fromJson(value: JSONObject) = OnlineItemState(checkedOnlineItem(value.string("item_id")),
        value.boolean("favorite"), value.optionalObject("last_progress")?.let(OnlineProgress::fromJson),
        value.optionalObject("selected_progress")?.let(OnlineProgress::fromJson), value.boolean("available"),
        value.string("reason", 128), value.integer("generation"), checkedOnlineScope(value.string("scope_token"))).also {
            require(it.lastProgress == null || it.lastProgress.identity.itemId == it.itemId)
            require(it.selectedProgress == null || it.selectedProgress.identity.itemId == it.itemId)
        } }
}
data class OnlineLibraryEntry(val item: OnlineCatalogItem, val source: OnlineSource, val favorite: Boolean,
                              val progress: OnlineProgress?, val available: Boolean, val reason: String,
                              val posterPath: String? = null, val episodeLabel: String = "",
                              val cachedPosterPath: String? = null) {
    companion object { fun fromJson(value: JSONObject): OnlineLibraryEntry {
        val item = OnlineCatalogItem.fromJson(value.getJSONObject("item"))
        val source = OnlineSource.fromJson(value.getJSONObject("source"))
        val progress = value.optionalObject("progress")?.let(OnlineProgress::fromJson)
        require(item.sourceId == source.id)
        require(progress == null || progress.identity.sourceId == source.id && progress.identity.itemId == item.id)
        return OnlineLibraryEntry(item, source, value.boolean("favorite"), progress, value.boolean("available"),
            value.string("reason", 128), value.artwork(source.id), value.optionalString("episode_label").orEmpty(),
            value.cacheArtwork(item.id, "cached_poster_path"))
    } }
}
data class OnlineLibrary(val items: List<OnlineLibraryEntry>, val total: Int, val limit: Int, val offset: Int,
                        val generation: Long, val scopeToken: String) {
    companion object { fun fromJson(value: JSONObject) = OnlineLibrary(value.list("items", 100).map(OnlineLibraryEntry::fromJson),
        value.integer("total").also { require(it <= Int.MAX_VALUE) }.toInt(), value.integer("limit").also { require(it in 1L..100L) }.toInt(),
        value.integer("offset").also { require(it <= 1000) }.toInt(), value.integer("generation"), checkedOnlineScope(value.string("scope_token"))) }
}
data class OnlineClaim(val identity: OnlineIdentity, val writerId: String, val writerRevision: Long,
                       val expiresAt: Double, val progress: OnlineProgress?, val generation: Long, val scopeToken: String) {
    companion object { fun fromJson(value: JSONObject) = OnlineClaim(OnlineIdentity.fromJson(value.getJSONObject("identity")),
        checkedOnlineSession(value.string("writer_id")), value.integer("writer_revision").also { require(it > 0) },
        value.number("expires_at").also { require(it > 0) }, value.optionalObject("progress")?.let(OnlineProgress::fromJson),
        value.integer("generation"), checkedOnlineScope(value.string("scope_token"))).also {
            require(it.progress == null || it.progress.identity == it.identity && it.progress.writerRevision == it.writerRevision)
        } }
}
data class OnlineProgressResult(val progress: OnlineProgress, val generation: Long, val scopeToken: String) {
    companion object { fun fromJson(value: JSONObject) = OnlineProgressResult(OnlineProgress.fromJson(value.getJSONObject("progress")),
        value.integer("generation"), checkedOnlineScope(value.string("scope_token"))) }
}
data class OnlineFavoriteResult(val itemId: String, val favorite: Boolean, val generation: Long, val scopeToken: String) {
    companion object { fun fromJson(value: JSONObject) = OnlineFavoriteResult(checkedOnlineItem(value.string("item_id")),
        value.boolean("favorite"), value.integer("generation"), checkedOnlineScope(value.string("scope_token"))) }
}
data class OnlineDeleteResult(val deleted: Int, val generation: Long, val scopeToken: String) {
    companion object { fun fromJson(value: JSONObject) = OnlineDeleteResult(value.integer("deleted").also { require(it <= Int.MAX_VALUE) }.toInt(),
        value.integer("generation"), checkedOnlineScope(value.string("scope_token"))) }
}
data class OnlineHealthObservation(val state: String, val mode: String, val stage: String? = null,
                                 val category: String? = null, val ageSeconds: Double? = null,
                                 val observedAt: Long? = null, val configurationFingerprint: String = "", val reason: String = "") {
    val label: String get() = when (state) {
        "disabled" -> "已停用"; "local" -> "本地目录"; "stale" -> "观察已过期"; "failure" -> "近期失败"
        "success" -> when (stage) { "catalogue" -> "查询通过"; "manifest" -> "清单已读"; else -> "取流通过" }
        else -> "未观察"
    } + if (mode == "proxy") " · 代理" else " · 直连"
    companion object { fun fromJson(value: JSONObject) = OnlineHealthObservation(
        value.string("state").also { require(it in setOf("unknown", "success", "failure", "stale", "disabled", "local")) },
        value.string("mode").also { require(it in setOf("direct", "proxy")) }, value.optionalString("stage"),
        value.optionalString("category"), value.optionalNumber("age_seconds"),
        if (value.isNull("observed_at")) null else value.integer("observed_at"),
        checkedOnlineScope(value.string("configuration_fingerprint")), value.string("reason", 128)) }
}
data class OnlineHealth(val sourceId: String, val api: OnlineHealthObservation, val media: OnlineHealthObservation) {
    companion object { fun fromJson(value: JSONObject): OnlineHealth {
        require(value.string("cache_scope") == "process" && value.integer("max_age_seconds") == 1800L)
        val purposes = value.getJSONObject("purposes")
        return OnlineHealth(checkedOnlineSource(value.string("source_id")), OnlineHealthObservation.fromJson(purposes.getJSONObject("api")),
            OnlineHealthObservation.fromJson(purposes.getJSONObject("media")))
    } }
}

fun onlineErrorMessage(error: Throwable): String = when ((error as? ApiException)?.code) {
    "online_cache_item_not_found", "online_cache_not_found", "online_cache_not_ready" ->
        "本地缓存已删除或尚未完成，请返回刷新缓存列表。"
    "online_cache_corrupt", "online_cache_file_missing" -> "本地缓存文件不可用，请在网页重新缓存。"
    "online_progress_writer_conflict" -> "另一播放页已更新此进度，本次播放不再覆盖它；重新播放可再次保存。"
    "online_state_scope_changed", "online_state_scope_required" -> "观看身份已变化，请重新打开在线页面。"
    "online_access_revoked", "viewing_locked", "viewing_session_required", "viewing_session_invalid" -> "观看权限已变化，请重新连接服务。"
    "online_children_unavailable" -> "儿童模式暂不支持在线内容。"
    "online_source_disabled", "online_disabled" -> "视频源或在线功能已停用，已有记录仍会保留。"
    "online_favorite_limit" -> "当前设备和模式的收藏已达上限，请先取消部分收藏。"
    "online_progress_limit" -> "当前设备和模式的进度已达上限，请先清除旧观看记录。"
    "provider_entry_limit" -> "视频源返回的分集数量超过读取上限，请选择其他内容或来源。"
    "provider_response_limit" -> "视频源返回的资料过大，暂时无法读取。"
    "provider_page_unsupported" -> "此线路的网页结构暂不支持，请返回详情选择 lzm3u8 线路。"
    "provider_page_invalid" -> "视频源网页解析失败，请重试或选择 lzm3u8 线路。"
    "online_source_changed" -> "视频源或网络配置已变化，请返回详情重新播放。"
    "online_search_filters_unsupported", "online_search_filter_unsupported" -> "当前服务暂不支持搜索内筛选，请升级服务端或清空片名后浏览分类。"
    "online_search_session_expired" -> "搜索会话已过期，请刷新搜索；筛选条件会保留。"
    "online_search_limit", "online_search_session_limit", "online_search_limit_reached" -> "搜索范围超过读取上限，请使用更具体的片名。"
    "online_search_results_changed" -> "来源搜索结果已变化，请刷新搜索后继续。"
    "online_search_category_unavailable" -> "暂时无法取得完整分类资料，请刷新搜索后重试。"
    "provider_timeout", "network_timeout" -> "连接视频源超时，可保留当前结果并稍后继续检索。"
    "provider_not_found", "online_identity_not_found" -> "内容或播放线路已变化，请返回详情重新选择。"
    "invalid_online_response" -> "服务器返回了无法识别的在线数据，请更新服务端后重试。"
    else -> when ((error as? ApiException)?.status) {
        401, 403 -> "访问被拒绝，请检查观看模式或连接令牌。"
        404 -> if (error.code.isBlank()) "当前服务器尚未支持在线功能，请升级服务端。" else "内容或来源已变化，请返回刷新。"
        409 -> "在线状态已变化，请返回刷新后重试。"
        429 -> "当前请求较多，请稍后重试。"
        502, 503 -> "视频源暂不可用，可尝试其它线路或稍后重试。"
        else -> "在线内容暂时不可用，请检查连接后重试。"
    }
}
