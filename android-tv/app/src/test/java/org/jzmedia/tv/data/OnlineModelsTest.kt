package org.jzmedia.tv.data

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OnlineModelsTest {
    private val source = "src_" + "1".repeat(32)
    private val item = "itm_" + "2".repeat(32)
    private val line = "ln_" + "3".repeat(32)
    private val episode = "ep_" + "4".repeat(32)
    private val sid = "s".repeat(43)
    private val movie = OnlineIdentity(source, item, "movie", lineId = line)
    private fun sourceJson() = JSONObject().put("id", source).put("name", "合成来源").put("provider", "maccms")
    private fun searchItem() = JSONObject().put("external_id", "show-1").put("title", "合成剧集").put("year", "2026")
        .put("kind", "tv").put("description", "独立测试资料")
    private fun searchPage() = JSONObject().put("source", sourceJson()).put("items", JSONArray().put(searchItem()))
        .put("page", 1).put("page_count", 1).put("total", 1)
    private fun searchSession() = JSONObject().put("session_id", "srch_" + "b".repeat(32)).put("version", 1)
        .put("source", sourceJson()).put("configuration_token", "a".repeat(64)).put("query", "片名")
        .put("status", "partial").put("items", JSONArray()).put("categories", JSONArray())
        .put("scanned", 100).put("found", 0).put("total", JSONObject.NULL)
        .put("has_more", true).put("can_continue", true).put("error_code", "").put("validated_at", 1000L)
    private fun descriptor() = JSONObject().put("identity", movie.toJson()).put("session_id", sid)
        .put("media_url", "/api/online/sessions/$sid/media").put("transport", "mp4")
        .put("processing", "passthrough").put("seekable", true).put("duration_seconds", 24.0)
        .put("time_offset_seconds", 0.0).put("expires_at", 2_147_483_648L)
    private fun longDetail(vararg counts: Int): JSONObject {
        val lines = JSONArray()
        counts.forEachIndexed { lineIndex, count ->
            val lineId = "ln_" + lineIndex.toString(16).padStart(32, '0')
            val entries = JSONArray()
            repeat(count) { index ->
                val identity = OnlineIdentity(source, item, "episode",
                    "ep_" + (lineIndex * 10000 + index).toString(16).padStart(32, '0'), lineId)
                entries.put(JSONObject().put("label", "第${index + 1}期").put("identity", identity.toJson())
                    .put("transport", "hls").put("supported", true).put("reason", ""))
            }
            lines.put(JSONObject().put("id", lineId).put("label", "线路${lineIndex + 1}").put("entries", entries))
        }
        return JSONObject().put("source", JSONObject().put("id", source).put("name", "合成来源").put("provider", "maccms"))
            .put("item", JSONObject().put("id", item).put("source_id", source).put("kind", "tv").put("title", "合成长综艺"))
            .put("description", "").put("year", "2026").put("lines", lines).put("attribution", JSONArray())
    }

    @Test fun onlineFeatureRequiresAnExplicitServerFeature() {
        assertFalse(supportsOnlineVod(JSONObject()))
        assertFalse(supportsOnlineVod(JSONObject().put("version", "99.0.0")))
        assertTrue(supportsOnlineVod(JSONObject().put("features", JSONArray().put("online_vod"))))
        assertTrue(supportsOnlineVod(JSONObject().put("features", JSONObject().put("online_vod", true))))
        assertFalse(supportsOnlineVod(JSONObject().put("features", JSONObject().put("online_vod", "true"))))
        assertFalse(supportsOnlineVod(JSONObject().put("features", JSONArray().put("viewing_modes"))))
    }

    @Test fun oldCatalogueResponsesKeepSearchWithoutInventingBrowseAndYearCapabilities() {
        val old = OnlineSource.fromJson(sourceJson())
        assertFalse(old.browseSupported)
        assertFalse(old.yearFilterSupported)
        val current = OnlineSource.fromJson(sourceJson().put("capabilities", JSONObject().put("browse", true).put("year_filter", false)))
        assertTrue(current.browseSupported)
        assertFalse(current.yearFilterSupported)
        val filtered = OnlineSource.fromJson(sourceJson().put("capabilities", JSONObject().put("year_filter", true)))
        assertTrue(filtered.yearFilterSupported)
        assertFalse(filtered.browseSupported)
        assertThrows(IllegalArgumentException::class.java) {
            OnlineSource.fromJson(sourceJson().put("capabilities", JSONObject().put("browse", "true")))
        }
        val page = OnlineSearchPage.fromJson(searchPage())
        assertTrue(page.categories.isEmpty())
        val entry = page.items.single()
        assertNull(entry.posterPath)
        assertEquals("", entry.category)
        assertEquals("", entry.categoryId)
        assertEquals("", entry.parentCategoryId)
        assertEquals("", entry.remarks)
    }

    @Test fun searchFilteringRequiresAnExplicitBooleanCapability() {
        assertFalse(OnlineSource.fromJson(sourceJson()).searchFiltersSupported)
        assertTrue(OnlineSource.fromJson(sourceJson().put("capabilities", JSONObject().put("search_filters", true))).searchFiltersSupported)
        assertThrows(IllegalArgumentException::class.java) {
            OnlineSource.fromJson(sourceJson().put("capabilities", JSONObject().put("search_filters", "true")))
        }
    }

    @Test fun aPartialEmptySearchKeepsAnUnknownTotalUntilTheEntirePrefixIsComplete() {
        val partial = OnlineSearchSession.fromJson(searchSession())
        assertFalse(partial.complete)
        assertNull(partial.total)
        assertEquals(100, partial.scanned)
        assertTrue(partial.hasMore)
        val failedFirstPage = OnlineSearchSession.fromJson(searchSession().put("version", 0).put("status", "error")
            .put("scanned", 0).put("error_code", "provider_timeout"))
        assertEquals(0, failedFirstPage.version)
        assertEquals("provider_timeout", failedFirstPage.errorCode)
        val complete = OnlineSearchSession.fromJson(searchSession().put("status", "complete").put("total", 0)
            .put("has_more", false).put("can_continue", false))
        assertTrue(complete.complete)
        assertEquals(0, complete.total)
    }

    @Test fun searchSessionsRejectInventedFinalTotalsDuplicateIdsAndMalformedProgress() {
        val invalid = listOf(searchSession().put("total", 0), searchSession().put("status", "complete"),
            searchSession().put("session_id", "../../other"), searchSession().put("scanned", 5001),
            searchSession().put("found", 101), searchSession().put("can_continue", "true"),
            searchSession().put("configuration_token", "foreign"),
            searchSession().put("found", 2).put("items", JSONArray().put(searchItem()).put(searchItem())))
        invalid.forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { OnlineSearchSession.fromJson(value) }
        }
    }

    @Test fun browseKeepsSourceTaxonomyMetadataAndOnlyTheSourceBoundArtworkLease() {
        val path = "/api/online/catalog/artwork/$source/" + "a".repeat(32)
        val row = searchItem().put("poster_path", path).put("category", "国产剧").put("category_id", "13")
            .put("parent_category_id", "2").put("remarks", "更新至第 2 集")
        val tree = JSONArray().put(JSONObject().put("id", "2").put("name", "剧集"))
            .put(JSONObject().put("id", "13").put("name", "国产剧").put("parent_id", "2"))
        val page = OnlineSearchPage.fromJson(searchPage().put("items", JSONArray().put(row)).put("categories", tree))
        assertEquals(path, page.items.single().posterPath)
        assertEquals("国产剧", page.items.single().category)
        assertEquals("13", page.items.single().categoryId)
        assertEquals("2", page.items.single().parentCategoryId)
        assertEquals("更新至第 2 集", page.items.single().remarks)
        assertEquals(listOf(OnlineCategory("2", "剧集"), OnlineCategory("13", "国产剧", "2")), page.categories)
        assertNull(OnlineSearchItem.fromJson(searchItem().put("poster_path", "")).posterPath)
        assertNull(OnlineSearchItem.fromJson(searchItem().put("poster_path", JSONObject.NULL)).posterPath)
    }

    @Test fun comparableFiguresAreSharedByBrowseSearchRecommendationsAndDetail() {
        fun stats(row: JSONObject) = row.put("douban_score", 8.6).put("source_score", 9)
            .put("weekly_clicks", 123).put("total_clicks", 999_999_999_999L)
        val rows = JSONArray().put(stats(searchItem()))
        val expected = OnlineMetrics(8.6, 9.0, 123L, 999_999_999_999L)
        assertEquals(expected, OnlineSearchPage.fromJson(searchPage().put("items", rows)).items.single().metrics)
        assertEquals(expected, OnlineSearchSession.fromJson(searchSession().put("found", 1).put("items", rows)).items.single().metrics)
        val picks = JSONObject().put("source", sourceJson()).put("configuration_token", "0".repeat(64))
            .put("status", "ready").put("sampled", 1).put("partial", false)
            .put("trending", JSONArray().put(stats(searchItem()).put("reason_label", "TMDB 周榜第 1 名")))
            .put("personalized", JSONArray()).put("top_rated", JSONArray())
        assertEquals(expected, OnlineRecommendations.fromJson(picks).trending.single().metrics)
        assertEquals(expected, OnlineDetail.fromJson(stats(longDetail(1))).metrics)
        assertEquals(OnlineMetrics(), OnlineDetail.fromJson(longDetail(1)).metrics)
    }

    @Test fun absentOrBadOptionalFiguresDoNotRejectTheCardOrInventZeroes() {
        assertEquals(OnlineMetrics(), OnlineSearchItem.fromJson(searchItem()).metrics)
        val row = searchItem().put("douban_score", JSONObject.NULL).put("source_score", 0)
            .put("weekly_clicks", 2.5).put("total_clicks", 1_000_000_000_000L)
        assertEquals(OnlineMetrics(), OnlineSearchItem.fromJson(row).metrics)
        row.put("douban_score", 10.1).put("source_score", "8.8").put("weekly_clicks", -1).put("total_clicks", 0)
        assertEquals(OnlineMetrics(), OnlineSearchItem.fromJson(row).metrics)
        row.put("source_score", 10).put("weekly_clicks", 50).put("total_clicks", 40)
        assertEquals(OnlineMetrics(sourceScore = 10.0, totalClicks = 40L), OnlineSearchItem.fromJson(row).metrics)
    }

    @Test fun recordsAcceptOptionalEpisodeAndOnlyTheirOwnSourceArtwork() {
        val record = JSONObject().put("item", JSONObject().put("id", item).put("source_id", source)
            .put("kind", "tv").put("title", "合成剧集").put("external_id", "show-1"))
            .put("source", sourceJson()).put("favorite", true).put("available", true).put("reason", "")
        val old = OnlineLibraryEntry.fromJson(record)
        assertNull(old.posterPath)
        assertNull(old.cachedPosterPath)
        assertEquals("", old.episodeLabel)
        val poster = "/api/online/catalog/artwork/$source/" + "a".repeat(32)
        val cached = "/api/online/cache/artwork/$item"
        val current = OnlineLibraryEntry.fromJson(record.put("poster_path", poster).put("episode_label", "第 3 集")
            .put("cached_poster_path", cached))
        assertEquals(poster, current.posterPath)
        assertEquals(cached, current.cachedPosterPath)
        assertEquals("第 3 集", current.episodeLabel)
        for (invalid in listOf("https://other.example/poster.jpg", cached.replace(item, "itm_" + "a".repeat(32)), poster)) {
            assertThrows(IllegalArgumentException::class.java) {
                OnlineLibraryEntry.fromJson(record.put("cached_poster_path", invalid))
            }
        }
        record.put("cached_poster_path", "")
        assertNull(OnlineLibraryEntry.fromJson(record).cachedPosterPath)
        for (invalid in listOf("https://other.example/poster.jpg", poster.replace(source, "src_" + "f".repeat(32)),
                "/api/online/cache/artwork/$item")) {
            assertThrows(IllegalArgumentException::class.java) {
                OnlineLibraryEntry.fromJson(record.put("poster_path", invalid))
            }
        }
    }

    @Test fun catalogueInvalidationTokensRemainOptionalForOlderServersAndKeepCurrentOpaqueBindings() {
        val old = OnlineSources.fromJson(JSONObject().put("enabled", true).put("items", JSONArray().put(sourceJson())))
        assertEquals("", old.scopeToken)
        assertEquals("", old.items.single().configurationToken)
        val current = OnlineSources.fromJson(JSONObject().put("enabled", true).put("scope_token", "a".repeat(64))
            .put("items", JSONArray().put(sourceJson().put("configuration_token", "b".repeat(64)))))
        assertEquals("a".repeat(64), current.scopeToken)
        assertEquals("b".repeat(64), current.items.single().configurationToken)
        val restarted = OnlineSources.fromJson(JSONObject().put("enabled", true).put("scope_token", "c".repeat(64))
            .put("items", JSONArray().put(sourceJson().put("configuration_token", "d".repeat(64)))))
        assertNotEquals(current.scopeToken, restarted.scopeToken)
        assertNotEquals(current.items.single().configurationToken, restarted.items.single().configurationToken)
        assertEquals("", OnlineSource.fromJson(sourceJson().put("configuration_token", "")).configurationToken)
    }

    @Test fun catalogueInvalidationTokensRejectMalformedValuesInsteadOfWeakeningTheBinding() {
        for (invalid in listOf("a".repeat(63), "a".repeat(65), "A".repeat(64), "g".repeat(64), "a".repeat(64) + "\n", 42)) {
            assertThrows(IllegalArgumentException::class.java) { OnlineSource.fromJson(sourceJson().put("configuration_token", invalid)) }
            assertThrows(IllegalArgumentException::class.java) {
                OnlineSources.fromJson(JSONObject().put("enabled", true).put("items", JSONArray()).put("scope_token", invalid))
            }
        }
    }

    @Test fun artworkNeverAllowsExternalUrlsOtherSourceLeasesOrExtraPathComponents() {
        val path = "/api/online/catalog/artwork/$source/" + "a".repeat(32)
        val other = "src_" + "2".repeat(32)
        for (invalid in listOf("https://foreign.example/a.jpg", "//foreign.example/a.jpg", "/api/artwork/a.jpg",
            path + "?token=secret", path + "#fragment", path + "/../media", path.replace(source, other),
            path.replace("artwork/", "artwork%2f"), path.dropLast(1), path + "\n", 42)) {
            assertThrows("must reject artwork $invalid", IllegalArgumentException::class.java) {
                OnlineSearchPage.fromJson(searchPage().put("items", JSONArray().put(searchItem().put("poster_path", invalid))))
            }
        }
    }

    @Test fun detailPosterUsesOnlyTheDetailSourceLeaseAndOldServersCanOmitIt() {
        val empty = longDetail(1)
        assertNull(OnlineDetail.fromJson(empty).posterPath)
        assertNull(OnlineDetail.fromJson(longDetail(1).put("poster_path", "")).posterPath)
        val path = "/api/online/catalog/artwork/$source/" + "a".repeat(32)
        assertEquals(path, OnlineDetail.fromJson(longDetail(1).put("poster_path", path)).posterPath)
        val other = "src_" + "2".repeat(32)
        for (invalid in listOf(path.replace(source, other), "https://foreign.example/image.png", path + "?x=1", path + "\n")) {
            assertThrows(IllegalArgumentException::class.java) { OnlineDetail.fromJson(longDetail(1).put("poster_path", invalid)) }
        }
    }

    @Test fun decorativeBackdropsNeverBorrowOtherSourcesOrLoadFromOfflineSnapshots() {
        val poster = "/api/online/catalog/artwork/$source/" + "a".repeat(32)
        val backdrop = "/api/online/catalog/artwork/$source/" + "b".repeat(32)
        val row = longDetail(1).put("poster_path", poster)
        assertNull(OnlineDetail.fromJson(row).backdropPath)
        assertEquals(backdrop, OnlineDetail.fromJson(row.put("backdrop_path", backdrop)).backdropPath)
        assertNull(OnlineDetail.fromCacheJson(row, JSONArray()).backdropPath)
        for (invalid in listOf("", poster, 42, backdrop + "?v=1", backdrop.replace(source, "src_" + "9".repeat(32)),
            "/api/online/cache/artwork/$item", "https://foreign.example/image.png")) {
            val detail = OnlineDetail.fromJson(row.put("backdrop_path", invalid))
            assertNull(detail.backdropPath)
            assertEquals(poster, detail.posterPath)
        }
    }

    @Test fun categoryTreesRemainBoundedAndRejectDuplicateOrMalformedIdentities() {
        val categories = JSONArray()
        repeat(256) { categories.put(JSONObject().put("id", "category-$it").put("name", "分类 $it")) }
        assertEquals(256, OnlineSearchPage.fromJson(searchPage().put("categories", categories)).categories.size)
        categories.put(JSONObject().put("id", "overflow").put("name", "超出上限"))
        assertThrows(IllegalArgumentException::class.java) { OnlineSearchPage.fromJson(searchPage().put("categories", categories)) }
        val category = JSONObject().put("id", "13").put("name", "国产剧")
        assertThrows(IllegalArgumentException::class.java) {
            OnlineSearchPage.fromJson(searchPage().put("categories", JSONArray().put(category).put(category)))
        }
        for ((field, value) in listOf("id" to "../13", "name" to " ", "parent_id" to "13&query=1")) {
            assertThrows(IllegalArgumentException::class.java) { OnlineCategory.fromJson(JSONObject(category.toString()).put(field, value)) }
        }
        assertThrows(IllegalArgumentException::class.java) { OnlineSearchItem.fromJson(searchItem().put("category_id", "13&query=1")) }
    }

    @Test fun onlineIdentityCannotBeConfusedWithLocalMediaOrAnotherEpisode() {
        assertEquals(movie, OnlineIdentity.fromJson(movie.toJson()))
        assertThrows(IllegalArgumentException::class.java) { OnlineIdentity("1", item, "movie") }
        assertThrows(IllegalArgumentException::class.java) { OnlineIdentity(source, item, "tv", episode) }
        assertThrows(IllegalArgumentException::class.java) { OnlineIdentity(source, item, "movie", episode) }
        assertThrows(IllegalArgumentException::class.java) { OnlineIdentity(source, item, "episode") }
        assertThrows(IllegalArgumentException::class.java) { OnlineIdentity(source, item, "movie", lineId = "https://cdn.example/file.mp4") }
        assertThrows(IllegalArgumentException::class.java) { OnlineIdentity.fromJson(movie.toJson().put("media_id", 7)) }
        assertThrows(IllegalArgumentException::class.java) { OnlineIdentity.fromJson(movie.toJson().put("source_id", 1)) }
    }

    @Test fun providerExternalIdentityRetainsUnicodeSpacesAndAmpersandsWithinTheServerLimit() {
        assertEquals("章节一 & 02", checkedOnlineExternal(" 章节一 & 02 "))
        assertEquals("影".repeat(512), checkedOnlineExternal("影".repeat(512)))
        val supplementary = "\uD83C\uDFAC".repeat(512)
        assertEquals(supplementary, checkedOnlineExternal(supplementary))
        for (invalid in listOf(" ", "x\n", "a\u007fb", "影".repeat(513), supplementary + "a")) {
            assertThrows(IllegalArgumentException::class.java) { checkedOnlineExternal(invalid) }
        }
    }

    @Test fun playbackDescriptorAcceptsOnlyAnOwnedPassthroughPathAndOriginalTimeline() {
        assertTrue(OnlineDescriptor.fromJson(descriptor().put("cached", true), movie).cached)
        assertEquals("mp4", OnlineDescriptor.fromJson(descriptor(), movie).transport)
        assertEquals(24.0, OnlineDescriptor.fromJson(descriptor(), movie).durationSeconds!!, 0.0)
        val corruptions = listOf(
            "media_url" to "https://cdn.example/file.mp4", "media_url" to "//other.example/file.mp4",
            "media_url" to "/api/stream/sessions/$sid/media", "media_url" to "/api/online/sessions/$sid/media?token=secret",
            "processing" to "transcode", "time_offset_seconds" to 12, "time_offset_seconds" to "0",
            "seekable" to "true", "transport" to "dash", "duration_seconds" to -1,
            "duration_seconds" to "24", "expires_at" to "2147483648", "session_id" to "../other",
            "headers" to JSONObject().put("Cookie", "secret"),
        )
        corruptions.forEach { (field, value) ->
            assertThrows("must reject $field", IllegalArgumentException::class.java) {
                OnlineDescriptor.fromJson(descriptor().put(field, value), movie)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            OnlineDescriptor.fromJson(descriptor(), movie.copy(lineId = "ln_" + "9".repeat(32)))
        }
    }

    @Test fun recommendationsRequireADifferentPlayableVersionAndKeepAnOpaqueIdentity() {
        val other = movie.copy(lineId = "ln_" + "a".repeat(32))
        val row = JSONObject().put("identity", other.toJson()).put("external_id", "film-2")
            .put("source_name", "合成来源").put("line_label", "线路二").put("throughput_kbps", 3200.0)
        row.put("title", "合成电影").put("entry_label", "正片").put("recommendation_token", "a".repeat(32))
        val response = JSONObject().put("items", JSONArray().put(row)).put("status", "running")
            .put("retry_after_ms", 0).put("task_id", "alt_" + "f".repeat(32))
        assertEquals(other, OnlineAlternativeTask.parse(response, movie).items.single().identity)
        assertThrows(IllegalArgumentException::class.java) { OnlineAlternativeTask.parse(response, other) }
        row.put("external_id", "https://media.invalid/film")
        assertThrows(IllegalArgumentException::class.java) { OnlineAlternativeTask.parse(response, movie) }
        row.put("external_id", "film-2").put("recommendation_token", "invalid/")
        assertThrows(IllegalArgumentException::class.java) { OnlineAlternativeTask.parse(response, movie) }
    }

    @Test fun freshDetailNeverSkipsAnUnsupportedNextEpisodeOrChangesSourceAndLine() {
        val first = OnlineIdentity(source, item, "episode", episode, line)
        val second = first.copy(episodeId = "ep_" + "5".repeat(32))
        val third = first.copy(episodeId = "ep_" + "6".repeat(32))
        val entries = listOf(OnlineEntry("1", first, "mp4", true, ""), OnlineEntry("2", second, null, false, "unsupported"),
            OnlineEntry("3", third, "hls", true, ""))
        val detail = OnlineDetail(OnlineSource(source, "Source", "maccms"), OnlineCatalogItem(item, source, "tv", "Show"),
            "", "", listOf(OnlineLine(line, "Line", entries)))
        assertNull(detail.adjacentEpisode(first, OnlineEpisodeDirection.Next))
        assertEquals(third, detail.adjacentEpisode(second, OnlineEpisodeDirection.Next)?.identity)
        assertNull(detail.adjacentEpisode(third, OnlineEpisodeDirection.Next))
        assertTrue(detail.episodeDirections(first).isEmpty())
        assertTrue(detail.episodeDirections(third).isEmpty())
        assertEquals(first, detail.adjacentEpisode(second, OnlineEpisodeDirection.Previous)?.identity)
        assertTrue(detail.episodeDirections(movie).isEmpty())
        assertTrue(detail.episodeDirections(first.copy(episodeId = "ep_" + "8".repeat(32))).isEmpty())
        assertNull(detail.adjacentEpisode(first.copy(lineId = "ln_" + "9".repeat(32)), OnlineEpisodeDirection.Next))
        assertNull(detail.copy(source = detail.source.copy(id = "src_" + "8".repeat(32))).adjacentEpisode(first, OnlineEpisodeDirection.Next))
        assertEquals(first, detail.findEntry(first)?.identity)
        assertNull(detail.findEntry(second))
    }

    @Test fun longSingleLineRetainsLateEpisodeIdentitiesWithinTheExistingTotalBudget() {
        for (count in listOf(501, 783, 2000)) {
            val detail = OnlineDetail.fromJson(longDetail(count))
            val entries = detail.lines.single().entries
            assertEquals(count, entries.size)
            assertEquals("第${count}期", entries.last().label)
            val last = entries.last().identity!!
            assertEquals("ep_" + (count - 1).toString(16).padStart(32, '0'), last.episodeId)
            assertEquals(entries.last(), detail.findEntry(last))
            assertEquals(last, detail.adjacentEpisode(entries[count - 2].identity!!, OnlineEpisodeDirection.Next)?.identity)
            assertNull(detail.adjacentEpisode(last, OnlineEpisodeDirection.Next))
            assertEquals(setOf(OnlineEpisodeDirection.Previous), detail.episodeDirections(last))
            assertEquals(setOf(OnlineEpisodeDirection.Next), detail.episodeDirections(entries.first().identity!!))
            assertEquals(entries[49], detail.adjacentEpisode(entries[50].identity!!, OnlineEpisodeDirection.Previous))
        }
    }

    @Test fun entryBudgetAllowsLongShowsAcrossLinesButKeepsBothLimits() {
        assertEquals(4000, OnlineDetail.fromJson(longDetail(2000, 2000)).lines.sumOf { it.entries.size })
        assertEquals(8000, OnlineDetail.fromJson(longDetail(2000, 2000, 2000, 2000)).lines.sumOf { it.entries.size })
        assertThrows(IllegalArgumentException::class.java) { OnlineDetail.fromJson(longDetail(2001)) }
        assertThrows(IllegalArgumentException::class.java) { OnlineDetail.fromJson(longDetail(2000, 2000, 2000, 2000, 1)) }
        val oversizedLine = longDetail(2001).getJSONArray("lines").getJSONObject(0)
        assertThrows(IllegalArgumentException::class.java) { OnlineLine.fromJson(oversizedLine) }
    }

    @Test fun mergedCacheSnapshotsCanExceedLiveLimitsOnlyForExactHeldEntries() {
        fun tasks(detail: JSONObject, index: Int = 0) = JSONArray().put(JSONObject().put("state", "ready")
            .put("identity", detail.getJSONArray("lines").getJSONObject(index)
                .getJSONArray("entries").getJSONObject(0).getJSONObject("identity")))
        val extended = longDetail(2001)
        val held = tasks(extended)
        val snapshot = OnlineCacheDetail.fromJson(JSONObject().put("external_id", "show")
            .put("detail", extended).put("entries", held))
        assertEquals(2001, snapshot.detail.lines.single().entries.size)
        assertTrue(snapshot.isReady(snapshot.detail.lines.single().entries.first().identity!!))
        assertThrows(IllegalArgumentException::class.java) { OnlineDetail.fromJson(extended) }
        assertThrows(IllegalArgumentException::class.java) { OnlineDetail.fromCacheJson(extended, tasks(longDetail(1, 1), 1)) }
        assertThrows(IllegalArgumentException::class.java) {
            OnlineDetail.fromCacheJson(longDetail(2002), JSONArray().put(held.get(0)).put(held.get(0)))
        }

        val extraLine = longDetail(*IntArray(17) { 1 })
        assertEquals(17, OnlineDetail.fromCacheJson(extraLine, tasks(extraLine, 16)).lines.size)
        assertThrows(IllegalArgumentException::class.java) { OnlineDetail.fromJson(extraLine) }
        val tooManyLines = longDetail(*IntArray(17) { 2 })
        assertThrows(IllegalArgumentException::class.java) { OnlineDetail.fromCacheJson(tooManyLines, tasks(tooManyLines)) }
        val extendedTotal = longDetail(2000, 2000, 2000, 2000, 1)
        assertEquals(8001, OnlineDetail.fromCacheJson(extendedTotal, tasks(extendedTotal)).lines.sumOf { it.entries.size })
    }

    @Test fun errorsUseTrustedCodesAndNeverReflectArbitraryServerText() {
        assertTrue(onlineErrorMessage(ApiException(409, "proxy password", "online_progress_writer_conflict")).contains("另一播放页"))
        assertTrue(onlineErrorMessage(ApiException(404, "server path secret")).contains("升级服务端"))
        assertTrue(onlineErrorMessage(ApiException(404, "secret", "online_identity_not_found")).contains("线路"))
        assertFalse(onlineErrorMessage(ApiException(502, "proxy user:password")).contains("password"))
        assertEquals("视频源返回的分集数量超过读取上限，请选择其他内容或来源。",
            onlineErrorMessage(ApiException(502, "proxy password", "provider_entry_limit")))
        assertEquals("视频源返回的资料过大，暂时无法读取。",
            onlineErrorMessage(ApiException(502, "proxy password", "provider_response_limit")))
        assertEquals("此线路的网页结构暂不支持，请返回详情选择 lzm3u8 线路。",
            onlineErrorMessage(ApiException(422, "https://private.invalid/?sign=secret", "provider_page_unsupported")))
        assertEquals("视频源网页解析失败，请重试或选择 lzm3u8 线路。",
            onlineErrorMessage(ApiException(502, "https://private.invalid/?sign=secret", "provider_page_invalid")))
        assertEquals("视频源或网络配置已变化，请返回详情重新播放。",
            onlineErrorMessage(ApiException(409, "private network options", "online_source_changed")))
        assertFalse(onlineErrorMessage(IllegalArgumentException("secret")).contains("secret"))
    }
}
