package org.jzmedia.tv.ui

import org.jzmedia.tv.data.OnlineCatalogItem
import org.jzmedia.tv.data.OnlineCategory
import org.jzmedia.tv.data.OnlineDetail
import org.jzmedia.tv.data.OnlineEntry
import org.jzmedia.tv.data.OnlineIdentity
import org.jzmedia.tv.data.OnlineItemState
import org.jzmedia.tv.data.OnlineLine
import org.jzmedia.tv.data.OnlineProgress
import org.jzmedia.tv.data.OnlineRecommendations
import org.jzmedia.tv.data.OnlineSearchItem
import org.jzmedia.tv.data.OnlineSearchPage
import org.jzmedia.tv.data.OnlineSearchSession
import org.jzmedia.tv.data.OnlineSource
import org.jzmedia.tv.data.OnlineSources
import org.jzmedia.tv.data.ApiException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class OnlineScreenStateTest {
    private val source = OnlineSource("src_" + "1".repeat(32), "Source", "maccms")
    private val item = OnlineCatalogItem("itm_" + "2".repeat(32), source.id, "tv", "Show")
    private fun searchWindow(items: List<OnlineSearchItem> = emptyList(), version: Int = 1,
                             found: Int = items.size, complete: Boolean = false) = OnlineSearchSession(
        "srch_" + "b".repeat(32), version, source, "a".repeat(64), "已提交片名",
        if (complete) "complete" else "partial", items, emptyList(), 100, found,
        if (complete) found else null, !complete, !complete, "", 1000)

    @Test fun confirmedDiscoveryTitleWaitsForAnEnabledSourceAndSubmitsOnlyOnce() {
        val page = OnlineScreenState("  少林足球 ")
        assertNull(page.takeTitleSearch())
        page.sourcesLoading = false
        page.acceptSources(OnlineSources(false, listOf(source)))
        assertEquals("少林足球", page.query)
        assertNull(page.takeTitleSearch())
        page.acceptSources(OnlineSources(true, listOf(source)))
        assertEquals(OnlineCatalogSelection(source.id, "少林足球"), page.takeTitleSearch())
        assertNull(page.takeTitleSearch())
        page.acceptSources(OnlineSources(true, listOf(source)))
        assertNull(page.takeTitleSearch())
    }

    @Test fun onlyAutomaticSelectionFallsBackToTheFirstNonemptyShelf() {
        val rows = listOf(OnlineSearchItem("top", "合成影片", "", "movie", ""))
        val rated = OnlineRecommendations(source, "a".repeat(64), "ready", false, 50,
            emptyList(), emptyList(), rows)
        val page = OnlineScreenState()
        page.acceptRecommendations(rated)
        assertEquals(OnlineShelf.TopRated, page.shelf)
        page.resetRecommendations()
        page.acceptRecommendations(rated.copy(personalized = rows))
        assertEquals(OnlineShelf.Personalized, page.shelf)
        page.resetRecommendations(keepShelf = true)
        page.acceptRecommendations(rated)
        assertEquals(OnlineShelf.TopRated, page.shelf)
        page.chooseShelf(OnlineShelf.Trending)
        page.resetRecommendations(keepShelf = true)
        page.acceptRecommendations(rated)
        assertEquals(OnlineShelf.Trending, page.shelf)
        assertTrue(page.shelf.summary(rated).contains("暂无热度"))
        page.resetRecommendations()
        page.chooseShelf(OnlineShelf.Personalized)
        page.acceptRecommendations(rated)
        assertEquals(OnlineShelf.Personalized, page.shelf)
        page.resetRecommendations()
        page.acceptRecommendations(rated.copy(topRated = emptyList()))
        assertEquals(OnlineShelf.Trending, page.shelf)
    }

    @Test fun recommendationsKeepSeparateShelfPositionsAndRestoreTheRightPosterAfterDetail() {
        val active = source.copy(browseSupported = true, recommendationsSupported = true, configurationToken = "a".repeat(64))
        val rows = List(10) { OnlineSearchItem("pick$it", "合成影片$it", "", "movie", "") }
        val page = OnlineScreenState().apply {
            acceptSources(OnlineSources(true, listOf(active), "b".repeat(64)))
            loadedSelection = OnlineCatalogSelection(active.id, "上次搜索", categoryId = "drama")
            results = OnlineSearchPage(active, rows.take(1), 1, 1, 1)
            section = "recommendations"
            resultColumns = 4
            acceptRecommendations(OnlineRecommendations(active, active.configurationToken, "ready", false, 88,
                rows, emptyList(), rows.reversed()))
        }
        val focus = "online:pick:pick8"
        assertEquals(4, onlineFocusItemIndex(page, focus))
        assertEquals(1, onlineFocusItemIndex(page, "online:source-button"))
        assertEquals(1, onlineFocusItemIndex(page, "online:shelf:Trending"))
        val saved = OnlinePagePosition(2, 5, focus)
        page.savePosition(page.contentKey, saved)
        page.detailExternalId = "pick8"
        page.detailExternalId = ""
        assertEquals(saved, page.position(page.contentKey))
        page.chooseShelf(OnlineShelf.TopRated)
        assertEquals("", page.position(page.contentKey).focus)
        assertEquals(2, onlineFocusItemIndex(page, focus))
        page.detailExternalId = "pick8"
        page.detailExternalId = ""
        assertEquals(OnlineShelf.TopRated, page.shelf)
        page.chooseShelf(OnlineShelf.Personalized)
        assertNull(onlineFocusItemIndex(page, focus))
        assertTrue(page.shelf.summary(page.recommendations!!).contains("收藏"))
        assertTrue(page.shelf.summary(page.recommendations!!.copy(status = "deferred")).contains("稍后"))
        assertTrue(page.shelf.summary(page.recommendations!!.copy(status = "unsupported")).contains("不支持"))
        assertTrue(page.shelf.summary(page.recommendations!!.copy(partial = true)).contains("部分"))
        page.resetRecommendations()
        assertNull(page.recommendations)
        assertEquals("上次搜索", page.loadedSelection!!.query)
        assertEquals("pick0", page.results!!.items.single().externalId)
    }

    @Test fun favoriteChangesKeepTheShelfAndRestoreANearbyPosterWhenTheOldOneDisappears() {
        val rows = List(5) { OnlineSearchItem("pick$it", "合成影片$it", "", "movie", "") }
        val picks = OnlineRecommendations(source, "a".repeat(64), "ready", false, 5, emptyList(), rows, emptyList())
        val focus = "online:pick:pick3"
        val page = OnlineScreenState().apply {
            section = "recommendations"
            acceptRecommendations(picks)
            savePosition(contentKey, OnlinePagePosition(focus = focus))
            detailExternalId = "pick3"
        }
        val request = page.recommendationRequest
        page.recommendationInputsChanged()
        assertNull(page.recommendations)
        assertNotEquals(request, page.recommendationRequest)
        assertTrue(page.showingDetail)
        page.detailExternalId = ""
        page.acceptRecommendations(picks.copy(personalized = rows.filterNot { it.externalId == "pick3" }))
        assertEquals(OnlineShelf.Personalized, page.shelf)
        assertEquals("online:pick:pick4", page.recommendationFocusTarget(focus))
        page.acceptRecommendations(picks.copy(personalized = rows.take(2)))
        assertEquals("online:pick:pick1", page.recommendationFocusTarget(focus))
        page.acceptRecommendations(picks.copy(personalized = rows.reversed()))
        assertEquals(focus, page.recommendationFocusTarget(focus))
        page.recommendationInputsChanged()
        page.acceptRecommendations(picks.copy(trending = rows, personalized = emptyList()))
        assertEquals(OnlineShelf.Personalized, page.shelf)
        assertEquals("online:shelf:Personalized", page.recommendationFocusTarget(focus))
        page.recommendationInputsChanged()
        page.recommendationFailed(ApiException(503, "", "provider_timeout"))
        assertEquals("online:refresh-recommendations", page.recommendationFocusTarget(focus))
        assertEquals("online:source-button", page.recommendationFocusTarget("online:source-button"))
        page.sourcesError = "读取失败"
        assertEquals("online:retry-sources", page.recommendationFocusTarget(focus))
    }

    @Test fun playbackReturnRefreshesSuggestionsOnceWhilePlainDetailReturnKeepsTheSnapshot() {
        val rows = listOf(OnlineSearchItem("pick", "合成影片", "", "movie", ""))
        val picks = OnlineRecommendations(source, "a".repeat(64), "ready", false, 1, rows, rows, emptyList())
        val page = OnlineScreenState().apply {
            section = "recommendations"
            observeRefresh(7)
            chooseShelf(OnlineShelf.Personalized)
            acceptRecommendations(picks)
        }
        val request = page.recommendationRequest
        page.detailExternalId = "pick"
        page.detailExternalId = ""
        page.observeRefresh(7)
        assertSame(picks, page.recommendations)
        assertEquals(request, page.recommendationRequest)
        page.detailExternalId = "pick"
        page.detach(page.attach())
        page.attach()
        page.observeRefresh(8)
        assertTrue(page.showingDetail)
        assertEquals(OnlineShelf.Personalized, page.shelf)
        assertNull(page.recommendations)
        assertEquals(request + 1, page.recommendationRequest)
        page.detailExternalId = ""
        page.acceptRecommendations(picks)
        page.observeRefresh(8)
        assertSame(picks, page.recommendations)
        assertEquals(request + 1, page.recommendationRequest)
    }

    @Test fun recommendationsAreDroppedAfterAnySourceScopeOrCapabilityChange() {
        val active = source.copy(recommendationsSupported = true, configurationToken = "a".repeat(64))
        val initial = OnlineSources(true, listOf(active), "b".repeat(64))
        listOf(initial.copy(scopeToken = "c".repeat(64)), initial.copy(enabled = false),
            initial.copy(items = listOf(active.copy(configurationToken = "d".repeat(64)))),
            initial.copy(items = listOf(active.copy(recommendationsSupported = false)))).forEach { changed ->
            val state = OnlineScreenState()
            state.acceptSources(initial)
            state.section = "recommendations"
            state.acceptRecommendations(OnlineRecommendations(active, active.configurationToken, "ready", false, 1,
                emptyList(), listOf(OnlineSearchItem("1", "合成影片", "", "movie", "")), emptyList()))
            val request = state.recommendationRequest
            assertFalse(state.acceptSources(initial))
            assertNotNull(state.recommendations)
            assertTrue(state.acceptSources(changed))
            assertNull(state.recommendations)
            assertNotEquals(request, state.recommendationRequest)
            if (!changed.enabled || !changed.items.single().recommendationsSupported) assertEquals("search", state.section)
        }
    }

    @Test fun renewedHostAccessKeepsTheDetailAndShelfButDropsOldLeasesAndSearchWindows() {
        val active = source.copy(recommendationsSupported = true, configurationToken = "a".repeat(64))
        val before = OnlineSources(true, listOf(active), "b".repeat(64))
        val after = before.copy(items = listOf(active.copy(configurationToken = "c".repeat(64))))
        val row = OnlineSearchItem("entry", "合成作品", "", "tv", "")
        val page = OnlineScreenState().apply {
            acceptSources(before)
            section = "recommendations"
            chooseShelf(OnlineShelf.TopRated)
            acceptRecommendations(OnlineRecommendations(active, active.configurationToken, "ready", false, 1,
                emptyList(), emptyList(), listOf(row)))
            detailSourceId = active.id; detailExternalId = row.externalId
            categoryId = "drama"; searchSession = searchWindow(listOf(row))
            results = OnlineSearchPage(active, listOf(row), 1, 1, 1)
            cataloguePending = false
        }
        val request = page.recommendationRequest
        val focus = "online:pick:entry"
        val key = "recommendations:${active.id}:${OnlineShelf.TopRated}"
        page.savePosition(key, OnlinePagePosition(focus = focus))
        page.beginHostRefresh()
        assertNull(page.recommendations)
        assertNull(page.results)
        assertNull(page.searchSession)
        assertNotEquals(request, page.recommendationRequest)
        listOf(after.copy(scopeToken = "d".repeat(64)), after.copy(enabled = false), after.copy(items = emptyList())).forEach {
            assertThrows(ApiException::class.java) { page.acceptHostSources(it) }
            assertEquals(before, page.sources)
            assertNull(page.recommendations)
        }
        page.acceptHostSources(after)
        assertEquals(after, page.sources)
        assertTrue(page.showingDetail)
        assertEquals("drama", page.categoryId)
        assertTrue(page.cataloguePending)
        page.detailExternalId = ""
        assertEquals(key, page.contentKey)
        assertEquals(focus, page.position(key).focus)
        page.acceptHostSources(after.copy(items = listOf(active.copy(recommendationsSupported = false))))
        assertEquals("search", page.section)
    }

    @Test fun disabledOrRemovedSourcesRecoverOnlyOncePerActionAndCanReturnToBrowse() {
        val active = source.copy(recommendationsSupported = true, configurationToken = "a".repeat(64))
        val replacement = active.copy(id = "src_" + "2".repeat(32))
        val before = OnlineSources(true, listOf(active), "b".repeat(64))
        val disabled = ApiException(503, "", "online_source_disabled")
        val missing = ApiException(404, "", "online_source_not_found")
        val page = OnlineScreenState().apply { acceptSources(before); section = "recommendations" }
        assertFalse(page.recommendationFailed(ApiException(503, "", "provider_timeout")))
        assertTrue(page.recommendationFailed(disabled))
        assertTrue(page.acceptSources(before.copy(items = listOf(replacement))))
        assertEquals(replacement.id, page.sourceId)
        assertEquals("recommendations", page.section)
        assertEquals("", page.recommendationError)
        assertFalse(page.recommendationFailed(missing))
        assertTrue(page.recommendationError.isNotEmpty())
        page.resetRecommendations(keepShelf = true)
        assertTrue(page.recommendationFailed(missing))
        assertFalse(page.acceptSources(page.sources!!))
        assertTrue(page.recommendationError.isNotEmpty())
        assertFalse(page.recommendationFailed(disabled))
        for (enabled in listOf(false, true)) {
            page.section = "recommendations"
            page.resetRecommendations()
            assertTrue(page.recommendationFailed(disabled))
            assertTrue(page.acceptSources(before.copy(enabled = enabled, items = emptyList())))
            assertEquals("search", page.section)
            assertEquals("", page.sourceId)
            assertEquals(1, onlineFocusItemIndex(page, "online:retry-sources"))
            assertTrue(page.acceptSources(before))
            assertEquals(active.id, page.sourceId)
            assertTrue(page.cataloguePending)
        }
    }

    @Test fun editingWhileSourcesLoadCancelsTheDiscoveryHandoff() {
        val page = OnlineScreenState("原片名")
        page.cancelPendingTitle()
        page.acceptSources(OnlineSources(true, listOf(source)))
        page.sourcesLoading = false
        assertNull(page.takeTitleSearch())
    }

    @Test fun changingSearchFiltersUsesTheSubmittedWordAndPreservesUnsubmittedDrafts() {
        val page = OnlineScreenState().apply {
            sourceId = source.id; query = "还没有搜索的新词"; categoryId = "13"; year = "2026"
            loadedSelection = OnlineCatalogSelection(source.id, "已提交片名", "13", "2026")
        }
        val category = page.categorySelection("2", "descendants")
        assertEquals("已提交片名", category.query)
        assertEquals("2026", category.year)
        assertEquals("descendants", category.categoryScope)
        assertEquals("还没有搜索的新词", page.query)
        val year = page.yearSelection("")
        assertEquals("已提交片名", year.query)
        assertEquals("13", year.categoryId)
        assertEquals("", year.year)
        assertEquals("", page.categorySelection("").categoryId)
    }

    @Test fun categoryConfirmationOnlySubmitsChangedVisibleChoicesWithTheCommittedWordAndYear() {
        val tree = onlineTaxonomy(listOf(OnlineCategory("tv", "剧集"), OnlineCategory("crime", "悬疑剧", "tv")))
        val page = OnlineScreenState().apply {
            acceptSources(OnlineSources(true, listOf(source.copy(browseSupported = true, searchFiltersSupported = true))))
            query = "未提交"; year = "2026"
            loadedSelection = OnlineCatalogSelection(source.id, "已提交", year = year)
        }
        assertNull(page.confirmCategory(tree, "unknown"))
        assertNull(page.confirmCategory(tree, ""))
        assertTrue(page.channelSelections.isEmpty())
        val root = page.confirmCategory(tree, "tv")
        assertEquals(OnlineCatalogSelection(source.id, "已提交", "tv", "2026", "descendants"), root)
        page.loadedSelection = root
        assertNull(page.confirmCategory(tree, "tv"))
        assertEquals(OnlineCatalogSelection(source.id, "已提交", "crime", "2026"), page.confirmCategory(tree, "crime"))
        assertEquals("未提交", page.query)
        page.loadedSelection = OnlineCatalogSelection(source.id, categoryId = "crime", year = page.year)
        assertEquals(OnlineCatalogSelection(source.id, categoryId = "tv", year = "2026"), page.confirmCategory(tree, "tv"))
        page.acceptSources(OnlineSources(true, listOf(source.copy(browseSupported = true))))
        page.loadedSelection = OnlineCatalogSelection(source.id, "旧服务搜索")
        assertNull(page.confirmCategory(tree, "tv"))
        assertTrue(page.channelSelections.isEmpty())
    }

    @Test fun rememberedChoicesAreScopedBySourceAndRootAndDiscardedWhenBindingsChange() {
        val a = source.copy(browseSupported = true)
        val b = a.copy(id = "src_" + "2".repeat(32))
        val tree = onlineTaxonomy(listOf(OnlineCategory("tv", "剧集"), OnlineCategory("crime", "悬疑剧", "tv"),
            OnlineCategory("city", "都市剧", "tv"), OnlineCategory("film", "电影")))
        val page = OnlineScreenState()
        val sources = OnlineSources(true, listOf(a, b), "a".repeat(64))
        page.acceptSources(sources)
        page.confirmCategory(tree, "crime")
        page.confirmCategory(tree, "film")
        page.confirmCategory(tree, "")
        assertEquals(mapOf("tv" to "crime", "film" to "film"), page.channelSelections)
        page.sourceId = b.id
        assertTrue(page.channelSelections.isEmpty())
        page.confirmCategory(tree, "city")
        page.sourceId = a.id
        assertEquals("crime", page.channelSelections["tv"])
        page.acceptSources(sources.copy(items = listOf(a.copy(configurationToken = "new"), b)))
        assertTrue(page.channelSelections.isEmpty())
        page.sourceId = b.id
        assertEquals("city", page.channelSelections["tv"])
        page.acceptSources(sources.copy(scopeToken = "b".repeat(64)))
        assertTrue(page.channelSelections.isEmpty())
    }

    @Test fun submittingAWordPreservesFiltersAndSearchRootsIncludeAllTheirDescendants() {
        val page = OnlineScreenState().apply {
            sourceId = source.id; query = " 新片名 "; categoryId = "2"; year = "2026"
            categories = listOf(OnlineCategory("2", "连续剧"), OnlineCategory("13", "国产剧", "2"))
        }
        assertEquals(OnlineCatalogSelection(source.id, "新片名", "2", "2026", "descendants"), page.submittedSelection(true))
        assertEquals(OnlineCatalogSelection(source.id, "新片名"), page.submittedSelection(false))
        page.query = ""
        assertEquals(OnlineCatalogSelection(source.id, categoryId = "2", year = "2026"), page.submittedSelection(true))
    }

    @Test fun progressiveWindowsAppendWithoutDuplicatesAndKeepTheSamePositionKey() {
        val first = OnlineSearchItem("one", "One", "", "movie", "")
        val next = OnlineSearchItem("two", "Two", "", "tv", "")
        val selection = OnlineCatalogSelection(source.id, "已提交片名", "2", categoryScope = "descendants")
        val page = OnlineScreenState().apply { sourceId = source.id; loadedSelection = selection }
        page.acceptSearchWindow(searchWindow(listOf(first), found = 2), selection)
        val key = page.contentKey
        val old = page.results!!.items
        page.acceptSearchWindow(searchWindow(listOf(next), version = 2, found = 2), selection, old)
        page.acceptSearchWindow(searchWindow(listOf(next), version = 2, found = 2), selection, old)
        assertEquals(listOf("one", "two"), page.results!!.items.map { it.externalId })
        assertEquals(key, page.contentKey)
        page.acceptSearchWindow(searchWindow(listOf(first), version = 1, found = 2), selection)
        assertEquals(listOf("one", "two"), page.results!!.items.map { it.externalId })
        assertNull(page.searchSession!!.total)
        assertEquals(0, page.results!!.pageCount)
    }

    @Test fun searchCapabilityDowngradeDiscardsAnOldProgressiveSession() {
        val current = source.copy(browseSupported = true, searchFiltersSupported = true, configurationToken = "a".repeat(64))
        val page = OnlineScreenState().apply {
            acceptSources(OnlineSources(true, listOf(current), "b".repeat(64)))
            searchSession = searchWindow()
        }
        assertTrue(page.acceptSources(OnlineSources(true, listOf(current.copy(searchFiltersSupported = false)), "b".repeat(64))))
        assertNull(page.searchSession)
        assertNull(page.loadedSelection)
    }

    @Test fun anUnreadOrPartialEmptyPrefixNeverClaimsThereAreNoSearchResults() {
        assertFalse(onlineSearchSessionEmptyLabel(searchWindow()).contains("没有找到"))
        assertTrue(onlineSearchSessionEmptyLabel(searchWindow().copy(scanned = 0)).contains("暂未读取"))
        assertTrue(onlineSearchSessionEmptyLabel(searchWindow().copy(canContinue = false, hasMore = false)).contains("缩小关键词"))
        assertTrue(onlineSearchSessionEmptyLabel(searchWindow(complete = true)).contains("没有找到"))
    }

    @Test fun anExpiredContinuationRebuildsOnlyOnceAndDiscardsThePreviousPrefix() = runBlocking {
        val expiry = OnlineSearchExpiryRecovery()
        var offset = 40
        var prefix = listOf("old")
        var rebuilt = 0
        // A cached GET can succeed after the fresh period, while POST /more expires.
        assertEquals("cached", expiry.read({ "cached" }, { error("unexpected rebuild") }))
        val result = expiry.read({ throw ApiException(410, "expired", "online_search_session_expired") }) {
            offset = 0; prefix = emptyList(); rebuilt++
            "new first window"
        }
        assertEquals("new first window", result)
        assertEquals(0, offset); assertTrue(prefix.isEmpty()); assertEquals(1, rebuilt)
        try {
            expiry.read({ throw ApiException(410, "expired again", "online_search_session_expired") }) { rebuilt++; "unexpected" }
            fail("a second expiry must remain an error")
        } catch (error: ApiException) { assertEquals(410, error.status) }
        assertEquals(1, rebuilt)
    }

    @Test fun progressiveLoadMoreTargetsTheFooterAndUnsupportedFiltersHaveNoFocusTarget() {
        val selection = OnlineCatalogSelection(source.id, "已提交片名")
        val page = OnlineScreenState().apply {
            sourceId = source.id; loadedSelection = selection
            sources = OnlineSources(true, listOf(source.copy(browseSupported = true, searchFiltersSupported = true)))
            acceptSearchWindow(searchWindow(listOf(OnlineSearchItem("one", "One", "", "tv", ""))), selection)
        }
        assertEquals(4, onlineFocusItemIndex(page, "online:more-search"))
        assertEquals(4, onlineFocusItemIndex(page, "online:refresh-search"))
        page.sources = OnlineSources(true, listOf(source.copy(browseSupported = true)))
        assertNull(onlineFocusItemIndex(page, "online:root"))
        assertNull(onlineFocusItemIndex(page, "online:year"))
    }
    private val line = "ln_" + "3".repeat(32)
    private val otherLine = "ln_" + "4".repeat(32)
    private val identity = OnlineIdentity(source.id, item.id, "episode", "ep_" + "5".repeat(32), line)
    private val entry = OnlineEntry("Episode", identity, "mp4", true, "")
    private val scope = "a".repeat(64)
    private fun progress(selected: OnlineIdentity = identity, completed: Boolean = false) =
        OnlineProgress(selected, 18.5, 24.0, true, completed, 100.0, 7)
    private fun state(selected: OnlineProgress? = progress(), available: Boolean = true) =
        OnlineItemState(item.id, true, selected, selected, available, "", 0, scope)
    private fun detail() = OnlineDetail(source, item, "", "2026", listOf(OnlineLine(line, "Main", listOf(entry))))

    @Test fun selectedLineRestoresOnlyItsOwnPositionAndWriterWithTheFrozenScope() {
        val saved = onlinePlaybackSelection(entry, state())!!
        assertEquals(18.5, saved.position, 0.0)
        assertEquals(7, saved.writerRevision)
        assertEquals(scope, saved.scopeToken)
        val other = onlinePlaybackSelection(entry, state(progress(identity.copy(lineId = otherLine))))!!
        assertEquals(0.0, other.position, 0.0)
        assertEquals(0, other.writerRevision)
        assertEquals(scope, other.scopeToken)
    }

    @Test fun replayStartsAtZeroButKeepsTheWriterRevisionRequiredForTheNewClaim() {
        val replay = onlinePlaybackSelection(entry, state(progress(completed = true)))!!
        assertEquals(0.0, replay.position, 0.0)
        assertEquals(7, replay.writerRevision)
    }

    @Test fun missingOptionalRecordsDoNotBlockMediaButUnavailableOrWrongItemsDo() {
        assertEquals(OnlinePlaybackSelection(0.0, "", 0), onlinePlaybackSelection(entry, null))
        assertNull(onlinePlaybackSelection(entry, state(available = false)))
        assertNull(onlinePlaybackSelection(entry.copy(supported = false), state()))
        assertNull(onlinePlaybackSelection(entry, state().copy(itemId = "itm_" + "9".repeat(32))))
    }

    @Test fun resumeNeverQuietlySwitchesLinesOrRestoresARemovedEpisode() {
        assertEquals(entry, onlineResumeEntry(detail(), line, state()))
        assertNull(onlineResumeEntry(detail(), otherLine, state()))
        assertNull(onlineResumeEntry(detail(), line, state(progress(identity.copy(episodeId = "ep_" + "6".repeat(32))))))
    }

    @Test fun recordResumeRestoresTheExactLineAndTheGroupContainingEpisode105() {
        val identities = (1..110).map { number -> identity.copy(episodeId = "ep_" + "%032x".format(number), lineId = otherLine) }
        val entries = identities.mapIndexed { index, value -> OnlineEntry("第${index + 1}集", value, "hls", true, "") }
        val selected = identities[104]
        val program = detail().copy(lines = listOf(OnlineLine(line, "First", listOf(entry)), OnlineLine(otherLine, "Second", entries)))
        val ui = OnlineDetailUiState()
        assertEquals(entries[104], onlinePrepareRecordResume(ui, program, selected))
        assertEquals(104, ui.episodeAnchor)
        assertEquals(onlineEpisodeKey(otherLine, entries[104], 104), ui.pendingFocus)
        ui.bind(program.item.id, otherLine)
        assertEquals(104, ui.episodeAnchor)
        assertNull(onlinePrepareRecordResume(ui, program, selected.copy(episodeId = "ep_" + "f".repeat(32))))
    }

    @Test fun lazyFocusTargetsFollowResultsAndNoticeWhileDialogKeyboardAddsNoRow() {
        val page = OnlineScreenState()
        page.results = OnlineSearchPage(source, listOf(
            OnlineSearchItem("one", "One", "", "movie", ""), OnlineSearchItem("two", "Two", "", "tv", "")), 1, 2, 4)
        assertEquals(2, onlineFocusItemIndex(page, "online:result:two"))
        page.keyboard = true; page.notice = "A saving notice"
        assertEquals(3, onlineFocusItemIndex(page, "online:result:two"))
        assertNull(onlineFocusItemIndex(page, "online:result:removed"))
        page.detailSourceId = source.id; page.detailExternalId = "one"; page.detail = detail(); page.lineId = line
        assertEquals(2, onlineFocusItemIndex(page, "online:retry-detail"))
        assertNull(onlineFocusItemIndex(page, "online:entry:${identity.episodeId}"))
    }

    @Test fun gridRestorationFindsTheCorrectLazyRowAtDifferentFontSizes() {
        val page = OnlineScreenState()
        page.sourceId = source.id
        page.sources = OnlineSources(true, listOf(source.copy(browseSupported = true, yearFilterSupported = true)))
        page.results = OnlineSearchPage(source, (0..10).map { OnlineSearchItem("id$it", "Item $it", "", "movie", "") }, 2, 3, 24)
        page.resultColumns = 5
        assertEquals(5, onlineFocusItemIndex(page, "online:result:id10"))
        assertEquals(6, onlineFocusItemIndex(page, "online:next-search"))
        page.resultColumns = 3
        assertEquals(6, onlineFocusItemIndex(page, "online:result:id10"))
        assertEquals(7, onlineFocusItemIndex(page, "online:next-search"))
        assertEquals(1, onlineFocusItemIndex(page, "online:root"))
        assertEquals(1, onlineFocusItemIndex(page, "online:year"))
        assertEquals(1, onlineFocusItemIndex(page, "online:source-button"))
        assertEquals(0, onlineFocusItemIndex(page, "online:search"))
        assertNull(onlineFocusItemIndex(page, "online:keyboard"))
        assertNull(onlineFocusItemIndex(page, "online:query"))
    }

    @Test fun secondarySectionsReturnToMoreAndYearChoicesPreserveCustomValues() {
        for (section in listOf("history", "favorites")) assertEquals("online:tab:more", onlineSectionFocus(section))
        for (section in listOf("search", "cache", "continue"))
            assertEquals("online:tab:$section", onlineSectionFocus(section))
        assertEquals(listOf("", "2026", "2025", "2024", "2023", "2022", "1999", "other"),
            onlineYearChoices(2026, "1999").map { it.first })
        assertEquals(1, onlineYearChoices(2026, "2026").count { it.first == "2026" })
    }

    @Test fun yearStatusRowsKeepResultFocusPositionsWithoutInventingUnsupportedFilterTargets() {
        val page = OnlineScreenState()
        page.sourceId = source.id
        page.results = OnlineSearchPage(source, listOf(OnlineSearchItem("one", "One", "", "movie", "")), 1, 2, 2)
        page.sources = OnlineSources(true, listOf(source))

        assertEquals(3, onlineFocusItemIndex(page, "online:result:one"))
        assertEquals(4, onlineFocusItemIndex(page, "online:next-search"))
        assertEquals(2, onlineFocusItemIndex(page, "online:retry-search"))
        assertNull(onlineFocusItemIndex(page, "online:root"))
        assertNull(onlineFocusItemIndex(page, "online:year"))

        page.sources = OnlineSources(true, listOf(source.copy(yearFilterSupported = true)))
        assertNull(onlineFocusItemIndex(page, "online:year"))
        page.sources = OnlineSources(true, listOf(source.copy(browseSupported = true)))
        assertEquals(1, onlineFocusItemIndex(page, "online:root"))
        assertNull(onlineFocusItemIndex(page, "online:year"))
        page.sources = OnlineSources(true, listOf(source.copy(browseSupported = true, yearFilterSupported = true)))
        assertEquals(1, onlineFocusItemIndex(page, "online:year"))
        assertEquals(3, onlineFocusItemIndex(page, "online:result:one"))
    }

    @Test fun catalogueReturnPositionIsIsolatedBySourceFilterAndPage() {
        val page = OnlineScreenState()
        page.sourceId = source.id
        page.loadedSelection = OnlineCatalogSelection(source.id, categoryId = "41", year = "2026")
        page.searchPage = 2
        val savedKey = page.contentKey
        val saved = OnlinePagePosition(8, 12, "online:result:show")
        page.savePosition(savedKey, saved)
        page.query = "Unsubmitted input"
        assertEquals(savedKey, page.contentKey)
        page.searchPage = 3
        assertNotEquals(savedKey, page.contentKey)
        assertEquals(OnlinePagePosition(), page.position(page.contentKey))
        page.searchPage = 2
        page.detailSourceId = source.id; page.detailExternalId = "show"
        assertNotEquals(savedKey, page.contentKey)
        page.detailExternalId = ""
        assertEquals(saved, page.position(page.contentKey))
        page.loadedSelection = OnlineCatalogSelection(source.id, categoryId = "42")
        assertNotEquals(savedKey, page.contentKey)
    }

    @Test fun pendingFocusCannotOverrideANewerRemoteOrNavigationSelection() {
        val ticket = OnlineFocusTicket(4, "online:root", 9)
        assertTrue(ticket.isCurrent(4, "online:root", 9))
        assertFalse(ticket.isCurrent(5, "online:root", 9))
        assertFalse(ticket.isCurrent(4, "nav:online", 10))
        // Returning to the same key does not revive the old ticket.
        assertFalse(ticket.isCurrent(4, "online:root", 11))
    }

    @Test fun categoryLabelsKeepTheSourceHierarchyAndBoundBrokenParentChains() {
        val categories = listOf(OnlineCategory("1", "电视剧"), OnlineCategory("2", "国产剧", "1"),
            OnlineCategory("3", "年代剧", "2"), OnlineCategory("4", "孤立项", "missing"))
        assertEquals("电视剧 / 国产剧 / 年代剧", onlineCategoryLabel(categories, "3"))
        assertEquals("孤立项", onlineCategoryLabel(categories, "4"))
        assertEquals("全部分类", onlineCategoryLabel(categories, "unknown"))
        assertEquals("B / A", onlineCategoryLabel(listOf(OnlineCategory("a", "A", "b"), OnlineCategory("b", "B", "a")), "a"))
    }

    private fun loadedCatalogue(): OnlineScreenState = OnlineScreenState().apply {
        val current = source.copy(browseSupported = true, yearFilterSupported = true, configurationToken = "1".repeat(64))
        acceptSources(OnlineSources(true, listOf(current), "a".repeat(64)))
        searchPage = 7; searching = true; searchError = "Old failure"
        categoryId = "41"; year = "2026"; yearInput = "2026"
        loadedSelection = OnlineCatalogSelection(source.id, categoryId = categoryId, year = year)
        results = OnlineSearchPage(current, listOf(OnlineSearchItem("one", "One", "", "tv", "")), 7, 8, 80)
        cataloguePending = false
    }

    @Test fun unavailableSourceFallsBackToTheFirstPageWithoutOldFiltersOrBusyState() {
        val page = loadedCatalogue()
        val replacement = source.copy(id = "src_" + "9".repeat(32), browseSupported = true)
        assertTrue(page.acceptSources(OnlineSources(true, listOf(replacement), "a".repeat(64))))
        assertEquals(replacement.id, page.sourceId)
        assertEquals(1, page.searchPage)
        assertFalse(page.searching)
        assertEquals("", page.searchError)
        assertEquals("", page.year)
        assertEquals("", page.categoryId)
        assertNull(page.loadedSelection)
        assertTrue(page.cataloguePending)
        assertTrue(page.channelSelections.isEmpty())
    }

    @Test fun sourceCapabilityDowngradesDiscardUnusableYearAndDirectorySelection() {
        val page = loadedCatalogue()
        val current = page.sources!!
        assertTrue(page.acceptSources(current.copy(items = listOf(current.items.single().copy(yearFilterSupported = false)))))
        assertEquals("", page.year); assertEquals("", page.yearInput)
        assertEquals(1, page.searchPage); assertNull(page.results)
        assertNull(page.loadedSelection)
    }

    @Test fun authoritativeReadsKeepUnchangedPagesButRetireChangedProcessOrConfigurationBindings() {
        val page = loadedCatalogue()
        val current = page.sources!!
        assertFalse(page.acceptSources(current))
        assertNotNull(page.results); assertEquals(7, page.searchPage)
        assertFalse(page.cataloguePending)
        assertTrue(page.acceptSources(current.copy(scopeToken = "b".repeat(64))))
        assertNull(page.results); assertTrue(page.cataloguePending)
        val configured = loadedCatalogue()
        assertTrue(configured.acceptSources(current.copy(items = listOf(current.items.single().copy(configurationToken = "2".repeat(64))))))
        assertNull(configured.results); assertEquals(1, configured.searchPage)
    }

    @Test fun leavingDuringALoadClearsBusyAndSchedulesOnlyTheInterruptedSelectionForReturn() {
        val page = loadedCatalogue()
        val selected = page.loadedSelection
        page.interruptCatalogue()
        assertFalse(page.searching)
        assertTrue(page.cataloguePending)
        assertEquals(selected, page.loadedSelection)
        page.cataloguePending = false
        page.interruptCatalogue()
        assertFalse(page.cataloguePending)
    }

    @Test fun oldSearchOnlySourcesKeepSearchWithoutInventingDirectoryFilters() {
        val page = OnlineScreenState()
        page.acceptSources(OnlineSources(true, listOf(source)))
        assertEquals(0, onlineFocusItemIndex(page, "online:search"))
        assertNull(onlineFocusItemIndex(page, "online:root"))
        page.acceptSources(OnlineSources(true, listOf(source.copy(browseSupported = true))))
        assertEquals(1, onlineFocusItemIndex(page, "online:root"))
    }

    @Test fun leavingTheOnlinePageDuringALoadRestartsItOnTheNextMount() {
        val page = loadedCatalogue()
        val ticket = page.attach()
        page.searching = true; page.cataloguePending = false
        page.detach(ticket)
        assertFalse(page.searching)
        assertTrue(page.cataloguePending)
        val next = page.attach()
        assertFalse(page.current(ticket))
        assertTrue(page.current(next))
        assertTrue(page.cataloguePending)
    }

    @Test fun remoteAndImeInputKeepsUnicodeCharactersWholeAndDropsControlKeys() {
        val character = String(Character.toChars(0x1F3AC))
        assertEquals("电影AB", onlineSearchInput("电影\nA\tB"))
        val value = onlineSearchInput("a".repeat(99) + character)
        assertEquals("a".repeat(99), value)
        assertFalse(value.any(Character::isSurrogate))
        assertEquals(character.repeat(50), onlineSearchInput(character.repeat(51)))
    }
}
