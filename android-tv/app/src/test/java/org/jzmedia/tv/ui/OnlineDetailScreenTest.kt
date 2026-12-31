package org.jzmedia.tv.ui

import org.jzmedia.tv.data.OnlineEntry
import org.jzmedia.tv.data.OnlineCacheEntry
import org.jzmedia.tv.data.OnlineIdentity
import org.jzmedia.tv.data.OnlineCatalogItem
import org.jzmedia.tv.data.OnlineDetail
import org.jzmedia.tv.data.OnlineItemState
import org.jzmedia.tv.data.OnlineLine
import org.jzmedia.tv.data.OnlineProgress
import org.jzmedia.tv.data.OnlineSource
import org.junit.Assert.*
import org.junit.Test

class OnlineDetailScreenTest {
    private val source = "src_" + "1".repeat(32)
    private val item = "itm_" + "2".repeat(32)
    private val line = "ln_" + "3".repeat(32)
    private val otherLine = "ln_" + "4".repeat(32)

    private fun entry(index: Int, supported: Boolean = true): OnlineEntry {
        val identity = OnlineIdentity(source, item, "episode", "ep_" + index.toString(16).padStart(32, '0'), line)
        return OnlineEntry(if (index == 51) "番外 · 特别长的标题" else "第${index + 1}集", identity,
            if (supported) "hls" else null, supported, if (supported) "" else "host_not_allowed")
    }

    @Test fun compactHeroAndInitialFocusKeepTheEpisodeGridNearTheFirstViewport() {
        assertEquals(120f, onlineDetailPosterWidthDp(800f), 0f)
        assertEquals(96f, onlineDetailPosterWidthDp(600f), 0f)
        assertEquals("detail:play", onlineDetailInitialFocusKey(true, true, false))
        assertEquals("detail:more", onlineDetailInitialFocusKey(false, true, false))
        assertEquals("detail:more", onlineDetailInitialFocusKey(true, false, false))
        assertEquals("detail:more", onlineDetailInitialFocusKey(true, true, true))
    }

    @Test fun restoredEpisodeScrollReservesTheStickyHeaderButOtherActionsDoNot() {
        assertEquals(-76f, onlineDetailScrollDistance(0f, 56f, 500f, 60f, 16f, "detail:entry:line:episode"), 0f)
        assertEquals(-76f, onlineDetailScrollDistance(0f, 56f, 500f, 60f, 16f, "detail:unavailable:line:51"), 0f)
        assertEquals(-16f, onlineDetailScrollDistance(0f, 56f, 500f, 60f, 16f, "detail:next"), 0f)
        assertEquals(0f, onlineDetailScrollDistance(100f, 56f, 500f, 60f, 16f, "detail:entry:line:episode"), 0f)
        assertEquals(-44f, onlineDetailScrollDistance(0f, 56f, 100f, 80f, 16f, "detail:entry:line:episode"), 0f)
    }

    @Test fun capacityUsesWholeRowsWithRoomForMarginsAndLargerText() {
        val grid = onlineEpisodeGrid(1016f, 205f, 1f)
        assertEquals(10, grid.columns)
        assertEquals(4, grid.rows)
        assertEquals(40, grid.capacity)
        assertEquals(30, onlineEpisodeGrid(1016f, 199f, 1f).capacity)
        assertTrue(onlineEpisodeGrid(1016f, 205f, 1.35f).capacity < grid.capacity)
        assertTrue(onlineEpisodeGrid(1250f, 310f, 1f).capacity > grid.capacity)
        assertEquals(1, onlineEpisodeGrid(32f, -1f, 1f).capacity)
    }

    @Test fun originalPositionsIncludeUnavailableEntriesAndPageBoundariesAreExplicit() {
        assertTrue(OnlineEpisodePage(0, 40, 0, false).positions.isEmpty())
        val single = OnlineEpisodePage(1, 40, 141, false)
        assertEquals(listOf(0), single.positions)
        assertNull(single.previous)
        assertNull(single.next)
        val entries = (0 until 51).map { entry(it, supported = it != 49) }
        val page = OnlineEpisodePage(entries.size, 40, 49, false)
        assertEquals((40..50).toList(), page.positions)
        assertEquals(0, page.previous)
        assertNull(page.next)
        assertFalse(entries[page.positions[9]].supported)
        assertEquals("媒体主机尚未加入此来源允许列表", onlineEntryUnavailableReason(entries[49]))
        assertEquals("当前线路不支持直接播放，请选择其他线路", onlineEntryUnavailableReason(entries[49].copy(reason = "other")))
    }

    @Test fun jumpHonorsProviderNumbersAndGapsOrUsesPositionsForUnnumberedEntries() {
        val entries = listOf(entry(0), entry(51), entry(1998).copy(label = "第01999集：旅途"), entry(1999))
        assertEquals(2, onlineEpisodeJumpIndex(entries, 1999))
        assertEquals(3, onlineEpisodeJumpIndex(entries, 2000))
        assertEquals(-1, onlineEpisodeJumpIndex(entries, 2))
        assertEquals(-1, onlineEpisodeJumpIndex(entries, 2001))
        assertEquals(0, onlineEpisodeJumpIndex(listOf(entry(51)), 1))
        assertEquals(16, onlineEpisodeNumber("S01E16"))
        assertEquals(18, onlineEpisodeNumber("EP018"))
    }

    @Test fun jumpsUseTheEpisodeBeforeASubtitleInsteadOfItsListPosition() {
        val entries = listOf("第１０集（上）", "第11集尾声", "第 12 話〈下〉", "Ｓ０１Ｅ１３：终章").mapIndexed { i, label ->
            entry(i).copy(label = label)
        }
        assertEquals(-1, onlineEpisodeJumpIndex(entries, 1))
        entries.indices.forEach { assertEquals(it, onlineEpisodeJumpIndex(entries, it + 10)) }
        assertNull(onlineEpisodeNumber("123abc"))
    }

    @Test fun episodeStatusDistinguishesUnknownSizesAndReportsLiveProgress() {
        val task = OnlineCacheEntry(entry(31).identity!!, "downloading")
        assertEquals("未缓存", onlineEpisodeStatus(null))
        assertEquals("下载中", onlineEpisodeStatus(task))
        assertEquals("下载中 34 MiB", onlineEpisodeStatus(task.copy(downloadedBytes = 34L * 1024 * 1024)))
        assertEquals("已暂停 25%", onlineEpisodeStatus(task.copy(state = "paused", totalBytes = 4, downloadedBytes = 1)))
        assertEquals("下载中 68%  1 MiB/s", onlineEpisodeStatus(task.copy(
            totalResources = 100, completedResources = 68, speedBytesPerSecond = 1048576)))
        assertEquals("缓存失败", onlineEpisodeStatus(task.copy(state = "failed")))
        assertEquals("已缓存", onlineEpisodeStatus(task.copy(state = "ready")))
    }

    @Test fun hostRepairEntryChecksEveryLineAndReturnsToMoreAfterTheBlockIsRemoved() {
        val (base, _) = detailWithLastProgress()
        assertFalse(onlineDetailNeedsHosts(base))
        assertEquals("detail:more", onlineDetailHostReturnFocus(base))
        assertEquals("detail:more", onlineDetailHostReturnFocus(null))
        val blocked = base.copy(lines = base.lines + OnlineLine("ln_" + "6".repeat(32), "Blocked",
            listOf(OnlineEntry("Extra", null, null, false, "host_not_allowed"))))
        assertTrue(onlineDetailNeedsHosts(blocked))
        assertEquals("detail:hosts", onlineDetailHostReturnFocus(blocked))
        assertTrue(onlineDetailNeedsHosts(blocked.copy(lines = listOf(blocked.lines.last().copy(entries =
            listOf(OnlineEntry("Extra", null, null, false, "target_host_not_allowed")))))))
        assertFalse(onlineDetailNeedsHosts(blocked.copy(lines = listOf(blocked.lines.last().copy(entries =
            listOf(OnlineEntry("Extra", null, null, false, "unsupported_format")))))))
    }

    @Test fun twoThousandEpisodesAreReachableInEitherDirectionWithoutReorderingTheLine() {
        val entries = List(2000) { entry(it) }
        for (reversed in listOf(false, true)) {
            var anchor = if (reversed) entries.lastIndex else 0
            val visited = mutableListOf<Int>()
            do {
                val page = OnlineEpisodePage(entries.size, 42, anchor, reversed)
                assertTrue(page.positions.size in 1..42)
                assertEquals(visited.getOrNull(visited.size - 42), page.previous)
                visited.addAll(page.positions)
                anchor = page.next ?: break
            } while (true)
            assertEquals(if (reversed) entries.indices.reversed().toList() else entries.indices.toList(), visited)
        }
        assertEquals("番外 · 特别长的标题", entries[51].label)
        assertEquals("第2000集", entries.last().label)
    }

    @Test fun pageFollowsTheFocusedIdentityAcrossResizeAndSnapshots() {
        val entries = List(2000) { entry(it) }
        val ui = OnlineDetailUiState()
        ui.bind(item, line)
        val target = entries[1998]
        ui.selectEpisode(1998, onlineEpisodeKey(line, target, 1998))
        for (capacity in listOf(20, 40, 72)) {
            val page = OnlineEpisodePage(entries.size, capacity, ui.currentPosition(entries, line), false)
            assertTrue(1998 in page.positions)
        }
        assertEquals(1997, ui.currentPosition(entries.drop(1), line))
    }

    @Test fun locatingSavedEntryRequiresTheExactSupportedLineIdentity() {
        val entries = (0 until 52).map { entry(it, supported = it != 50) }
        assertEquals(51, onlineEpisodeIndex(entries, entries[51].identity))
        assertEquals(-1, onlineEpisodeIndex(entries, entries[50].identity))
        assertEquals(-1, onlineEpisodeIndex(entries, entries[51].identity!!.copy(lineId = otherLine)))
        assertEquals(-1, onlineEpisodeIndex(entries, null))
    }

    @Test fun focusKeysUseStableIdentityAndUnavailableRowsRemainDistinct() {
        val selected = entry(3)
        assertEquals(onlineEpisodeKey(line, selected, 3), onlineEpisodeKey(line, selected, 7))
        assertNotEquals(onlineEpisodeKey(line, selected, 3), onlineEpisodeKey(otherLine, selected, 3))
        val unsupported = OnlineEntry("番外", null, null, false, "invalid")
        assertNotEquals(onlineEpisodeKey(line, unsupported, 1), onlineEpisodeKey(line, unsupported, 2))
    }

    @Test fun episodeAndFocusPersistAcrossPlaybackButResetForNewContentAndLines() {
        val ui = OnlineDetailUiState()
        ui.bind(item, line)
        ui.selectEpisode(4); ui.updateReversed(true); ui.focused("detail:entry:$line:ep_id")
        ui.scrollIndex = 9; ui.scrollOffset = 22
        ui.bind(item, line)
        assertEquals(4, ui.episodeAnchor); assertTrue(ui.reversed)
        assertEquals("detail:entry:$line:ep_id", ui.lastFocusKey)
        assertEquals(9, ui.scrollIndex); assertEquals(22, ui.scrollOffset)
        ui.bind(item, otherLine, 2000)
        assertEquals(1999, ui.episodeAnchor); assertTrue(ui.reversed)
        val target = "detail:entry:$otherLine:ep_id"
        ui.selectEpisode(1); ui.focus(target)
        // The recomposition after the parent applies the selected line must
        // not reset the page or discard the explicit saved-entry focus.
        ui.bind(item, otherLine)
        assertEquals(1, ui.episodeAnchor); assertEquals(target, ui.pendingFocus)
        ui.bind("itm_" + "5".repeat(32), line)
        assertEquals(0, ui.episodeAnchor); assertFalse(ui.reversed)
        assertEquals("", ui.lastFocusKey); assertEquals(0, ui.scrollIndex)
    }

    private fun detailWithLastProgress(): Pair<OnlineDetail, OnlineItemState> {
        val saved = entry(51).copy(identity = entry(51).identity!!.copy(lineId = otherLine))
        val detail = OnlineDetail(OnlineSource(source, "Source", "maccms"),
            OnlineCatalogItem(item, source, "tv", "Show"), "", "2026",
            listOf(OnlineLine(line, "First", listOf(entry(0))), OnlineLine(otherLine, "Second", listOf(saved))))
        val progress = OnlineProgress(saved.identity!!, 30.0, 300.0, true, false, 100.0, 1)
        return detail to OnlineItemState(item, false, progress, null, true, "", 0, "a".repeat(64))
    }

    @Test fun openingLiveDetailDropsOnlyTheCacheActionAndKeepsTheSelectedLineAndEpisode() {
        val (detail, state) = detailWithLastProgress()
        val ui = OnlineDetailUiState()
        ui.bind(item, otherLine)
        ui.updateReversed(true)
        val entries = detail.lines.last().entries
        val episodeKey = onlineEpisodeKey(otherLine, entries.first(), 0)
        ui.selectEpisode(0, episodeKey)
        ui.focused("detail:online")
        assertEquals("detail:online", ui.restoreFocusKey(localCache = true))
        val selected = detail.openingLine(otherLine)
        assertEquals(otherLine, selected)
        ui.bind(item, selected)
        assertEquals("detail:play", ui.restoreFocusKey(localCache = false).ifBlank {
            onlineDetailInitialFocusKey(detail.findEntry(state.lastProgress!!.identity) != null, true, false)
        })
        assertEquals(episodeKey, ui.focusedEpisodeKey)
        assertTrue(ui.reversed)
        assertTrue(ui.userInteracted)
        ui.focus(episodeKey)
        assertEquals(episodeKey, ui.restoreFocusKey(localCache = false))
        assertEquals(line, detail.copy(lines = detail.lines.take(1)).openingLine(otherLine))
    }

    @Test fun lastProgressSuggestsItsRealPlayableLineOnlyBeforeUserActionOrPlayback() {
        val (detail, itemState) = detailWithLastProgress()
        assertEquals(otherLine, onlineResumeLineCandidate(detail, itemState, line, starting = false, userInteracted = false))
        assertNull(onlineResumeLineCandidate(detail, itemState, otherLine, starting = false, userInteracted = false))
        assertNull(onlineResumeLineCandidate(detail, itemState, line, starting = true, userInteracted = false))
        assertNull(onlineResumeLineCandidate(detail, itemState, line, starting = false, userInteracted = true))
        assertNull(onlineResumeLineCandidate(detail, itemState.copy(available = false), line, starting = false, userInteracted = false))
    }

    @Test fun suggestedLineRejectsWrongScopeRemovedOrUnplayableEntries() {
        val (detail, itemState) = detailWithLastProgress()
        val progress = itemState.lastProgress!!
        val badSource = "src_" + "9".repeat(32)
        val badItem = "itm_" + "9".repeat(32)
        assertNull(onlineResumeLineCandidate(detail, itemState.copy(itemId = badItem), line, false, false))
        assertNull(onlineResumeLineCandidate(detail, itemState.copy(lastProgress = progress.copy(identity = progress.identity.copy(sourceId = badSource))), line, false, false))
        assertNull(onlineResumeLineCandidate(detail, itemState.copy(lastProgress = progress.copy(identity = progress.identity.copy(itemId = badItem))), line, false, false))
        assertNull(onlineResumeLineCandidate(detail, itemState.copy(lastProgress = progress.copy(identity = progress.identity.copy(episodeId = "ep_" + "9".repeat(32)))), line, false, false))
        val movieIdentity = OnlineIdentity(source, item, "movie", null, otherLine)
        assertNull(onlineResumeLineCandidate(detail, itemState.copy(lastProgress = progress.copy(identity = movieIdentity)), line, false, false))
        val noLongerPlayable = detail.copy(lines = detail.lines.map { selected ->
            if (selected.id == otherLine) selected.copy(entries = selected.entries.map { it.copy(supported = false) }) else selected
        })
        assertNull(onlineResumeLineCandidate(noLongerPlayable, itemState, line, false, false))
    }

    @Test fun automaticFocusIsNotUserActionButMovementAndExplicitSelectionAre() {
        val ui = OnlineDetailUiState()
        ui.bind(item, line)
        ui.expectAutomaticFocus("detail:play"); ui.focused("detail:play")
        assertFalse(ui.userInteracted)
        ui.expectAutomaticFocus("detail:play"); ui.focused("detail:play")
        assertFalse(ui.userInteracted)
        ui.focused("detail:line:$otherLine")
        assertTrue(ui.userInteracted)
        ui.bind(item, otherLine)
        assertTrue(ui.userInteracted)
        ui.reset(); assertFalse(ui.userInteracted)
        ui.expectAutomaticFocus("detail:play"); ui.focused("detail:play")
        assertFalse(ui.userInteracted)
        ui.markUserInteraction() // Includes clicking the already-selected line or the current page.
        assertTrue(ui.userInteracted)
    }

    @Test fun sharedNavigationChangesInvalidateInitialAndPendingDetailFocusWithoutBreakingPlaybackReturn() {
        assertFalse(onlineDetailFocusAllowed("", null, false))
        assertTrue(onlineDetailFocusAllowed("", null, true))
        assertTrue(onlineDetailFocusAllowed("detail:play", null, false))
        assertTrue(onlineDetailFocusAllowed("", "detail:entry:one", false))
        assertTrue(onlineDetailFocusCurrent(2, 2, 4, 4))
        assertFalse(onlineDetailFocusCurrent(2, 3, 4, 4))
        assertFalse(onlineDetailFocusCurrent(2, 2, 4, 5))

        val ui = OnlineDetailUiState()
        val memory = FocusMemory("nav:online")
        ui.bind(item, line)
        ui.expectAutomaticFocus("detail:play"); ui.focused("detail:play", memory)
        assertEquals(0L, memory.revision) // Programmatic focus must not invalidate a late resume lookup.
        assertFalse(ui.userInteracted)
        assertTrue(ui.focusContextCurrent(memory))
        memory.focused("nav:search")
        assertFalse(ui.focusContextCurrent(memory))
        // The page gets a fresh focus owner on return from playback.
        assertTrue(ui.focusContextCurrent(FocusMemory("nav:online")))

        ui.focus("detail:entry:line:episode", memory)
        assertTrue(ui.focusContextCurrent(memory))
        memory.focused("nav:home")
        assertFalse(ui.focusContextCurrent(memory))
        ui.clearPendingFocus()

        ui.focused("detail:line:$otherLine", memory)
        assertTrue(ui.userInteracted)
        assertEquals("detail:line:$otherLine", memory.key)
        assertTrue(ui.focusContextCurrent(memory))
    }
}
