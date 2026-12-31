package org.jzmedia.tv.data

import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** All calls retain the JzApi server origin, write token and device identity. */
class OnlineApi(val api: JzApi) {
    private suspend fun <T> read(method: String, path: String, body: JSONObject? = null,
                                 scopeToken: String? = null, retryConnectionFailure: Boolean = true,
                                 parser: (JSONObject) -> T): T {
        val value = api.requestOnline(method, path, body, scopeToken, retryConnectionFailure)
        return try { parser(value) }
        catch (error: ApiException) { throw error }
        catch (_: Exception) { throw ApiException(0, "服务器返回了无法识别的在线数据", "invalid_online_response") }
    }
    private fun sameScope(actual: String, expected: String) {
        if (actual != expected) throw ApiException(409, "观看身份已变化，请重新打开页面", "online_state_scope_changed")
    }
    suspend fun sources(): OnlineSources = read("GET", "/api/online/catalog/sources", parser = OnlineSources::fromJson)
    suspend fun recommendations(source: OnlineSource): OnlineRecommendations {
        require(source.recommendationsSupported)
        checkedOnlineSource(source.id)
        checkedOnlineScope(source.configurationToken)
        return read("GET", queryPath("/api/online/catalog/recommendations", mapOf("source_id" to source.id)),
            retryConnectionFailure = false) {
            OnlineRecommendations.fromJson(it).also { result ->
                require(result.source.id == source.id)
                if (result.configurationToken != source.configurationToken)
                    throw ApiException(409, "视频源配置已变化", "online_source_changed")
            }
        }
    }
    suspend fun browse(sourceId: String, page: Int = 1, categoryId: String = "", year: String = ""): OnlineSearchPage {
        checkedOnlineSource(sourceId); require(page in 1..1000)
        if (categoryId.isNotEmpty()) checkedOnlineCatalogExternal(categoryId)
        require(year.isEmpty() || Regex("[1-9][0-9]{3}").matches(year))
        return read("GET", queryPath("/api/online/catalog/browse", linkedMapOf("source_id" to sourceId, "page" to page,
            "category_id" to categoryId.takeIf { it.isNotEmpty() }, "year" to year.takeIf { it.isNotEmpty() }))) {
            OnlineSearchPage.fromJson(it).also { result -> require(result.source.id == sourceId && result.page == page) }
        }
    }
    suspend fun search(sourceId: String, q: String, page: Int = 1): OnlineSearchPage {
        checkedOnlineSource(sourceId); require(q.length <= 100 && page in 1..1000)
        return read("GET", queryPath("/api/online/catalog/search", linkedMapOf("source_id" to sourceId, "q" to q, "page" to page))) {
            OnlineSearchPage.fromJson(it).also { result -> require(result.source.id == sourceId && result.page == page) }
        }
    }
    suspend fun createSearchSession(sourceId: String, q: String, categoryId: String = "", categoryScope: String = "exact",
                                    year: String = "", offset: Int = 0, limit: Int = 20,
                                    refresh: Boolean = false): OnlineSearchSession {
        checkedOnlineSource(sourceId)
        val query = q.trim().also { require(it.isNotEmpty() && it.length <= 100) }
        val body = searchSelection(categoryId, categoryScope, year, offset, limit)
            .put("source_id", sourceId).put("q", query).put("refresh", refresh)
        return read("POST", "/api/online/catalog/search-sessions", body, retryConnectionFailure = false) {
            OnlineSearchSession.fromJson(it).also { result -> require(result.source.id == sourceId && result.query == query) }
        }
    }
    suspend fun searchSession(id: String, categoryId: String = "", categoryScope: String = "exact", year: String = "",
                              offset: Int = 0, limit: Int = 20): OnlineSearchSession {
        checkedOnlineSearchSession(id)
        searchSelection(categoryId, categoryScope, year, offset, limit)
        return read("GET", queryPath("/api/online/catalog/search-sessions/$id", linkedMapOf(
            "category_id" to categoryId, "category_scope" to categoryScope, "year" to year, "offset" to offset, "limit" to limit))) {
            OnlineSearchSession.fromJson(it).also { result -> require(result.sessionId == id) }
        }
    }
    suspend fun moreSearchSession(id: String, categoryId: String = "", categoryScope: String = "exact", year: String = "",
                                  offset: Int = 0, limit: Int = 20): OnlineSearchSession {
        checkedOnlineSearchSession(id)
        return read("POST", "/api/online/catalog/search-sessions/$id/more",
            searchSelection(categoryId, categoryScope, year, offset, limit), retryConnectionFailure = false) {
            OnlineSearchSession.fromJson(it).also { result -> require(result.sessionId == id) }
        }
    }
    private fun searchSelection(categoryId: String, categoryScope: String, year: String, offset: Int, limit: Int): JSONObject {
        if (categoryId.isNotEmpty()) checkedOnlineCatalogExternal(categoryId)
        require(categoryScope in setOf("exact", "descendants"))
        require(year.isEmpty() || Regex("[1-9][0-9]{3}").matches(year))
        require(offset in 0..5000 && limit in 1..100)
        return JSONObject().put("category_id", categoryId).put("category_scope", categoryScope).put("year", year)
            .put("offset", offset).put("limit", limit)
    }
    suspend fun detail(sourceId: String, externalId: String): OnlineDetail {
        checkedOnlineSource(sourceId)
        val selected = checkedOnlineCatalogExternal(externalId)
        return read("GET", queryPath("/api/online/catalog/detail", linkedMapOf("source_id" to sourceId, "external_id" to selected))) {
            OnlineDetail.fromJson(it).also { result -> require(result.source.id == sourceId) }
        }
    }
    // Older servers include the entire episode list. Decode it off the TV's UI thread.
    private suspend fun <T> readCache(path: String, parser: (JSONObject) -> T): T = withContext(Dispatchers.Default) {
        read("GET", "/api/online/cache/$path", parser = parser)
    }
    suspend fun cacheLibrary(): OnlineCacheLibrary =
        readCache("items?include_storage=false&include_entries=false", OnlineCacheLibrary::fromJson)

    suspend fun cacheDetail(itemId: String): OnlineCacheDetail = readCacheDetail(itemId, null)

    /** Freeze the visible item's failed IDs. A lost reply must not replay a write. */
    suspend fun retryFailedCache(snapshot: OnlineCacheDetail): Int {
        val ids = snapshot.retryIds
        require(ids.isNotEmpty())
        if (api.viewing?.mode == "children" || api.viewing?.let { it.enabled && !it.managementUnlocked } == true)
            throw ApiException(403, "请先解锁管理权限", "management_required")
        return read("POST", "/api/online/cache/tasks/retry", JSONObject().put("ids", org.json.JSONArray(ids)),
            retryConnectionFailure = false) { body ->
            val rows = body.getJSONArray("results")
            val expected = ids.toMutableSet()
            require(rows.length() == expected.size)
            (0 until rows.length()).count { index ->
                val result = rows.getJSONObject(index)
                require(expected.remove(result.getString("id")))
                result.get("retried") as Boolean
            }
        }
    }

    private suspend fun readCacheDetail(itemId: String, previous: OnlineCacheDetail?): OnlineCacheDetail {
        checkedOnlineItem(itemId)
        return readCache("items/$itemId") {
            OnlineCacheDetail.fromJson(it).also { result ->
                require(result.detail.item.id == itemId)
                if (previous != null) {
                    require(result.detail.source.id == previous.detail.source.id &&
                        result.detail.item.kind == previous.detail.item.kind && result.externalId == previous.externalId)
                }
            }
        }
    }

    @Volatile private var legacyCacheProgress = false

    suspend fun refreshCacheProgress(previous: OnlineCacheDetail): OnlineCacheDetail {
        val item = checkedOnlineItem(previous.detail.item.id)
        if (legacyCacheProgress) return readCacheDetail(item, previous)
        val updated = try {
            readCache("items/$item/progress", previous::withProgress)
        } catch (error: ApiException) {
            // A missing route on older servers has no business code. Preserve real removals and access errors.
            if (error.status != 404 || error.code.isNotEmpty()) throw error
            return readCacheDetail(item, previous).also { legacyCacheProgress = true }
        }
        return if (previous.needsNewSnapshot(updated)) readCacheDetail(item, previous) else updated
    }

    suspend fun cacheLookup(sourceId: String, externalId: String): OnlineCacheDetail? {
        checkedOnlineSource(sourceId); checkedOnlineCatalogExternal(externalId)
        return try {
            readCache(queryPath("lookup", linkedMapOf("source_id" to sourceId, "external_id" to externalId))) {
                OnlineCacheDetail.fromJson(it).also { result ->
                    require(result.detail.source.id == sourceId && result.externalId == externalId)
                }
            }
        } catch (error: ApiException) {
            if (error.status == 404) null else throw error
        }
    }

    /** Local lookup finishes before any provider detail request; authorization failures never fall through. */
    suspend fun preferredDetail(sourceId: String, externalId: String): OnlineOpenedDetail {
        val cached = cacheLookup(sourceId, externalId)
        return if (cached != null) OnlineOpenedDetail(cached.playableDetail(), cached)
        else OnlineOpenedDetail(detail(sourceId, externalId))
    }

    suspend fun checkHosts(sourceId: String, externalId: String): OnlineHostReport {
        checkedOnlineSource(sourceId); checkedOnlineCatalogExternal(externalId)
        return read("POST", "/api/online/sources/$sourceId/host-check", JSONObject().put("external_id", externalId)) {
            OnlineHostReport.fromJson(it).also { report ->
                require(report.sourceId == sourceId && report.externalId == externalId)
            }
        }
    }
    suspend fun allowHosts(report: OnlineHostReport, hosts: List<String>) {
        val selected = checkedHostApproval(report, hosts)
        read("POST", "/api/online/sources/${report.sourceId}/allow-hosts", JSONObject()
            .put("hosts", org.json.JSONArray(selected)).put("expected_fingerprint", report.configurationFingerprint),
            retryConnectionFailure = false) {
            checkedHostApprovalResponse(it, report, selected)
        }
    }
    internal suspend fun startAlternatives(identity: OnlineIdentity, quality: Boolean = false): OnlineAlternativeTask {
        val path = "/api/online/playback/alternative-tasks" + if (quality) "?priority=quality" else ""
        return read("POST", path, identity.toJson(), retryConnectionFailure = false) {
            OnlineAlternativeTask.parse(it, identity)
        }
    }
    internal suspend fun advanceAlternatives(id: String, identity: OnlineIdentity): OnlineAlternativeTask =
        read("POST", "/api/online/playback/alternative-tasks/${checkedRecommendation(id)}/advance",
            JSONObject(), retryConnectionFailure = false) { OnlineAlternativeTask.parse(it, identity, id) }
    internal suspend fun cancelAlternatives(id: String) {
        read("DELETE", "/api/online/playback/alternative-tasks/${checkedRecommendation(id)}") { Unit }
    }

    suspend fun createSession(identity: OnlineIdentity, cacheOnly: Boolean = false,
                              recommendation: String? = null): OnlineDescriptor {
        val value = api.requestOnline("POST", "/api/online/sessions", identity.toJson(), cacheOnly = cacheOnly,
            recommendation = recommendation, retryConnectionFailure = recommendation == null)
        val returnedId = (value.opt("session_id") as? String)?.takeIf { ONLINE_OPAQUE.matches(it) }
        try {
            val result = OnlineDescriptor.fromJson(value, identity)
            api.absoluteUrl(result.mediaUrl)
            coroutineContext.ensureActive()
            return result
        } catch (error: Exception) {
            // A valid returned ID belongs to this creation response. Never use
            // an upstream URL or arbitrary path from a rejected descriptor.
            if (returnedId != null) withContext(NonCancellable) {
                withTimeoutOrNull(2000) { try { deleteSession(returnedId) } catch (_: Exception) { } }
            }
            if (error is CancellationException) throw error
            throw ApiException(0, "服务器返回了无法识别的在线数据", "invalid_online_response")
        }
    }
    suspend fun deleteSession(sessionId: String) {
        checkedOnlineSession(sessionId)
        read("DELETE", "/api/online/sessions/$sessionId") { Unit }
    }
    suspend fun library(section: String = "continue", offset: Int = 0, limit: Int = 20): OnlineLibrary {
        require(section in setOf("continue", "favorites", "history") && offset in 0..1000 && limit in 1..100)
        return read("GET", queryPath("/api/online/state/library", linkedMapOf("section" to section, "limit" to limit, "offset" to offset)), parser = OnlineLibrary::fromJson)
    }
    suspend fun itemState(identity: OnlineIdentity): OnlineItemState = itemState(identity.itemId, identity.episodeId, identity.lineId).also {
        require(it.selectedProgress == null || it.selectedProgress.identity == identity)
    }
    /** Optional records cannot hold up media startup, but access denial still does. */
    suspend fun playbackState(identity: OnlineIdentity): OnlineItemState? = playbackState(identity, 4000)

    internal suspend fun playbackState(identity: OnlineIdentity, timeoutMillis: Long): OnlineItemState? {
        require(timeoutMillis in 1L..4000L)
        return withTimeoutOrNull(timeoutMillis) {
            try { itemState(identity) }
            catch (error: CancellationException) { throw error }
            catch (error: ApiException) {
                if (error.status == 401 || error.status == 403) throw error
                null
            }
            catch (_: Exception) { null }
        }
    }
    suspend fun itemState(itemId: String, episodeId: String? = null, lineId: String? = null): OnlineItemState {
        checkedOnlineItem(itemId)
        if (episodeId != null) require(Regex("ep_[0-9a-f]{32}").matches(episodeId))
        if (lineId != null) require(Regex("ln_[0-9a-f]{32}").matches(lineId))
        return read("GET", queryPath("/api/online/state/items/$itemId", linkedMapOf("episode_id" to episodeId, "line_id" to lineId))) {
            OnlineItemState.fromJson(it).also { result -> require(result.itemId == itemId) }
        }
    }
    suspend fun favorite(itemId: String, favorite: Boolean, scopeToken: String): OnlineFavoriteResult {
        checkedOnlineItem(itemId); checkedOnlineScope(scopeToken)
        return read("PUT", "/api/online/state/items/$itemId/favorite", JSONObject().put("favorite", favorite), scopeToken) {
            OnlineFavoriteResult.fromJson(it).also { result -> require(result.itemId == itemId); sameScope(result.scopeToken, scopeToken) }
        }
    }
    suspend fun deleteHistory(itemId: String, scopeToken: String): OnlineDeleteResult {
        checkedOnlineItem(itemId); checkedOnlineScope(scopeToken)
        return read("DELETE", "/api/online/state/items/$itemId/history", scopeToken = scopeToken, parser = OnlineDeleteResult::fromJson)
    }
    suspend fun claim(sessionId: String, expectedRevision: Long, scopeToken: String): OnlineClaim {
        checkedOnlineSession(sessionId); checkedOnlineScope(scopeToken); require(expectedRevision >= 0)
        return read("POST", "/api/online/state/progress/claim", JSONObject().put("session_id", sessionId)
            .put("expected_revision", expectedRevision), scopeToken, retryConnectionFailure = false) {
            OnlineClaim.fromJson(it).also { result -> sameScope(result.scopeToken, scopeToken) }
        }
    }
    suspend fun save(writerId: String, writerRevision: Long, seq: Long, position: Double, duration: Double?,
                     paused: Boolean, completed: Boolean, scopeToken: String): OnlineProgressResult {
        checkedOnlineSession(writerId); checkedOnlineScope(scopeToken)
        require(writerRevision > 0 && seq > 0 && position.isFinite() && position >= 0)
        require(duration == null || duration.isFinite() && duration > 0)
        val body = JSONObject().put("writer_id", writerId).put("writer_revision", writerRevision).put("seq", seq)
            .put("position", position).put("duration", duration ?: JSONObject.NULL).put("paused", paused).put("completed", completed)
        return read("POST", "/api/online/state/progress", body, scopeToken, retryConnectionFailure = false) {
            OnlineProgressResult.fromJson(it).also { result -> sameScope(result.scopeToken, scopeToken)
                require(result.progress.writerRevision == writerRevision) }
        }
    }
    suspend fun health(sourceId: String): OnlineHealth {
        checkedOnlineSource(sourceId)
        return read("GET", queryPath("/api/online/catalog/health", mapOf("source_id" to sourceId))) {
            OnlineHealth.fromJson(it).also { result -> require(result.sourceId == sourceId) }
        }
    }
}
