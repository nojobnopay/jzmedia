package org.jzmedia.tv.ui

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.jzmedia.tv.data.OnlineCatalogItem
import org.jzmedia.tv.data.OnlineLibrary
import org.jzmedia.tv.data.OnlineLibraryEntry
import org.jzmedia.tv.data.OnlineSearchItem
import org.jzmedia.tv.data.OnlineSearchPage
import org.jzmedia.tv.data.OnlineSearchSession
import org.jzmedia.tv.data.OnlineSource
import org.jzmedia.tv.data.OnlineSources

class OnlineNavigationTest {
    private val source = OnlineSource("src_" + "a".repeat(32), "甲", "maccms", browseSupported = true)
    private fun poster(id: String) = OnlineSearchItem(id, "片名", "", "movie", "")
    private fun library(total: Int, offset: Int): OnlineLibrary {
        val rows = (offset until minOf(total, offset + 20)).map {
            OnlineLibraryEntry(OnlineCatalogItem("item$it", source.id, "movie", "影片$it"),
                source, favorite = true, progress = null, available = true, reason = "")
        }
        return OnlineLibrary(rows, total, 20, offset, 1, "scope")
    }

    @Test fun lastRecordRemovalLandsOnTheLastRemainingRowWithoutUnboundedReads() = runBlocking {
        val requests = mutableListOf<Int>()
        val page = onlineRecordPage(20) { requests.add(it); library(20, it) }
        assertEquals(listOf(20, 0), requests)
        assertEquals("online:record:item19:detail", page.recordFocus(page.items.lastIndex, "favorites"))
        val next = onlineRecordPage(60) { library(23, it) }
        assertEquals(20, next.offset)
        assertEquals("online:record:item22:detail", next.recordFocus(6, "history"))
        var reads = 0
        val empty = onlineRecordPage(20) { reads++; library(0, it) }
        assertEquals(0, empty.offset)
        assertEquals(1, reads)
        assertEquals("online:tab:more", empty.recordFocus(-1, "favorites"))
        val changing = onlineRecordPage(40) { library(if (it == 40) 25 else 20, it) }
        assertEquals(20, changing.offset)
        assertTrue(changing.items.isEmpty())
        assertEquals("online:previous-library", changing.recordFocus(0, "history"))
    }

    @Test fun pageTurnsPreferAnEnabledActionOnTheFirstRecord() = runBlocking {
        val page = onlineRecordPage(20) { library(21, it) }
        assertEquals("online:record:item20:detail", page.recordFocus(0, "favorites"))
        val unavailable = page.copy(items = page.items.map { it.copy(available = false) })
        assertEquals("online:record:item20:more", unavailable.recordFocus(0, "favorites"))
    }

    @Test fun continuationFocusUsesTheFirstNewUniqueResultOrTheRemainingControl() {
        val state = OnlineScreenState()
        val request = OnlineCatalogSelection(source.id, "片名")
        val prefix = listOf(poster("a"), poster("b"))
        val session = OnlineSearchSession("session", 1, source, "config", request.query, "partial",
            listOf(poster("b"), poster("c")), emptyList(), 10, 3, null, true, true, "", 1000)
        state.acceptSearchWindow(session, request, prefix)
        assertEquals("online:result:c", state.continuationFocus(prefix.size))
        assertEquals("online:more-search", state.continuationFocus(3))
        state.acceptSearchWindow(session.copy(version = 2, hasMore = false), request, prefix)
        assertEquals("online:refresh-search", state.continuationFocus(3))
        assertEquals("online:result:a", state.continuationFocus(0))
    }

    @Test fun backRestoresDirectoryPageFiltersAndFocusButDiscoveryKeepsItsCaller() {
        val state = OnlineScreenState().apply {
            sourceId = source.id
            categoryId = "17"; year = "2025"; searchPage = 4
            loadedSelection = directorySelection()
            results = OnlineSearchPage(source, listOf(poster("old")), 4, 9, 180)
        }
        val key = state.contentKey
        val saved = OnlinePagePosition(3, 10, "online:search")
        state.savePosition(key, saved)
        state.rememberDirectory()
        state.loadedSelection = OnlineCatalogSelection(source.id, "雪")
        state.results = null
        state.query = "草稿"
        state.clearFilters()
        assertTrue(state.canReturnToDirectory())
        state.restoreDirectory()
        assertEquals(key, state.contentKey)
        assertEquals(saved, state.position(state.contentKey))
        assertEquals("old", state.results!!.items.first().externalId)
        assertEquals("草稿", state.query)
        assertFalse(state.cataloguePending)
        assertFalse(state.canReturnToDirectory())
        val discovery = OnlineScreenState("雪").apply { loadedSelection = OnlineCatalogSelection(source.id, "雪") }
        assertFalse(discovery.canReturnToDirectory())
    }

    @Test fun filtersRetainSubmittedTextButChangingTheSourceNeverSendsTheDraft() {
        val other = source.copy(id = "src_" + "b".repeat(32))
        val state = OnlineScreenState().apply {
            sourcesLoading = false
            acceptSources(OnlineSources(true, listOf(source, other), "current"))
            query = "未提交"; categoryId = "5"; year = "2024"
            loadedSelection = OnlineCatalogSelection(source.id, "已提交", categoryId, year)
        }
        assertEquals(OnlineCatalogSelection(source.id, "已提交"), state.clearFilters())
        assertEquals("未提交", state.query)
        state.switchCatalogueSource(other.id)
        assertNull(state.takeTitleSearch())
        assertNull(state.loadedSelection)
        assertEquals(OnlineCatalogSelection(other.id), state.directorySelection())
        assertEquals(OnlineCatalogSelection(other.id, "未提交"), state.submittedSelection(true))
        state.acceptSources(OnlineSources(true, listOf(other), "other-viewer"))
        assertEquals("", state.query)
    }
}
