package org.jzmedia.tv.playback

import org.jzmedia.tv.data.ApiException
import org.jzmedia.tv.data.OnlineApi
import org.jzmedia.tv.data.OnlineEpisodeDirection

/** A distinct handoff for each lookup, even if a repeated selection returns the same identity. */
class OnlineEpisode(val request: OnlinePlaybackRequest, val direction: OnlineEpisodeDirection,
                    val requiresNetwork: Boolean)

/** Only handoffs without a matching catalogue need a one-time read after the target starts. */
internal suspend fun onlinePlaybackDirections(online: OnlineApi, request: OnlinePlaybackRequest,
                                              localCache: Boolean): Set<OnlineEpisodeDirection> {
    if (request.identity.kind != "episode") return emptySet()
    if (localCache == request.localCache) request.episodeDirections?.let { return it }
    val detail = if (localCache) online.cacheDetail(request.identity.itemId).detail
        else online.detail(request.identity.sourceId, request.externalId)
    return detail.episodeDirections(request.identity)
}

/** A cache snapshot names the adjacent episode without contacting a provider or skipping a gap. */
internal suspend fun resolveOnlineEpisode(online: OnlineApi, current: OnlinePlaybackRequest,
                                         direction: OnlineEpisodeDirection): OnlineEpisode? {
    if (current.identity.kind != "episode") return null
    // A partial download may predate newly published episodes. After an explicit
    // switch to online playback, the live line owns the order. The server still
    // checks the exact target for a local hit when creating the playback session.
    val cached = if (current.localCache) online.cacheDetail(current.identity.itemId) else null
    val detail = cached?.detail ?: online.detail(current.identity.sourceId, current.externalId)
    val entry = detail.adjacentEpisode(current.identity, direction) ?: return null
    val identity = entry.identity ?: return null
    val ready = cached?.isReady(identity) == true
    val requiresNetwork = current.localCache && !ready
    val saved = online.playbackState(identity)
    if (saved != null && current.scopeToken.isNotEmpty() && saved.scopeToken != current.scopeToken)
        throw ApiException(409, "观看身份已变化", "online_state_scope_changed")
    if (saved?.available == false) throw ApiException(409, "当前内容暂不可播放", saved.reason)
    val progress = saved?.selectedProgress
    return OnlineEpisode(OnlinePlaybackRequest(identity, detail.item.title + " · " + entry.label,
        cached?.externalId ?: current.externalId, if (progress?.completed == false) progress.position else 0.0,
        saved?.scopeToken.orEmpty(), progress?.writerRevision ?: 0, autoplay = current.autoplay, localCache = ready,
        episodeDirections = if (requiresNetwork) null else detail.episodeDirections(identity)), direction, requiresNetwork)
}
