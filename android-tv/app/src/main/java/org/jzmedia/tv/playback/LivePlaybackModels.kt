package org.jzmedia.tv.playback

import org.jzmedia.tv.data.LiveChannel
import org.jzmedia.tv.data.LiveQuality

internal val LiveQuality.preferredMaxSize: Pair<Int, Int>?
    get() = when (this) {
        LiveQuality.AUTO -> 1920 to 1080
        LiveQuality.SMOOTH -> 1280 to 720
        LiveQuality.HD -> null
    }

internal data class LivePlaybackState(
    val channels: List<LiveChannel> = emptyList(),
    val selected: String? = null,
    val quality: LiveQuality = LiveQuality.AUTO,
    val line: String? = null,
    val manual: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val playing: Boolean = false,
    val loading: Boolean = true,
    val message: String = "正在读取频道…",
    val error: String? = null,
    val favoritePending: Boolean = false,
    val notice: String = "",
) {
    val channel get() = channels.firstOrNull { it.id == selected }
    val resolution get() = if (width > 0 && height > 0) "$width × $height" else ""
}

private fun normalizedName(value: String) = value.lowercase().filter { it.isLetterOrDigit() }

internal fun initialLiveChannel(channels: List<LiveChannel>): LiveChannel? {
    val playable = channels.filter { it.available }
    return playable.filter { it.lastPlayed > 0 }.maxByOrNull { it.lastPlayed }
        ?: playable.firstOrNull { channel ->
            (channel.aliases + channel.name).any {
                val name = normalizedName(it)
                name.startsWith("cctv1") && name.getOrNull(5)?.isDigit() != true || name == "央视综合"
            }
        } ?: playable.firstOrNull()
}

internal val liveGroups = listOf("全部", "收藏", "最近", "央视", "卫视", "地方台", "搜索")

internal fun liveGroupChannels(channels: List<LiveChannel>, group: String, query: String): List<LiveChannel> = when (group) {
    "全部" -> channels
    "收藏" -> channels.filter { it.favorite }
    "最近" -> channels.filter { it.lastPlayed > 0 }.sortedByDescending { it.lastPlayed }
    "搜索" -> {
        val term = normalizedName(query)
        channels.filter { channel ->
            term.isNotEmpty() && (term == channel.number.toString() ||
                (channel.aliases + channel.name).any { term in normalizedName(it) })
        }
    }
    else -> channels.filter { it.group == group }
}

internal fun adjacentLiveChannel(channels: List<LiveChannel>, id: String?, direction: Int): LiveChannel? {
    val available = channels.filter { it.available }
    if (available.isEmpty()) return null
    val current = available.indexOfFirst { it.id == id }
    if (current < 0) return if (direction > 0) available.first() else available.last()
    return available[(current + direction + available.size) % available.size]
}

/** Uses a monotonic clock. Each playback attempt owns one timer, including session creation. */
internal class LiveWatchdog(private val startMs: Long) {
    enum class Action { PROBE, STALL, FAIL, STABLE }

    var firstFrame = false
        private set
    private var probed = false
    private var stallStart: Long? = null
    private var reported = false
    private var previousStall: Long? = null
    private var stableStart: Long? = null

    fun frame(now: Long) {
        firstFrame = true
        stableStart = now
    }

    fun tick(now: Long, buffering: Boolean, playing: Boolean): Action? {
        if (!firstFrame) {
            if (now - startMs >= 8000) return Action.FAIL
            if (!probed && now - startMs >= 5000) { probed = true; return Action.PROBE }
            return null
        }
        if (!playing) stableStart = null
        if (!buffering) {
            stallStart = null
            reported = false
            if (playing) {
                val start = stableStart ?: now.also { stableStart = it }
                if (now - start >= 60_000) { stableStart = now; return Action.STABLE }
            }
            return null
        }
        val elapsed = now - (stallStart ?: now.also { stallStart = it })
        if (elapsed >= 5000) return Action.FAIL
        if (!reported && elapsed >= 2000) {
            reported = true
            if (previousStall?.let { now - it <= 30_000 } == true) return Action.FAIL
            previousStall = now
            return Action.STALL
        }
        return null
    }
}

internal enum class LiveRetry { SWITCH, RECONNECT, STOP }

internal fun liveAccessBlocked(status: Int?) = status == 401 || status == 403 || status == 429

/** Prefer a different healthy line. A single available line gets one delayed reconnect. */
internal class LiveRetryBudget {
    val excluded = mutableSetOf<String>()
    private var reconnected = false

    fun fail(line: String?, channel: LiveChannel, status: Int? = null): LiveRetry {
        if (liveAccessBlocked(status)) return LiveRetry.STOP
        val only = channel.lines.singleOrNull { it.available }
        if (only != null && (line == null || only.id == line)) {
            if (reconnected || excluded.isNotEmpty()) return LiveRetry.STOP
            reconnected = true
            return LiveRetry.RECONNECT
        }
        if (line == null || !excluded.add(line)) return LiveRetry.STOP
        return if (excluded.size <= 2 && channel.lines.any { it.available && it.id !in excluded })
            LiveRetry.SWITCH else LiveRetry.STOP
    }

    fun reset() {
        excluded.clear()
        reconnected = false
    }
}
