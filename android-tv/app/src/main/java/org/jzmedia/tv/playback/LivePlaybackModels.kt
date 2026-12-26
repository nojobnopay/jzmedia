package org.jzmedia.tv.playback

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.jzmedia.tv.data.LiveCatalog
import org.jzmedia.tv.data.LiveChannel
import org.jzmedia.tv.data.LiveOfficialPage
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
    val video: VideoStats = VideoStats(),
    val checking: Boolean = false,
    val refreshing: Boolean = false,
    val pendingChecks: Boolean = false,
    val catalogNote: String = "",
    val retained: LiveChannel? = null,
    val officialPages: List<LiveOfficialPage> = emptyList(),
) {
    val channel get() = channels.firstOrNull { it.id == selected } ?: retained?.takeIf { it.id == selected }
    val resolution get() = if (width > 0 && height > 0) "$width × $height" else ""

    /** A catalog update is independent of the playing session, even if its channel left the list. */
    fun withCatalog(catalog: LiveCatalog): LivePlaybackState {
        val pending = catalog.summary?.pending ?: 0
        val failed = catalog.summary?.failed ?: 0
        val note = when {
            pending > 0 -> "还有 $pending 条线路正在检测，频道表将自动更新。"
            failed > 0 -> "$failed 条线路检测失败，可在网页设置的“电视直播”查看原因。"
            else -> "当前有 ${catalog.channels.size} 个可用频道。"
        }
        val keep = channel?.takeUnless { old -> catalog.channels.any { it.id == old.id } }
        return copy(channels = catalog.channels, retained = keep?.copy(lines = emptyList()), officialPages = catalog.officialPages,
            checking = false, refreshing = false, pendingChecks = catalog.hasPendingChecks, catalogNote = note)
    }
}

internal fun LiveCatalog.emptyMessage(): String = when {
    !enabled -> "直播未开启，请先在网页设置的“电视直播”中开启。"
    officialPages.isNotEmpty() -> "当前没有可直接播放的线路。选择“官网直播”，用浏览器观看电视台节目。"
    (summary?.failed ?: 0) > 0 -> "目前没有通过检测的线路，请在网页设置的“电视直播”检查失败原因。"
    else -> "暂无可用频道，请在网页设置的“电视直播”中添加或检查直播源。"
}

/** Only poll before first tune. A ready channel always wins over pending checks for other lines. */
internal suspend fun awaitLiveCatalog(fetch: suspend () -> LiveCatalog, onChecking: (LiveCatalog) -> Unit,
                                      wait: suspend () -> Unit = { delay(5000) }): LiveCatalog {
    while (true) {
        val catalog = fetch()
        currentCoroutineContext().ensureActive()
        val pending = catalog.summary?.pending ?: 0
        if (!catalog.enabled || catalog.channels.isNotEmpty() || pending <= 0) return catalog
        onChecking(catalog)
        wait()
    }
}

private val LiveCatalog.hasPendingChecks get() = enabled && (summary?.pending ?: 0) > 0

/** Manual refresh reads immediately. After tuning, wait for checks without delaying playback. */
internal suspend fun refreshLiveCatalog(manual: Boolean, fetch: suspend () -> LiveCatalog, onUpdate: (LiveCatalog) -> Unit,
                                        wait: suspend () -> Unit = { delay(5000) }) {
    if (!manual) wait()
    while (true) {
        val catalog = fetch()
        currentCoroutineContext().ensureActive()
        onUpdate(catalog)
        if (!catalog.hasPendingChecks) return
        wait()
    }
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

internal const val OFFICIAL_GROUP = "官网直播"
internal val liveGroups = listOf("全部", "收藏", "最近", "央视", "卫视", "地方台")

internal fun liveGroupPages(pages: List<LiveOfficialPage>, group: String, query: String): List<LiveOfficialPage> =
    when (group) {
        OFFICIAL_GROUP, "地方台" -> pages
        "搜索" -> {
            val term = normalizedName(query)
            pages.filter { page ->
                term.isNotEmpty() && (page.aliases + page.name).any { term in normalizedName(it) }
            }
        }
        else -> emptyList()
    }

internal fun liveGroupChannels(channels: List<LiveChannel>, group: String, query: String): List<LiveChannel> = when (group) {
    "全部" -> channels
    OFFICIAL_GROUP -> emptyList()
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
