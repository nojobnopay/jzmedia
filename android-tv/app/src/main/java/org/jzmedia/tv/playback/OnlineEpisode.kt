package org.jzmedia.tv.playback

import org.jzmedia.tv.data.ApiException
import org.jzmedia.tv.data.OnlineApi
import org.jzmedia.tv.data.OnlineEpisodeDirection

/** A distinct handoff for each lookup, even if a repeated selection returns the same identity. */
class OnlineEpisode(val request: OnlinePlaybackRequest, val direction: OnlineEpisodeDirection,
                    val requiresNetwork: Boolean)

/** A cache snapshot names the adjacent episode without contacting a provider or skipping a gap. */
internal suspend fun resolveOnlineEpisode(online: OnlineApi, current: OnlinePlaybackRequest,
                                         direction: OnlineEpisodeDirection): OnlineEpisode? {
    if (current.identity.kind != "episode") return null
    val cached = if (current.localCache) online.cacheDetail(current.identity.itemId)
        else online.cacheLookup(current.identity.sourceId, current.externalId)
    val detail = cached?.detail ?: online.detail(current.identity.sourceId, current.externalId)
    val entry = detail.adjacentEpisode(current.identity, direction) ?: return null
    val identity = entry.identity ?: return null
    val ready = cached?.isReady(identity) == true
    val saved = online.playbackState(identity)
    if (saved != null && current.scopeToken.isNotEmpty() && saved.scopeToken != current.scopeToken)
        throw ApiException(409, "观看身份已变化", "online_state_scope_changed")
    if (saved?.available == false) throw ApiException(409, "当前内容暂不可播放", saved.reason)
    val progress = saved?.selectedProgress
    return OnlineEpisode(OnlinePlaybackRequest(identity, detail.item.title + " · " + entry.label,
        cached?.externalId ?: current.externalId, if (progress?.completed == false) progress.position else 0.0,
        saved?.scopeToken.orEmpty(), progress?.writerRevision ?: 0, autoplay = current.autoplay, localCache = ready,
        episodeDirections = detail.episodeDirections(identity)), direction, requiresNetwork = cached != null && !ready)
}
