package org.jzmedia.tv.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.jzmedia.tv.data.OnlineDetail
import org.jzmedia.tv.data.OnlineEntry
import org.jzmedia.tv.data.OnlineHealth
import org.jzmedia.tv.data.OnlineIdentity
import org.jzmedia.tv.data.OnlineItemState
import org.jzmedia.tv.data.OnlineLibrary
import org.jzmedia.tv.data.OnlineSearchPage
import org.jzmedia.tv.data.OnlineSearchSession
import org.jzmedia.tv.data.OnlineSources
import org.jzmedia.tv.data.OnlineCategory
import org.jzmedia.tv.data.ApiException
import org.jzmedia.tv.data.OnlineCacheDetail
import org.jzmedia.tv.data.OnlineCacheItem
import org.jzmedia.tv.data.OnlineCacheLibrary
import org.jzmedia.tv.data.onlineErrorMessage
import java.io.IOException

/** Content stays in memory for this server/viewing identity, never SavedState or preferences. */
class OnlineScreenState(initialSearchTitle: String = "") {
    var section by mutableStateOf("search")
    private var pendingSearchTitle = onlineSearchInput(initialSearchTitle).trim().takeIf { it.isNotEmpty() }
    var query by mutableStateOf(pendingSearchTitle.orEmpty())
    var sourceId by mutableStateOf("")
    var sources by mutableStateOf<OnlineSources?>(null)
    var sourcesLoading by mutableStateOf(true)
    var sourcesError by mutableStateOf("")
    var results by mutableStateOf<OnlineSearchPage?>(null)
    var loadedQuery by mutableStateOf("")
    var searchSession by mutableStateOf<OnlineSearchSession?>(null)
    var searching by mutableStateOf(false)
    var searchError by mutableStateOf("")
    var searchPage by mutableStateOf(1)
    var categories by mutableStateOf(emptyList<OnlineCategory>())
    var categoryId by mutableStateOf("")
    // Only confirmed choices outlive the picker. Category IDs are local to a source.
    private val categoryMemory = mutableMapOf<String, Map<String, String>>()
    internal val channelSelections get() = categoryMemory[sourceId].orEmpty()
    var year by mutableStateOf("")
    var yearInput by mutableStateOf("")
    internal var loadedSelection by mutableStateOf<OnlineCatalogSelection?>(null)
    var cataloguePending by mutableStateOf(true)
    internal var resultColumns = 5
    var detail by mutableStateOf<OnlineDetail?>(null)
    var detailSourceId by mutableStateOf("")
    var detailExternalId by mutableStateOf("")
    var detailLoading by mutableStateOf(false)
    var detailError by mutableStateOf("")
    var cacheDetail by mutableStateOf<OnlineCacheDetail?>(null)
    var cacheItemId by mutableStateOf("")
    var detailOnlineRequested by mutableStateOf(false)
    var cacheLibrary by mutableStateOf<OnlineCacheLibrary?>(null)
    internal var cacheRefreshRequest by mutableStateOf(0)
        private set
    internal fun refreshCacheList() { cacheRefreshRequest++ }
    internal fun cacheFocusAfterRefresh(value: OnlineCacheLibrary, focused: String): String? {
        if (!focused.startsWith("online:cache:")) return null
        val id = focused.removePrefix("online:cache:")
        val previous = cacheLibrary?.items?.indexOfFirst { it.itemId == id } ?: -1
        if (previous < 0) return null
        if (!value.enabled || value.items.isEmpty()) return "online:refresh-cache"
        val next = value.items.indexOfFirst { it.itemId == id }
        if (next >= 0) return focused.takeIf { next != previous }
        return "online:cache:${value.items[previous.coerceAtMost(value.items.lastIndex)].itemId}"
    }
    internal fun cacheRefreshFailed(error: Throwable) {
        if (error is ApiException && (error.status == 401 || error.status == 403 || error.code == "online_state_scope_changed"))
            cacheLibrary = null
    }
    var lineId by mutableStateOf("")
    var item by mutableStateOf<OnlineItemState?>(null)
    var library by mutableStateOf<OnlineLibrary?>(null)
    var libraryOffset by mutableStateOf(0)
    var libraryLoading by mutableStateOf(false)
    var libraryError by mutableStateOf("")
    var health by mutableStateOf<OnlineHealth?>(null)
    var healthLoading by mutableStateOf(false)
    var healthError by mutableStateOf("")
    var notice by mutableStateOf("")
    var starting by mutableStateOf(false)
    var mutating by mutableStateOf(emptySet<String>())
    var keyboard by mutableStateOf(false)
    var autoplay by mutableStateOf(false)
    internal val detailUi = OnlineDetailUiState()

    private var lifetime = 0L
    private val positions = linkedMapOf<String, OnlinePagePosition>()
    internal var pendingFocus: String? = null
    val showingDetail: Boolean get() = detailExternalId.isNotBlank() || cacheItemId.isNotBlank()
    val contentKey: String get() = if (showingDetail) "detail:$detailSourceId:${cacheItemId.ifBlank { detailExternalId }}"
        else if (section == "search") "catalogue:$sourceId:$loadedSelection:$searchPage" else "section:$section"

    internal fun attach(): Long = (++lifetime).also {
        pendingFocus = null
        sourcesLoading = true; searching = false; detailLoading = false
        libraryLoading = section != "search" && section != "cache"; healthLoading = false; starting = false; mutating = emptySet()
    }
    internal fun current(ticket: Long): Boolean = lifetime == ticket
    internal fun detach(ticket: Long) {
        if (current(ticket)) {
            interruptCatalogue()
            lifetime++
            sourcesLoading = false; searching = false; detailLoading = false
            libraryLoading = false; healthLoading = false; starting = false; mutating = emptySet()
        }
    }
    internal fun position(key: String): OnlinePagePosition = positions[key] ?: OnlinePagePosition()
    internal fun savePosition(key: String, position: OnlinePagePosition) {
        positions[key] = position
        while (positions.size > 128) positions.remove(positions.keys.first())
    }

    internal fun interruptCatalogue() {
        if (searching) cataloguePending = true
        searching = false
    }

    internal fun cancelPendingTitle() { pendingSearchTitle = null }

    internal fun takeTitleSearch(): OnlineCatalogSelection? {
        val title = pendingSearchTitle ?: return null
        if (sourcesLoading || sourcesError.isNotBlank() || sources?.enabled != true ||
            sources?.items?.none { it.enabled && it.id == sourceId } != false) return null
        pendingSearchTitle = null
        return OnlineCatalogSelection(sourceId, title)
    }

    /** Recheck bindings after returning from playback or explicitly refreshing sources. */
    internal fun acceptSources(value: OnlineSources): Boolean {
        val old = sources
        val previous = old?.items?.firstOrNull { it.id == sourceId }
        val selected = value.items.firstOrNull { it.id == sourceId && it.enabled }
            ?: value.items.firstOrNull { it.enabled }
        val invalidated = (!value.enabled && cacheItemId.isNotBlank()) || sourceId != selected?.id.orEmpty() || old != null && (
            old.scopeToken != value.scopeToken || old.enabled != value.enabled ||
            previous?.configurationToken != selected?.configurationToken ||
            previous?.browseSupported != selected?.browseSupported ||
            previous?.yearFilterSupported != selected?.yearFilterSupported ||
            previous?.searchFiltersSupported != selected?.searchFiltersSupported)
        if (old == null || old.scopeToken != value.scopeToken || !value.enabled) categoryMemory.clear()
        else if (old != value) {
            val previousSources = old.items.associateBy { it.id }
            categoryMemory.keys.retainAll(value.items.filter { it.enabled && it == previousSources[it.id] }.map { it.id }.toSet())
        }
        sources = value
        sourceId = selected?.id.orEmpty()
        if (invalidated) {
            results = null; searchSession = null; categories = emptyList(); categoryId = ""
            year = ""; yearInput = ""; query = pendingSearchTitle.orEmpty(); loadedQuery = ""
            loadedSelection = null; searchPage = 1; searching = false; searchError = ""; cataloguePending = true
            // Local details can arrive before the catalogue sources, including when the source is disabled.
            val preserveCache = cacheItemId.isNotBlank() && value.enabled && (old == null || old.scopeToken == value.scopeToken)
            if (!preserveCache) {
                detail = null; detailSourceId = ""; detailExternalId = ""; detailError = ""; item = null
                cacheDetail = null; cacheItemId = ""
                detailLoading = false; starting = false; pendingFocus = null
                if (value.enabled && (old == null || old.scopeToken == value.scopeToken))
                    positions.keys.retainAll(setOf("section:cache"))
                else positions.clear()
                detailUi.reset()
            }
            keyboard = false
        }
        if (old != null && (old.scopeToken != value.scopeToken || old.enabled != value.enabled) ||
            cacheLibrary?.let { it.enabled != value.enabled } == true) {
            cacheLibrary = null
            refreshCacheList()
        }
        return invalidated
    }

    /** Only an explicit search submits the editor; filters keep the submitted word. */
    internal fun submittedSelection(supportsFilters: Boolean): OnlineCatalogSelection {
        val word = query.trim()
        return if (word.isEmpty() || supportsFilters)
            OnlineCatalogSelection(sourceId, word, categoryId, year,
                if (word.isNotEmpty() && categories.any { it.id == categoryId && it.parentId.isEmpty() } &&
                    categories.any { it.parentId == categoryId }) "descendants" else "exact")
        else OnlineCatalogSelection(sourceId, word)
    }
    internal fun categorySelection(id: String, scope: String = "exact"): OnlineCatalogSelection =
        OnlineCatalogSelection(sourceId, loadedSelection?.query.orEmpty(), id, year, scope)

    internal fun confirmCategory(tree: OnlineTaxonomy, id: String): OnlineCatalogSelection? {
        val source = sources?.takeIf { it.enabled }?.items?.firstOrNull { it.id == sourceId && it.enabled } ?: return null
        val search = loadedSelection?.browsing == false
        if (!source.browseSupported || search && !source.searchFiltersSupported) return null
        val root = if (id.isEmpty()) "" else tree.rootByCategory[id] ?: return null
        val includeChildren = search && tree.channels.any { it.id == id && it.children.isNotEmpty() }
        val request = categorySelection(id, if (includeChildren) "descendants" else "exact")
        if (loadedSelection == request) return null
        categoryId = id
        if (root.isNotEmpty()) categoryMemory[sourceId] = channelSelections + (root to id)
        return request
    }

    internal fun yearSelection(value: String): OnlineCatalogSelection =
        OnlineCatalogSelection(sourceId, loadedSelection?.query.orEmpty(), categoryId, value,
            loadedSelection?.categoryScope ?: "exact")

    internal fun acceptSearchWindow(value: OnlineSearchSession, request: OnlineCatalogSelection,
                                    base: List<org.jzmedia.tv.data.OnlineSearchItem> = emptyList()) {
        require(value.source.id == request.sourceId && value.query == request.query)
        val previous = searchSession
        if (previous?.sessionId == value.sessionId && previous.version > value.version) return
        val combined = (base + value.items).distinctBy { it.externalId }
        searchSession = value
        results = OnlineSearchPage(value.source, combined, 1, if (value.complete) 1 else 0,
            value.total ?: value.found, value.categories)
        if (value.categories.isNotEmpty()) categories = value.categories
    }
}

/** Pagination and retries use the submitted selection, never unfinished input. */
internal data class OnlineCatalogSelection(val sourceId: String, val query: String = "", val categoryId: String = "", val year: String = "",
                                          val categoryScope: String = "exact") {
    val browsing: Boolean get() = query.isBlank()
}

internal fun onlineSearchSessionEmptyLabel(value: OnlineSearchSession): String = when {
    value.complete -> "没有找到符合这些条件的内容，可清除分类或年份。"
    !value.canContinue && !value.hasMore -> "当前检索尚未完成，请刷新搜索或缩小关键词。"
    value.scanned == 0 -> "暂未读取到匹配内容，可稍后继续检索。"
    else -> "已读取部分中暂未找到匹配内容，可继续检索。"
}

/** Reads and continuation share one recovery allowance for each user action. */
internal class OnlineSearchExpiryRecovery {
    private var rebuilt = false
    suspend fun <T> read(request: suspend () -> T, rebuild: suspend () -> T): T = try {
        request()
    } catch (error: ApiException) {
        if (error.status != 410 || rebuilt) throw error
        rebuilt = true
        rebuild()
    }
}

/** A delayed focus request is valid only until the viewer moves focus elsewhere. */
internal data class OnlineFocusTicket(
    val version: Long, val memoryKey: String, val memoryRevision: Long, val transitionMoves: Long? = null
) {
    fun isCurrent(version: Long, memoryKey: String, memoryRevision: Long): Boolean =
        this.version == version && this.memoryKey == memoryKey && this.memoryRevision == memoryRevision

    fun isCurrent(version: Long, memory: FocusMemory): Boolean {
        if (transitionMoves == null) return isCurrent(version, memory.key, memory.revision)
        if (transitionMoves != memory.directionalMoves) return false
        if (isCurrent(version, memory.key, memory.revision)) return true
        // When the focused result, cache row or detail control leaves composition, Android can select the top bar.
        return this.version == version && memory.key.startsWith("nav:") &&
            memory.revision == memoryRevision + 1
    }
}

internal fun onlineCategoryLabel(categories: List<OnlineCategory>, id: String): String {
    val byId = categories.associateBy { it.id }
    val labels = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    var node = byId[id]
    while (node != null && seen.add(node.id)) {
        labels.add(node.name)
        node = byId[node.parentId]
    }
    return labels.asReversed().joinToString(" / ").ifBlank { "全部分类" }
}

internal data class OnlinePagePosition(val index: Int = 0, val offset: Int = 0, val focus: String = "")

internal fun onlineCacheListError(error: Throwable): String = when {
    error is ApiException && error.status !in 500..599 && error.code != "connection_failed" -> onlineErrorMessage(error)
    error is IOException -> "暂时无法读取服务器上的本地缓存，请稍后刷新。"
    else -> onlineErrorMessage(error)
}

internal fun onlineCacheSummary(item: OnlineCacheItem): String = buildString {
    val unit = if (item.kind == "movie") "条线路" else "集"
    append("${item.sourceName} · 已缓存 ${item.readyCount} / ${item.totalCount} $unit")
    fun add(state: String, label: String) {
        val count = item.stateCounts[state] ?: 0
        if (count > 0) append(" · $count $unit$label")
    }
    add("downloading", "下载中")
    add("queued", "排队中")
    add("paused", "已暂停")
    add("failed", "失败")
    add("deleting", "删除中")
}

internal data class OnlinePlaybackSelection(val position: Double, val scopeToken: String, val writerRevision: Long)

/** A saved version/line is never borrowed for another selected entry. */
internal fun onlinePlaybackSelection(entry: OnlineEntry, state: OnlineItemState?): OnlinePlaybackSelection? {
    val identity = entry.identity ?: return null
    if (!entry.supported || state?.available == false || state != null && state.itemId != identity.itemId) return null
    val progress = state?.selectedProgress?.takeIf { it.identity == identity }
    return OnlinePlaybackSelection(if (progress?.completed == false) progress.position else 0.0,
        state?.scopeToken.orEmpty(), progress?.writerRevision ?: 0)
}

internal fun onlineResumeEntry(detail: OnlineDetail, lineId: String, state: OnlineItemState?): OnlineEntry? =
    state?.lastProgress?.takeIf { it.identity.lineId == lineId }?.let { detail.findEntry(it.identity) }

/** Keep the original episode index so the grid can restore it at any page size. */
internal fun onlinePrepareRecordResume(ui: OnlineDetailUiState, detail: OnlineDetail, identity: OnlineIdentity): OnlineEntry? {
    val entry = detail.findEntry(identity) ?: return null
    val line = detail.lines.firstOrNull { it.id == identity.lineId } ?: return null
    val position = onlineEpisodeIndex(line.entries, identity)
    if (position < 0) return null
    ui.bind(detail.item.id, line.id)
    ui.selectEpisode(position)
    ui.focus(onlineEpisodeKey(line.id, entry, position))
    return entry
}

internal fun onlineAvailabilityReason(reason: String): String = when (reason) {
    "online_disabled" -> "在线点播已关闭，记录仍会保留"
    "online_source_disabled" -> "视频源已停用，记录仍会保留"
    else -> "当前内容暂不可播放，记录仍会保留"
}

internal val onlineLibrarySections = listOf("favorites" to "收藏", "history" to "观看历史")

internal fun onlineSectionFocus(section: String) =
    if (onlineLibrarySections.any { it.first == section }) "online:tab:more" else "online:tab:$section"

internal fun onlineYearChoices(current: Int, selected: String): List<Pair<String, String>> {
    val recent = (0..4).map { (current.coerceIn(1004, 9999) - it).toString() }
    val years = if (selected.isBlank() || selected in recent) recent else recent + selected
    return listOf("" to "全部年份") + years.map { it to "${it}年" } + ("other" to "其他年份")
}

/** Lazy entries have to be brought into composition before their focus can be requested. */
internal fun onlineFocusItemIndex(state: OnlineScreenState, key: String): Int? {
    if (key.startsWith("online:tab:") || key == "online:search") return 0
    val body = 1 + if (state.notice.isNotBlank()) 1 else 0
    if (state.showingDetail) {
        if (key == "online:retry-detail") return body
        return null
    }
    if (state.section != "search") {
        if (state.section == "cache") {
            if (key == "online:refresh-cache") return body
            if (key == "online:retry-library") return body + 1
            return state.cacheLibrary?.items.orEmpty().indexOfFirst { "online:cache:${it.itemId}" == key }
                .takeIf { it >= 0 }?.let { body + 1 + it / state.resultColumns.coerceAtLeast(1) }
        }
        if (key == "online:retry-library") return body
        val rows = state.library?.items.orEmpty()
        if (key == "online:previous-library" || key == "online:next-library") return body + rows.size
        return rows.indexOfFirst { key.startsWith("online:record:${it.item.id}:") }.takeIf { it >= 0 }?.let { body + it }
    }
    if (key == "online:retry-sources") return body
    val source = state.sources?.items?.firstOrNull { it.id == state.sourceId }
    if (key == "online:source-button") return body.takeIf { source != null }
    if (key == "online:root") return body.takeIf { source?.browseSupported == true &&
        (state.loadedSelection?.browsing != false || source.searchFiltersSupported) }
    if (key == "online:year") return body.takeIf { source?.browseSupported == true &&
        (if (state.loadedSelection?.browsing == false) source.searchFiltersSupported else source.yearFilterSupported) }
    val result = body + if (source != null) 1 else 0
    if (key == "online:retry-search") return result
    val rows = state.results?.items.orEmpty()
    val columns = state.resultColumns.coerceAtLeast(1)
    if (state.searchSession != null && key in setOf("online:more-search", "online:refresh-search"))
        return result + 1 + (rows.size + columns - 1) / columns
    if (key == "online:previous-search" || key == "online:next-search") return result + 1 + (rows.size + columns - 1) / columns
    return rows.indexOfFirst { "online:result:${it.externalId}" == key }.takeIf { it >= 0 }?.let { result + 1 + it / columns }
}

/** Keep a remote/system-IME query bounded without cutting a surrogate pair. */
internal fun onlineSearchInput(value: String): String {
    val result = StringBuilder()
    var index = 0
    while (index < value.length) {
        val point = value.codePointAt(index)
        index += Character.charCount(point)
        if (Character.isISOControl(point)) continue
        if (result.length + Character.charCount(point) > 100) break
        result.appendCodePoint(point)
    }
    return result.toString()
}
