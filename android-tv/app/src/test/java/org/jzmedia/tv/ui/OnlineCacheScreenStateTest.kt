package org.jzmedia.tv.ui

import org.jzmedia.tv.data.*
import org.junit.Assert.*
import org.junit.Test

class OnlineCacheScreenStateTest {
    private val source = OnlineSource("src_" + "1".repeat(32), "Source", "maccms")
    private val item = OnlineCatalogItem("itm_" + "2".repeat(32), source.id, "tv", "Show")
    private val detail = OnlineDetail(source, item, "", "2026", emptyList())
    private val scope = "a".repeat(64)
    @Test fun failedTasksAreReachableAcrossLinesWithoutSkippingDisabledEntries() {
        val a = "ln_" + "a".repeat(32)
        val b = "ln_" + "b".repeat(32)
        val lines = listOf(a, b).map { id ->
            OnlineLine(id, id, (1..3).map { n ->
                OnlineEntry("第${n}集", OnlineIdentity(source.id, item.id, "episode", "ep_" + "$n".repeat(32), id), "hls", false, "cache_not_ready")
            })
        }
        val first = lines[0].entries[2].identity!!
        val last = lines[1].entries[1].identity!!
        val positions = failedPositions(detail.copy(lines = lines), setOf(last, first))
        assertEquals(FailedPosition(a, 2), positions.nextFailure(a, -1))
        assertEquals(FailedPosition(b, 1), positions.nextFailure(a, 2))
        assertEquals(FailedPosition(a, 2), positions.nextFailure(b, 1))
        val failed = OnlineCacheEntry(first, "failed")
        val snapshot = OnlineCacheDetail(detail, "1", listOf(failed))
        assertEquals(15_000L, cachePollDelay(snapshot, false))
        assertEquals(2_500L, cachePollDelay(snapshot.copy(entries = listOf(failed.copy(state = "queued"))), false))
        assertNull(cachePollDelay(snapshot.copy(entries = listOf(failed.copy(state = "ready"))), false))
        assertTrue(cacheRetryFeedback(3, 2).contains("1 项未重试"))
    }
    private fun page() = OnlineScreenState().apply {
        acceptSources(OnlineSources(true, listOf(source), scope))
        this.detail = this@OnlineCacheScreenStateTest.detail
        detailSourceId = source.id; detailExternalId = "show_1"; cacheItemId = this@OnlineCacheScreenStateTest.item.id
        cacheDetail = OnlineCacheDetail(this@OnlineCacheScreenStateTest.detail, "show_1", emptyList())
    }

    @Test fun disablingASourceKeepsItsLocalSnapshotAndFocus() {
        val page = page()
        page.detailUi.focus("detail:more")
        assertTrue(page.acceptSources(OnlineSources(true, listOf(source.copy(enabled = false)), scope)))
        assertEquals(detail, page.detail)
        assertNotNull(page.cacheDetail)
        assertEquals("detail:more", page.detailUi.pendingFocus)
        assertTrue(page.showingDetail)
    }

    @Test fun globalDisableOrViewingScopeChangeDiscardsTheCachedDetail() {
        for (sources in listOf(OnlineSources(false, listOf(source), scope),
            OnlineSources(true, listOf(source), "b".repeat(64)))) {
            val page = page()
            page.acceptSources(sources)
            assertNull(page.detail)
            assertNull(page.cacheDetail)
            assertFalse(page.showingDetail)
        }
    }

    @Test fun cacheListUsesItsOwnFocusAndScrollPositions() {
        val page = OnlineScreenState().apply {
            section = "cache"
            cacheLibrary = OnlineCacheLibrary(true, listOf(OnlineCacheItem(this@OnlineCacheScreenStateTest.item.id, source.id, "Show", "Source", 1, 3)))
        }
        val key = page.contentKey
        page.savePosition(key, OnlinePagePosition(2, 20, "online:cache:${item.id}"))
        assertEquals(2, onlineFocusItemIndex(page, "online:cache:${item.id}"))
        assertEquals(1, onlineFocusItemIndex(page, "online:refresh-cache"))
        assertEquals(2, onlineFocusItemIndex(page, "online:retry-library"))
        page.cacheItemId = item.id
        assertTrue(page.showingDetail)
        page.cacheItemId = ""
        assertEquals(key, page.contentKey)
        assertEquals("online:cache:${item.id}", page.position(key).focus)
        assertEquals(20, page.position(key).offset)
    }

    @Test fun cacheSummaryShowsTheNonzeroTaskStatesWithoutExpandingEpisodes() {
        val show = OnlineCacheItem(item.id, source.id, "Show", "Source", 2, 6,
            mapOf("queued" to 2, "downloading" to 1, "failed" to 1))
        assertEquals("Source · 已缓存 2 / 6 集 · 1 集下载中 · 2 集排队中 · 1 集失败", onlineCacheSummary(show))
        assertEquals("Source · 已缓存 2 / 2 集", onlineCacheSummary(show.copy(totalCount = 2, stateCounts = emptyMap())))
        assertEquals("Source · 已缓存 1 / 2 条线路 · 1 条线路排队中", onlineCacheSummary(
            show.copy(readyCount = 1, totalCount = 2, stateCounts = mapOf("queued" to 1), kind = "movie")))
    }

    @Test fun wallShowsTheCurrentEpisodeAndKeepsIndeterminateAndCompletedTasksDistinct() {
        val identity = OnlineIdentity(source.id, item.id, "episode", "ep_" + "2".repeat(32), "ln_" + "3".repeat(32))
        val task = OnlineCacheEntry(identity, "downloading", "第32集", downloadedBytes = 68, totalBytes = 100)
        val show = OnlineCacheItem(item.id, source.id, "Show", "Source", 30, 2000,
            mapOf("downloading" to 1, "failed" to 1, "queued" to 1968), activeEntry = task)
        assertEquals("第32集", cacheBadge(show).label)
        assertEquals("1 集失败", cacheFailureLabel(show))
        assertEquals("68%", cachePercent(cacheBadge(show).fraction))
        assertEquals("正在缓存", cacheBadge(show.copy(activeEntry = null)).label)
        assertEquals("", cachePercent(cacheBadge(show.copy(activeEntry = task.copy(totalBytes = 0))).fraction))
        assertEquals("download", cacheBadge(show.copy(activeEntry = task.copy(downloadedBytes = 100))).icon)
        val stopped = show.copy(activeEntry = null, stateCounts = mapOf("failed" to 1))
        assertEquals("30/2000 集", cacheBadge(stopped).label)
        assertEquals("1 集失败", cacheFailureLabel(stopped))
        assertEquals("1 条线路失败", cacheFailureLabel(stopped.copy(kind = "movie")))
        assertEquals("缓存失败", cacheFailureLabel(stopped.copy(kind = "movie", readyCount = 0, totalCount = 1)))
        assertEquals("等待下载", cacheBadge(stopped.copy(stateCounts = mapOf("queued" to 1))).label)
        assertEquals("68%", cachePercent(cacheBadge(show.copy(stateCounts = mapOf("paused" to 1),
            activeEntry = task.copy(state = "paused"))).fraction))
        val ready = stopped.copy(readyCount = 2000, stateCounts = emptyMap())
        assertEquals("", cacheFailureLabel(ready))
        assertEquals("2000/2000 集", cacheBadge(ready).label)
        assertEquals("已缓存", cacheBadge(ready.copy(kind = "movie", readyCount = 1, totalCount = 1)).label)
        assertEquals("1.5 MiB", cacheBytes(1572864))
    }

    @Test fun wallRestoresTheActualPosterRowAtDifferentWidthsAndAfterReordering() {
        val shows = (1..19).map { OnlineCacheItem("itm_" + it.toString().padStart(32, '0'), source.id, "Show $it", "Source", 1, 1) }
        val all = OnlineCacheLibrary(true, shows)
        val page = OnlineScreenState().apply { section = "cache"; cacheLibrary = all; resultColumns = 6 }
        val key = "online:cache:${shows.last().itemId}"
        assertEquals(5, onlineFocusItemIndex(page, key))
        page.resultColumns = 4
        page.notice = "notice"
        assertEquals(7, onlineFocusItemIndex(page, key))
        assertEquals(key, page.cacheFocusAfterRefresh(all.copy(items = shows.reversed()), key))
        assertNull(page.cacheFocusAfterRefresh(all, key))
    }

    @Test fun cacheRefreshPreservesTheFocusedShowOrMovesToTheNearestRemainingRow() {
        fun row(number: Int) = OnlineCacheItem("itm_" + number.toString().repeat(32), source.id, "Show $number", "Source", 1, 4)
        val shows = listOf(row(1), row(2), row(3))
        val all = OnlineCacheLibrary(true, shows)
        val page = OnlineScreenState().apply { cacheLibrary = all }
        val focused = "online:cache:${shows[1].itemId}"
        assertNull(page.cacheFocusAfterRefresh(all.copy(items = shows.reversed()), focused))
        val smaller = all.copy(items = shows - shows[1])
        assertEquals("online:cache:${shows[2].itemId}", page.cacheFocusAfterRefresh(smaller, focused))
        assertEquals("online:refresh-cache", page.cacheFocusAfterRefresh(all.copy(items = emptyList()), focused))
        assertEquals("online:refresh-cache", page.cacheFocusAfterRefresh(all.copy(enabled = false), focused))
        assertNull(page.cacheFocusAfterRefresh(smaller, "online:tab:cache"))
    }

    @Test fun onlyTheCurrentAuthorizedCacheSurvivesARefreshOrSourceChange() {
        val page = page()
        val list = OnlineCacheLibrary(true, listOf(OnlineCacheItem(item.id, source.id, "Show", "Source", 1, 2)))
        page.cacheLibrary = list
        page.cacheRefreshFailed(ApiException(503, "slow"))
        assertSame(list, page.cacheLibrary)
        page.acceptSources(OnlineSources(true, listOf(source.copy(enabled = false)), scope))
        assertSame(list, page.cacheLibrary)
        val before = page.cacheRefreshRequest
        page.acceptSources(OnlineSources(true, listOf(source), "b".repeat(64)))
        assertNull(page.cacheLibrary)
        assertTrue(page.cacheRefreshRequest > before)
        for (status in listOf(401, 403)) {
            page.cacheLibrary = list
            page.cacheRefreshFailed(ApiException(status, "denied"))
            assertNull(page.cacheLibrary)
        }
    }

    @Test fun aCacheDetailOpenedWhileTheInitialSourceReadIsPendingSurvivesThatRead() {
        val page = OnlineScreenState().apply {
            section = "cache"; cacheItemId = this@OnlineCacheScreenStateTest.item.id; detailSourceId = source.id; detailLoading = true
        }
        assertTrue(page.acceptSources(OnlineSources(true, listOf(source), scope)))
        assertTrue(page.showingDetail)
        assertTrue(page.detailLoading)
        assertEquals(item.id, page.cacheItemId)
    }

    @Test fun firstSourceResponseCanDisableAnInFlightCacheDetailBeforeAnySourceWasSelected() {
        val page = OnlineScreenState().apply {
            section = "cache"; cacheItemId = this@OnlineCacheScreenStateTest.item.id
            cacheLibrary = OnlineCacheLibrary(true, emptyList())
            detailLoading = true
        }
        assertTrue(page.acceptSources(OnlineSources(false, emptyList(), scope)))
        assertFalse(page.showingDetail)
        assertFalse(page.detailLoading)
        assertNull(page.cacheLibrary)
    }

    @Test fun detailEntryAndReturnAllowAutomaticNavigationFallbackUntilTheViewerMoves() {
        for (origin in listOf("online:cache:${item.id}", "online:result:1", "online:record:1:detail", "detail:next")) {
            val memory = FocusMemory(origin)
            val strict = OnlineFocusTicket(7, memory.key, memory.revision)
            val ticket = strict.copy(transitionMoves = memory.directionalMoves)
            memory.focused("nav:search")
            assertTrue(ticket.isCurrent(7, memory))
            assertFalse(strict.isCurrent(7, memory))
            assertFalse(ticket.isCurrent(8, memory))
            memory.movingFocus()
            assertFalse(ticket.isCurrent(7, memory))
            memory.focused("nav:home")
            assertFalse(ticket.isCurrent(7, memory))
        }
    }

    @Test fun temporaryCacheErrorsNameTheServerAndKeepViewingErrorsSpecific() {
        for (error in listOf(ApiException(503, "busy"), ApiException(0, "timeout", "connection_failed"), java.io.IOException("timeout")))
            assertTrue(onlineCacheListError(error).contains("服务器上的本地缓存"))
        assertEquals(onlineErrorMessage(ApiException(401, "denied")), onlineCacheListError(ApiException(401, "denied")))
    }
}
