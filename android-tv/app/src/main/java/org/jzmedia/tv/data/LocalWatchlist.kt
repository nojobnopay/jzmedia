package org.jzmedia.tv.data

import org.json.JSONObject

private const val WATCHLIST_PATH = "/api/tv-client/watchlist"
internal const val WATCHLIST_PAGE_SIZE = 36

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

internal suspend fun JzApi.watchlist(library: Long, page: Int): WatchlistPage {
    require(library > 0 && page >= 0)
    val result = requestWatchlist("GET", queryPath(WATCHLIST_PATH, mapOf("media_library" to library,
        "limit" to WATCHLIST_PAGE_SIZE, "offset" to page.toLong() * WATCHLIST_PAGE_SIZE)))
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

internal fun watchlistMembership(value: JSONObject): Boolean =
    value.opt("saved") as? Boolean ?: throw ApiException(0, "服务器返回的想看状态无效，请重试")

internal suspend fun JzApi.watchlistMembership(target: WatchlistTarget): Boolean =
    watchlistMembership(requestWatchlist("GET", target.path))

internal suspend fun JzApi.setWatchlist(target: WatchlistTarget, saved: Boolean): Boolean =
    watchlistMembership(requestWatchlist(if (saved) "PUT" else "DELETE", target.path))
