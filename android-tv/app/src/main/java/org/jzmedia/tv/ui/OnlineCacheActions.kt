package org.jzmedia.tv.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.jzmedia.tv.data.ApiException
import org.jzmedia.tv.data.OnlineCacheDetail
import org.jzmedia.tv.data.OnlineDetail
import org.jzmedia.tv.data.OnlineIdentity

/** Bound to a single open cache detail. Only the current screen may consume a reply. */
internal class OnlineCacheActions {
    var refreshRequest by mutableIntStateOf(0)
        private set
    var refreshing by mutableStateOf(false)
    var retrying by mutableStateOf(false)
    var message by mutableStateOf("")
    var requestUnlock by mutableStateOf(false)

    fun refresh(feedback: String = "") {
        message = feedback
        refreshing = true
        refreshRequest++
    }
}

internal fun cachePollDelay(snapshot: OnlineCacheDetail, failedRead: Boolean): Long? = when {
    snapshot.hasActiveTasks -> if (failedRead) 6_000L else 2_500L
    // A web retry can restart a completely stopped queue.
    snapshot.failures.isNotEmpty() -> 15_000L
    else -> null
}

internal fun cacheRetryFeedback(count: Int, retried: Int): String = when (retried) {
    0 -> "没有任务重新排队，请核对缓存状态和存储空间"
    count -> "已重新排队 $count 项"
    else -> "已重新排队 $retried 项，另有 ${count - retried} 项未重试"
}

internal fun cacheRetryError(error: Exception): String = when ((error as? ApiException)?.status) {
    401 -> "访问被拒绝，请检查连接令牌和观看身份"
    403 -> "需要管理权限，请重新解锁后重试"
    404, 405 -> "此服务端不支持批量重试，请在网页管理缓存"
    503 -> "暂时无法重试，请检查在线服务和存储空间"
    else -> "未能确认重试结果，请先刷新缓存状态"
}

internal data class FailedPosition(val lineId: String, val index: Int)

/** Use catalogue order rather than task creation order, including non-playable entries. */
internal fun failedPositions(detail: OnlineDetail, failed: Set<OnlineIdentity>): List<FailedPosition> =
    if (failed.isEmpty()) emptyList() else buildList {
        for (line in detail.lines) line.entries.forEachIndexed { index, entry ->
            if (entry.identity in failed) add(FailedPosition(line.id, index))
        }
    }

internal fun List<FailedPosition>.nextFailure(lineId: String, position: Int): FailedPosition? {
    val current = indexOf(FailedPosition(lineId, position))
    return if (current >= 0) get((current + 1) % size) else firstOrNull { it.lineId == lineId } ?: firstOrNull()
}
