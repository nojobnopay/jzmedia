package org.jzmedia.tv.ui

import org.jzmedia.tv.data.JzApi

internal val JzApi.canFindWithAi: Boolean get() = supportsAiDiscovery && viewing?.mode != "children"

internal fun discoveryRoute(searchKind: String = "all") = TvRoute("discovery", title = when (searchKind) {
    "movie" -> "movie"
    "show" -> "tv"
    else -> "all"
})

private val navigationSources = setOf("home", "movies", "shows", "collections", "online", "search")
private val navigationPages = navigationSources + setOf("settings", "libraries")
private val detailSections = mapOf(
    "movie" to "movies",
    "show" to "shows",
    "season" to "shows",
    "episode" to "shows",
    "collection" to "collections",
    "actor-works" to "search",
    "discovery" to "search",
)

private val TvRoute.channelKind: String get() = if (kind == "watchlist") "home" else kind

/** Keep a detail page in the channel that opened it, including nested search results. */
fun navigationSection(routes: List<TvRoute>): String {
    val current = routes.lastOrNull()?.channelKind ?: return "home"
    if (current in navigationPages) return current
    val fallback = detailSections[current] ?: return "home"
    return routes.asReversed().firstOrNull { it.channelKind in navigationSources }?.channelKind ?: fallback
}
