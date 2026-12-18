package org.jzmedia.tv.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

private const val WATCHLIST_PATH = "/api/tv-client/watchlist"
internal const val WATCHLIST_PAGE_SIZE = 36
private const val HOME_WATCHLIST_LIMIT = 12
private const val HOME_WATCHLIST_CONCURRENCY = 3

internal data class WatchlistTarget(val kind: String, val id: Long, val library: Long) {
    init {
        require(kind == "movie" || kind == "show")
        require(id > 0 && library > 0)
    }

    val path: String get() = queryPath("$WATCHLIST_PATH/$kind/$id", mapOf("media_library" to library))
    val focusKey: String get() = "watchlist:$kind:$id"
}

internal fun watchlistTarget(kind: String, id: Long, library: Long): WatchlistTarget? =
    if ((kind == "movie" || kind == "show") && id > 0 && library > 0) WatchlistTarget(kind, id, library) else null

internal data class WatchlistItem(val target: WatchlistTarget, val row: JSONObject)
internal data class WatchlistPage(val items: List<WatchlistItem>, val hasMore: Boolean)
internal data class WatchlistLibrary(val id: Long, val name: String)
internal data class HomeWatchlist(val items: List<WatchlistItem>, val incomplete: Boolean = false)

internal suspend fun JzApi.watchlistLibraries(): List<WatchlistLibrary> {
    fun invalidLibraries(): Nothing = throw ApiException(0, "服务器返回的媒体库列表无效，请重试")
    val rows = get("/api/media-libraries").optJSONArray("items") ?: invalidLibraries()
    return (0 until rows.length()).mapNotNull { index ->
        val row = rows.optJSONObject(index) ?: invalidLibraries()
        if (!row.optBoolean("enabled", true)) return@mapNotNull null
        val id = row.optLong("id").takeIf { it > 0 } ?: invalidLibraries()
        WatchlistLibrary(id, row.text("name").ifBlank { "媒体库 #$id" })
    }.distinctBy { it.id }
}

internal suspend fun JzApi.watchlist(library: Long, page: Int): WatchlistPage =
    watchlistPage(library, page, WATCHLIST_PAGE_SIZE)

private suspend fun JzApi.watchlistPage(library: Long, page: Int, limit: Int): WatchlistPage {
    require(library > 0 && page >= 0)
    val result = requestWatchlist("GET", queryPath(WATCHLIST_PATH, mapOf("media_library" to library,
        "limit" to limit, "offset" to page.toLong() * limit)))
    fun invalidPage(): Nothing = throw ApiException(0, "服务器返回的想看清单无效，请重试")
    val rows = result.optJSONArray("items") ?: invalidPage()
    val hasMore = result.opt("has_more") as? Boolean ?: invalidPage()
    val items = (0 until rows.length()).map { index ->
        val row = rows.optJSONObject(index) ?: invalidPage()
        val target = watchlistTarget(row.text("kind"), row.optLong("id"), library) ?: invalidPage()
        WatchlistItem(target, row)
    }
    return WatchlistPage(items.distinctBy { it.target }, hasMore)
}

private suspend fun JzApi.watchlistPreview(library: Long): List<WatchlistItem> =
    watchlistPage(library, 0, HOME_WATCHLIST_LIMIT).items.take(HOME_WATCHLIST_LIMIT)

private suspend fun JzApi.libraryPreview(source: WatchlistLibrary): Result<List<WatchlistItem>> {
    return try {
        val items = watchlistPreview(source.id)
        for (item in items) {
            item.row.put("media_library_id", source.id).put("media_library_name", source.name)
        }
        Result.success(items)
    } catch (e: ApiException) {
        // A session or scope failure invalidates every library in the preview.
        if (e.status == 401 || e.status == 403 || e.status == 409) throw e
        Result.failure(e)
    }
}

internal suspend fun JzApi.homeWatchlist(library: Long): HomeWatchlist {
    require(library >= 0)
    if (library > 0) return HomeWatchlist(watchlistPreview(library))

    val pages = mutableListOf<List<WatchlistItem>>()
    var failure: Throwable? = null
    for (batch in watchlistLibraries().chunked(HOME_WATCHLIST_CONCURRENCY)) {
        val results = coroutineScope {
            batch.map { source -> async { libraryPreview(source) } }.awaitAll()
        }
        for (result in results) {
            result.onSuccess { pages.add(it) }.onFailure { failure = it }
        }
        if (pages.count { it.isNotEmpty() } >= HOME_WATCHLIST_LIMIT) break
    }
    if (pages.isEmpty()) failure?.let { throw it }

    // The wire format preserves newest-first order per library but has no timestamps.
    val items = (0 until HOME_WATCHLIST_LIMIT).asSequence()
        .flatMap { index -> pages.asSequence().mapNotNull { it.getOrNull(index) } }
        .take(HOME_WATCHLIST_LIMIT).toList()
    return HomeWatchlist(items, incomplete = failure != null)
}

internal fun watchlistMembership(value: JSONObject): Boolean =
    value.opt("saved") as? Boolean ?: throw ApiException(0, "服务器返回的想看状态无效，请重试")

internal suspend fun JzApi.watchlistMembership(target: WatchlistTarget): Boolean =
    watchlistMembership(requestWatchlist("GET", target.path))

internal suspend fun JzApi.setWatchlist(target: WatchlistTarget, saved: Boolean): Boolean =
    watchlistMembership(requestWatchlist(if (saved) "PUT" else "DELETE", target.path))
