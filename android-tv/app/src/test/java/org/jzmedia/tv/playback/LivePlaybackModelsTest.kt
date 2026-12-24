package org.jzmedia.tv.playback

import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.LiveCatalog
import org.jzmedia.tv.data.LiveChannel
import org.jzmedia.tv.data.LiveLine
import org.jzmedia.tv.data.LiveOfficialPage
import org.jzmedia.tv.data.LiveQuality
import org.jzmedia.tv.data.LiveSummary
import org.jzmedia.tv.playback.LiveWatchdog.Action
import org.junit.Assert.*
import org.junit.Test

class LivePlaybackModelsTest {
    private val lines = (1..4).map { LiveLine("line$it", "线路$it", null, true) }
    private val first = LiveChannel("a", 2, "CCTV-10 科教", "央视", emptyList(), false, 0, lines)
    private val main = first.copy(id = "main", number = 3, name = "CCTV-1 综合", aliases = listOf("中央一台"), favorite = true)
    private val local = first.copy(id = "b", number = 5, name = "齐鲁频道", group = "地方台", lastPlayed = 123)
    private val offline = first.copy(id = "offline", number = 8, lines = emptyList(), lastPlayed = 456)

    @Test fun startupChannelUsesRecentPlayableThenCctvOneThenFirstPlayable() {
        assertEquals(local, initialLiveChannel(listOf(first, main, local, offline)))
        assertEquals(main, initialLiveChannel(listOf(first, main, offline)))
        assertEquals(first, initialLiveChannel(listOf(offline, first)))
        assertNull(initialLiveChannel(listOf(offline)))
    }

    @Test fun waitingStopsAtTheFirstPlayableChannelEvenWithOtherPendingLines() = runBlocking {
        val checking = LiveCatalog(true, emptyList(), LiveSummary(0, 3, 1))
        val ready = LiveCatalog(true, listOf(main), LiveSummary(1, 2, 1))
        val results = listOf(checking, ready).iterator()
        val pending = mutableListOf<Int>()
        var waits = 0
        val result = awaitLiveCatalog({ results.next() }, { pending.add(it.summary!!.pending) }, { waits++ })
        assertEquals(listOf(3), pending)
        assertEquals(1, waits)
        assertEquals(main, initialLiveChannel(result.channels))
    }

    @Test fun disabledFailedAndLegacyEmptyDoNotPollOrMisreportUnconfiguredSources() = runBlocking {
        val disabled = LiveCatalog(false, emptyList(), LiveSummary(0, 2, 0))
        val failed = LiveCatalog(true, emptyList(), LiveSummary(0, 0, 3))
        val legacy = LiveCatalog(true, emptyList())
        for (catalog in listOf(disabled, failed, legacy)) {
            assertEquals(catalog, awaitLiveCatalog({ catalog }, { fail("Unexpected polling") }))
        }
        assertTrue(disabled.emptyMessage().contains("未开启"))
        assertTrue(failed.emptyMessage().contains("失败原因"))
        assertTrue(legacy.emptyMessage().contains("暂无可用频道"))
    }

    @Test fun closingDuringChecksCancelsPendingRefresh() = runBlocking {
        var reads = 0
        val checking = LiveCatalog(true, emptyList(), LiveSummary(0, 3, 0))
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitLiveCatalog({ reads++; checking }, {})
            fail("Cancelled playback cannot start")
        }
        job.cancelAndJoin()
        assertEquals(1, reads)
    }

    @Test fun pendingChecksAddChannelsWithoutRetuningOrShowingManualRefresh() = runBlocking {
        val initial = LiveCatalog(true, listOf(main), LiveSummary(1, 2, 0))
        var state = LivePlaybackState(selected = main.id, line = "line2", manual = true,
            playing = true, loading = false).withCatalog(initial)
        val updates = listOf(
            LiveCatalog(true, listOf(main, first), LiveSummary(2, 1, 0)),
            LiveCatalog(true, listOf(main, first, local), LiveSummary(3, 0, 0)),
        ).iterator()
        var waits = 0
        refreshLiveCatalog(false, { updates.next() }, { result ->
            state = state.withCatalog(result)
            assertEquals(main, state.channel)
            assertEquals("line2", state.line)
            assertTrue(state.manual && state.playing && !state.loading && !state.refreshing)
        }, {
            assertTrue(state.pendingChecks)
            assertEquals(++waits, state.channels.size)
        })
        assertEquals(2, waits)
        assertEquals(listOf(main, first, local), state.channels)
        assertFalse(state.pendingChecks)
    }

    @Test fun manualRefreshIsImmediateAndStopsOnDisabledCompleteOrLegacyResults() = runBlocking {
        for (result in listOf(LiveCatalog(false, emptyList(), LiveSummary(0, 2, 0)),
            LiveCatalog(true, listOf(main), LiveSummary(1, 0, 1)), LiveCatalog(true, listOf(main)))) {
            val applied = mutableListOf<LiveCatalog>()
            refreshLiveCatalog(true, { result }, { applied.add(it) }, { fail("Unexpected polling") })
            assertEquals(listOf(result), applied)
            assertFalse(LivePlaybackState().withCatalog(result).pendingChecks)
        }
    }

    @Test fun cancelledBackgroundReadCannotOverwriteAFavoriteOrApplyAfterClosing() = runBlocking {
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            refreshLiveCatalog(false, {
                currentCoroutineContext().cancel()
                LiveCatalog(true, listOf(main.copy(favorite = false)))
            }, { fail("Applied stale catalog") }, {})
        }
        job.join()
        assertTrue(job.isCancelled)
    }

    @Test fun backgroundNetworkFailureStopsAfterOneAttempt() = runBlocking {
        var reads = 0
        try {
            refreshLiveCatalog(false, { reads++; throw IOException() }, { fail("Unexpected update") }, {})
            fail("Expected a refresh failure")
        } catch (_: IOException) {
            assertEquals(1, reads)
        }
    }

    @Test fun refreshingAvailableChannelsDoesNotResetThePlayingChannelOrBringBackRemovedLines() {
        val playing = LivePlaybackState(listOf(main), main.id, line = "line1", playing = true, loading = false)
        val refreshed = playing.withCatalog(LiveCatalog(true, listOf(local, main), LiveSummary(2, 1, 0)))
        assertEquals(main, refreshed.channel)
        assertEquals(2, refreshed.channels.size)
        assertTrue(refreshed.catalogNote.contains("正在检测"))
        val removed = refreshed.withCatalog(LiveCatalog(true, listOf(local), LiveSummary(1, 0, 1)))
        assertTrue(removed.playing)
        assertEquals(main.id, removed.channel?.id)
        assertTrue(removed.channel!!.lines.isEmpty())
        assertEquals(listOf(local), removed.channels)
        assertEquals("line1", removed.line)
    }

    @Test fun filtersUseAliasesNumbersAndOrderedRecentHistory() {
        val channels = listOf(first, main, local, offline)
        assertEquals(listOf(main), liveGroupChannels(channels, "搜索", "中央一台"))
        assertEquals(listOf(main), liveGroupChannels(channels, "搜索", "cctv 1 综合"))
        assertEquals(listOf(main), liveGroupChannels(channels, "搜索", "3"))
        assertEquals(listOf(main), liveGroupChannels(channels, "收藏", ""))
        assertEquals(listOf(local), liveGroupChannels(channels, "地方台", ""))
        assertEquals(listOf(offline, local), liveGroupChannels(channels, "最近", ""))
        assertEquals(first, adjacentLiveChannel(channels, local.id, 1))
        assertEquals(local, adjacentLiveChannel(channels, first.id, -1))
        assertNull(adjacentLiveChannel(listOf(offline), null, 1))
    }

    @Test fun officialPagesCanBeBrowsedWhileCheckingAndNeverEnterTheTuningOrder() = runBlocking {
        val page = LiveOfficialPage("临安综合", "https://web.guangdianyun.tv/tv/2747?uin=3568", listOf("杭州临安"))
        val pages = listOf(page)
        val onlyPages = LiveCatalog(true, emptyList(), officialPages = pages)
        assertTrue(onlyPages.emptyMessage().contains("官网直播"))
        assertFalse(onlyPages.emptyMessage().contains("设置"))
        val checking = LiveCatalog(true, emptyList(), LiveSummary(0, 2, 1), pages)
        val ready = checking.copy(channels = listOf(local), summary = LiveSummary(1, 1, 1))
        val results = listOf(checking, ready).iterator()
        val catalog = awaitLiveCatalog({ results.next() }, {
            assertEquals(pages, it.officialPages)
            assertNull(initialLiveChannel(it.channels))
        }, {})
        val state = LivePlaybackState().withCatalog(catalog)
        assertEquals(pages, state.officialPages)
        assertEquals(listOf(local), state.channels)
        assertEquals(pages, liveGroupPages(pages, OFFICIAL_GROUP, ""))
        assertTrue(liveGroupChannels(state.channels, OFFICIAL_GROUP, "").isEmpty())
        assertEquals(pages, liveGroupPages(pages, "地方台", ""))
        assertEquals(pages, liveGroupPages(pages, "搜索", "杭 州"))
        assertEquals(pages, liveGroupPages(pages, "搜索", "临安综合"))
        assertTrue(liveGroupPages(pages, "搜索", "305").isEmpty())
        assertTrue(liveGroupPages(pages, "收藏", "").isEmpty())
        assertTrue(liveGroupPages(pages, "最近", "").isEmpty())
        assertTrue(state.withCatalog(ready.copy(officialPages = emptyList())).officialPages.isEmpty())
    }

    @Test fun liveRequestsCannotLeaveTheSessionOrOpenAnOnlineVodResource() {
        val api = JzApi("http://localhost:8080/proxy/")
        val sid = "s".repeat(43)
        val root = "/api/live/sessions/$sid/"
        val resource = root + "resources/" + "a".repeat(43)
        val target = "http://localhost:8080/proxy$resource"
        for (path in listOf(resource, "http://localhost:8080$resource", target)) {
            assertEquals(target, onlineSessionMediaUrl(api, sid, path, live = true))
            assertThrows(IOException::class.java) { onlineSessionMediaUrl(api, sid, path) }
        }
        listOf("https://other.example$resource", resource.replace("/live/", "/online/"), resource + "?token=a",
            resource.replace(sid, "h".repeat(43)), root + "resources/short", root + "feedback", "/api/stream/client-info")
            .forEach { url -> assertThrows(IOException::class.java) { onlineSessionMediaUrl(api, sid, url, live = true) } }
    }

    @Test fun initialProbeRunsOnceThenStartupTimeoutTriggersFailover() {
        val watchdog = LiveWatchdog(100)
        assertNull(watchdog.tick(5099, true, false))
        assertEquals(Action.PROBE, watchdog.tick(5100, true, false))
        assertNull(watchdog.tick(8099, true, false))
        assertEquals(Action.FAIL, watchdog.tick(8100, true, false))
    }

    @Test fun stallsMustLastTwoSecondsAndRepeatWithinThirtySecondsOrLastFiveSeconds() {
        val watchdog = LiveWatchdog(0)
        watchdog.frame(250)
        assertNull(watchdog.tick(1000, true, false))
        assertNull(watchdog.tick(2999, true, false))
        assertEquals(Action.STALL, watchdog.tick(3000, true, false))
        assertNull(watchdog.tick(3200, false, true))
        assertNull(watchdog.tick(6000, true, false))
        assertEquals(Action.FAIL, watchdog.tick(8000, true, false))
        val next = LiveWatchdog(0)
        next.frame(30)
        next.tick(100, true, false)
        assertEquals(Action.STALL, next.tick(2100, true, false))
        next.tick(2400, false, true)
        next.tick(40_000, true, false)
        assertEquals(Action.STALL, next.tick(42_000, true, false))
        assertEquals(Action.FAIL, next.tick(45_000, true, false))
    }

    @Test fun automaticRotationIsBoundedUntilAStableMinuteAndNeverRepeatsFailedLines() {
        val budget = LiveRetryBudget()
        assertEquals(LiveRetry.SWITCH, budget.fail("line1", main))
        assertEquals(LiveRetry.SWITCH, budget.fail("line2", main))
        assertEquals(LiveRetry.STOP, budget.fail("line3", main))
        assertEquals(setOf("line1", "line2", "line3"), budget.excluded)
        val watchdog = LiveWatchdog(0)
        watchdog.frame(1000)
        assertNull(watchdog.tick(60_999, false, true))
        assertEquals(Action.STABLE, watchdog.tick(61_000, false, true))
        budget.reset()
        assertEquals(LiveRetry.SWITCH, budget.fail("line1", main))
        assertEquals(LiveRetry.STOP, budget.fail("line1", main))
        budget.reset()
        val two = main.copy(lines = lines.take(2))
        assertEquals(LiveRetry.SWITCH, budget.fail("line1", two))
        assertEquals(LiveRetry.STOP, budget.fail("line2", two))
    }

    @Test fun oneAvailableLineReconnectsOnceWithoutExcludingItEvenBeforeSessionCreation() {
        val single = main.copy(lines = listOf(lines.first(), lines[1].copy(available = false)))
        val budget = LiveRetryBudget()
        assertEquals(LiveRetry.RECONNECT, budget.fail(null, single, 502))
        assertTrue(budget.excluded.isEmpty())
        assertEquals(LiveRetry.STOP, budget.fail("line1", single))
        assertTrue(budget.excluded.isEmpty())
        budget.reset()
        assertEquals(LiveRetry.RECONNECT, budget.fail("line1", single))
        assertEquals(LiveRetry.STOP, budget.fail("line1", single))
        assertEquals(LiveRetry.STOP, budget.fail(null, offline))
    }

    @Test fun authenticationFailuresAndThrottlingDoNotRetryOrConsumeTheLine() {
        for (channel in listOf(main, main.copy(lines = lines.take(1)))) {
            val budget = LiveRetryBudget()
            for (status in listOf(401, 403, 429)) {
                assertEquals(LiveRetry.STOP, budget.fail("line1", channel, status))
                assertTrue(budget.excluded.isEmpty())
            }
        }
    }

    @Test fun preferredSizeAppliesToAutoAndSmoothOnly() {
        assertEquals(1920 to 1080, LiveQuality.AUTO.preferredMaxSize)
        assertEquals(1280 to 720, LiveQuality.SMOOTH.preferredMaxSize)
        assertNull(LiveQuality.HD.preferredMaxSize)
    }
}
