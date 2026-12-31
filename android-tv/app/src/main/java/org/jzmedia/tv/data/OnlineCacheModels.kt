package org.jzmedia.tv.data

import org.json.JSONObject

private val activeCacheStates = setOf("queued", "downloading", "deleting")
private val cacheStates = activeCacheStates + setOf("paused", "failed", "ready")

private fun JSONObject.counter(name: String): Long = if (isNull(name)) 0 else integer(name)

private val cacheTaskId = Regex("oc_[0-9a-f]{32}")

/** A task ID is required only for explicit retries, never for playback. */
data class OnlineCacheEntry(
    val identity: OnlineIdentity, val state: String, val label: String = "", val lineLabel: String = "",
    val downloadedBytes: Long = 0, val totalBytes: Long = 0, val completedResources: Long = 0,
    val totalResources: Long = 0, val speedBytesPerSecond: Long = 0,
    val taskId: String? = null,
) {
    // One file of unknown size gives no indication of the remaining work.
    val fraction: Float? get() = when {
        state == "ready" -> 1f
        totalBytes > 0 -> (downloadedBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
        totalResources > 1 -> (completedResources.toFloat() / totalResources).coerceIn(0f, 1f)
        else -> null
    }

    internal fun checkOwner(item: String, source: String, kind: String) {
        require(identity.itemId == item && identity.sourceId == source && identity.lineId != null)
        require((identity.kind == "movie") == (kind == "movie"))
    }

    companion object {
        fun fromJson(value: JSONObject) = OnlineCacheEntry(
            OnlineIdentity.fromJson(value.getJSONObject("identity")),
            value.getString("state").also { require(it in cacheStates) },
            value.optionalString("label").orEmpty().also { require(it.length <= 512) },
            value.optionalString("line_label").orEmpty().also { require(it.length <= 512) },
            value.counter("downloaded_bytes"), value.counter("total_bytes"),
            value.counter("completed_resources"), value.counter("total_resources"),
            value.optionalNumber("speed_bytes_per_second")?.also { require(it >= 0) }?.toLong() ?: 0,
            value.optString("id").takeIf { cacheTaskId.matches(it) && value.optString("task_id", it) == it })
    }
}

data class OnlineCacheItem(val itemId: String, val sourceId: String, val title: String,
                           val sourceName: String, val readyCount: Int, val totalCount: Int,
                           val stateCounts: Map<String, Int> = emptyMap(), val kind: String = "tv",
                           val posterPath: String? = null, val activeEntry: OnlineCacheEntry? = null) {
    val hasActiveTasks: Boolean get() = activeCacheStates.any { (stateCounts[it] ?: 0) > 0 }

    companion object {
        private fun summary(value: JSONObject): Pair<Map<String, Int>, OnlineCacheEntry?> {
            if (value.has("state_counts")) {
                val counts = value.getJSONObject("state_counts")
                val states = cacheStates.filter(counts::has).associateWith { state ->
                    counts.getInt(state).also { require(it >= 0) }
                }
                val active = if (value.isNull("active_entry")) null else OnlineCacheEntry.fromJson(value.getJSONObject("active_entry"))
                return states to active
            }
            // Older servers always send the full list. Decode only the one task shown on the poster.
            val entries = value.optJSONArray("entries") ?: return emptyMap<String, Int>() to null
            val counts = mutableMapOf<String, Int>()
            var active: JSONObject? = null
            for (index in 0 until entries.length()) {
                val row = entries.getJSONObject(index)
                val state = row.optString("state")
                if (state == "downloading" && state !in counts || state == "paused" && active == null) active = row
                if (state in cacheStates) counts[state] = (counts[state] ?: 0) + 1
            }
            return counts to active?.let(OnlineCacheEntry::fromJson)
        }

        fun fromJson(value: JSONObject): OnlineCacheItem {
            val ready = value.getInt("ready_count")
            val total = value.getInt("total_count")
            require(ready >= 0 && total >= ready)
            val (counts, active) = summary(value)
            require(counts.values.sumOf { it.toLong() } <= total && (counts["ready"] ?: ready) == ready)
            val item = checkedOnlineItem(value.getString("item_id"))
            val source = checkedOnlineSource(value.getString("source_id"))
            val kind = value.optString("kind", "tv").also { require(it == "movie" || it == "tv") }
            if (active != null) {
                active.checkOwner(item, source, kind)
                require((active.state == "downloading" || active.state == "paused") && (counts[active.state] ?: 0) > 0)
            }
            return OnlineCacheItem(item, source, value.getString("title").also { require(it.length <= 512) },
                value.getString("source_name").also { require(it.length <= 128) }, ready, total, counts,
                kind, value.cacheArtwork(item), active)
        }
    }
}

data class OnlineCacheLibrary(val enabled: Boolean, val items: List<OnlineCacheItem>) {
    val hasActiveTasks = items.any { it.hasActiveTasks }

    companion object {
        fun fromJson(value: JSONObject): OnlineCacheLibrary {
            val rows = value.getJSONArray("items")
            require(rows.length() <= 8000)
            val items = (0 until rows.length()).map { OnlineCacheItem.fromJson(rows.getJSONObject(it)) }
            require(items.map { it.itemId }.distinct().size == items.size)
            return OnlineCacheLibrary(value.getBoolean("enabled"), items)
        }
    }
}

data class OnlineCacheDetail(val detail: OnlineDetail, val externalId: String, val entries: List<OnlineCacheEntry>,
                             val supportsBatchRetry: Boolean = false) {
    private val byIdentity = entries.associateBy { it.identity }.also { require(it.size == entries.size) }
    private val readyCount = entries.count { it.state == "ready" }
    val hasActiveTasks = entries.any { it.state in activeCacheStates }
    val failures = entries.filter { it.state == "failed" }
    // Never submit a partial selection or an ambiguous ID, even on an older server.
    val retryIds: List<String> = if (!supportsBatchRetry || failures.isEmpty()) emptyList() else {
        val ids = failures.mapNotNull { it.taskId }.toSet()
        if (ids.size == failures.size && entries.count { it.taskId in ids } == ids.size) ids.toList() else emptyList()
    }
    fun entryFor(identity: OnlineIdentity?): OnlineCacheEntry? = byIdentity[identity]
    fun isReady(identity: OnlineIdentity): Boolean = entryFor(identity)?.state == "ready"

    internal fun samePlayableEntries(other: OnlineCacheDetail): Boolean =
        detail == other.detail && readyCount == other.readyCount &&
            entries.all { it.state != "ready" || other.isReady(it.identity) }

    /** Only a task for a new episode or line outside the saved catalogue needs a fresh snapshot. */
    internal fun needsNewSnapshot(updated: OnlineCacheDetail): Boolean {
        val added = updated.byIdentity.keys.filterNotTo(mutableSetOf()) { it in byIdentity }
        if (added.isEmpty()) return false
        for (line in detail.lines) for (entry in line.entries) {
            if (entry.identity != null && added.remove(entry.identity) && added.isEmpty()) return false
        }
        return true
    }

    /** Progress is a complete task list. A removed task must lose its previous ready status. */
    internal fun withProgress(value: JSONObject): OnlineCacheDetail {
        checkEnabled(value)
        require(value.getString("item_id") == detail.item.id)
        return copy(entries = readEntries(value, detail))
    }

    /** Keep missing episodes in their original positions; they cannot start an upstream request. */
    fun playableDetail(): OnlineDetail = detail.copy(lines = detail.lines.map { line ->
        line.copy(entries = line.entries.map { entry ->
            val ready = entry.supported && entry.transport != null && entry.identity?.let(::isReady) == true
            entry.copy(supported = ready, reason = if (ready) "" else "cache_not_ready")
        })
    })

    companion object {
        private fun checkEnabled(value: JSONObject) {
            if (value.has("enabled") && !value.getBoolean("enabled"))
                throw ApiException(503, "在线点播已关闭", "online_disabled")
        }

        private fun readEntries(value: JSONObject, detail: OnlineDetail): List<OnlineCacheEntry> {
            val rows = value.getJSONArray("entries")
            require(rows.length() <= 8000)
            return (0 until rows.length()).map {
                OnlineCacheEntry.fromJson(rows.getJSONObject(it)).apply {
                    checkOwner(detail.item.id, detail.source.id, detail.item.kind)
                }
            }
        }

        fun fromJson(value: JSONObject): OnlineCacheDetail {
            checkEnabled(value)
            val detail = OnlineDetail.fromCacheJson(value.getJSONObject("detail"), value.getJSONArray("entries"))
            return OnlineCacheDetail(detail, checkedOnlineCatalogExternal(value.getString("external_id")), readEntries(value, detail),
                value.opt("supports_batch_retry") == true)
        }
    }
}

data class OnlineOpenedDetail(val detail: OnlineDetail, val cache: OnlineCacheDetail? = null)
