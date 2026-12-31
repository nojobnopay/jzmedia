package org.jzmedia.tv.ui

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalEpisodeNavigationTest {
    @Test fun serverIndexUsesActualNumbersAndExactIdsAcrossPageBoundaries() = runBlocking {
        val index = JSONArray()
        repeat(100) { index.put(JSONArray().put(it + 1).put(it + 1).put(it + 1)) }
        index.put(JSONArray("[301,120,121]")).put(JSONArray("[302,120,121]"))
        val row = JSONObject().put("episode_index", index).put("total", 102).put("last_played_episode_id", 302)
        suspend fun find(number: Int?) = locateLocalEpisode(row, 0, number) { error("index must avoid page scans") }
        assertEquals(LocalEpisodePosition(0, 50), find(50))
        assertEquals(LocalEpisodePosition(1, 51), find(51))
        assertNull(find(101))
        assertEquals(LocalEpisodePosition(2, 301), find(121))
        assertEquals(LocalEpisodePosition(2, 302), find(null))
        row.put("last_played_episode_id", JSONObject.NULL)
        assertFalse(seasonHasLast(row))
        assertNull(find(null))
    }

    @Test fun legacyPagesAreReadOnlyUntilTheTargetOrFirstGapAndNeverTreatMarksAsProgress() = runBlocking {
        fun file(id: Int, episode: Int, time: Int) = JSONObject().put("id", id).put("episode", episode)
            .put("progress", JSONObject().put("position", 15).put("last_played_at", time))
        fun page(file: JSONObject) = JSONObject().put("total", 110).put("episodes", JSONArray().put(file))
        val pages = listOf(page(file(1, 1, 45)),
            page(file(52, 68, 50).put("episode_end", 69).put("exists", false)),
            page(file(105, 121, 40).put("watched_at", 200)))
        val reads = mutableListOf<Int>()
        suspend fun find(number: Int?) = locateLocalEpisode(pages[0], 0, number) { reads.add(it); pages[it] }
        assertEquals(LocalEpisodePosition(1, 52), find(69))
        assertEquals(listOf(1), reads)
        reads.clear()
        assertNull(find(60))
        assertEquals(listOf(1), reads)
        reads.clear()
        assertEquals(LocalEpisodePosition(1, 52), find(null))
        assertEquals(listOf(1, 2), reads)
        val empty = JSONObject("""{"episodes":[{"id":1,"episode":1,"watched_at":55}],"total":1}""")
        assertFalse(seasonHasLast(empty))
        assertNull(locateLocalEpisode(empty, 0, null) { error("single page") })
    }

    @Test fun mergedFilesAndMultipleEditsRetainDistinctCountsAndExplicitScope() {
        val edition = JSONObject("""{"version":2,"count":3,"distinct":6}""")
        val season = JSONObject().put("total", 3).put("distinct", 6).put("versions", JSONArray().put(edition))
        assertEquals("版本 2 · 6 集 · 3 个文件", seasonVersionLabel(edition))
        assertEquals("6 集 · 3 个文件", seasonPageSummary(season, 0, "2"))
        assertEquals("已入库 6 集 · 已看 0/3 个文件", seasonCardModel(season).subtitle)
        assertEquals("暂无入库文件", seasonCardModel(season.put("distinct", 0)).subtitle)
        assertEquals("标记本季全部版本已看", watchedAction("season", false))
        assertEquals("标记整剧全部版本未看", watchedAction("show", true))
        assertEquals("标记已看", watchedAction("episode", false))
        val path = localSeasonPath(TvRoute("season", 12, 0), 2, "2")
        assertEquals("/api/tv/shows/12/seasons/0?offset=100&limit=50&version=2&include_index=1", path)
    }

    @Test fun movingBetweenSiblingsLeavesOneStepBackToTheOriginalSeason() {
        val stack = listOf(TvRoute("shows"), TvRoute("show", 8), TvRoute("season", 8, 1))
        val first = pushTvRoute(stack, TvRoute("episode", 123))
        val next = pushTvRoute(first, TvRoute("episode", 124))
        assertEquals(stack, next.dropLast(1))
        assertEquals(124L, next.last().id)
        assertEquals("home", TvRoute.decode(savedViewingRoutes(next, "private").single()).kind)
        val episode = JSONObject("""{"id":124,"episode":7,"progress":{"position":8}}""")
        assertEquals("上次观看", episodeButtonModel(episode, false, 124L).badge)
        val row = JSONObject().put("episodes", JSONArray().put(episode)).put("total", 111)
            .put("has_more", true).put("episode_count", 111).put("last_played_episode_id", 124L)
        val keys = detailFocusKeys("season", row, 1)
        assertTrue(keys.containsAll(listOf("season-tool:jump", "season-tool:last", "season-tool:previous",
            "season-tool:next", "autoplay", "episode:124")))
    }
}
