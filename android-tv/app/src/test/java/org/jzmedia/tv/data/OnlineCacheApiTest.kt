package org.jzmedia.tv.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.jzmedia.tv.playback.OnlinePlaybackRequest
import org.jzmedia.tv.playback.resolveOnlineEpisode

class OnlineCacheApiTest {
    private val source = "src_" + "1".repeat(32)
    private val item = "itm_" + "2".repeat(32)
    private val line = "ln_" + "3".repeat(32)
    private val scope = "a".repeat(64)
    private fun identity(index: Int) = OnlineIdentity(source, item, "episode", "ep_" + "%032x".format(index), line)
    private fun detail(episodes: Int = 3) = JSONObject().put("source", JSONObject().put("id", source).put("name", "Source")
        .put("provider", "maccms").put("enabled", false))
        .put("item", JSONObject().put("id", item).put("source_id", source).put("kind", "tv").put("title", "Show"))
        .put("description", "Snapshot").put("year", "2026").put("poster_path", "/api/online/cache/artwork/$item")
        .put("attribution", JSONArray()).put("lines", JSONArray().put(JSONObject().put("id", line).put("label", "Main")
            .put("entries", JSONArray((1..episodes).map { index -> JSONObject().put("label", "第${index}集")
                .put("identity", identity(index).toJson()).put("transport", "hls").put("supported", true).put("reason", "") }))))
    private fun cache(states: List<String> = listOf("ready", "ready", "queued")) = JSONObject()
        .put("external_id", "show_1").put("detail", detail())
        .put("entries", JSONArray(states.mapIndexed { index, state -> JSONObject().put("identity", identity(index + 1).toJson()).put("state", state) }))
    private fun state() = JSONObject().put("item_id", item).put("favorite", false)
        .put("last_progress", JSONObject.NULL).put("selected_progress", JSONObject.NULL).put("available", true)
        .put("reason", "").put("generation", 0).put("scope_token", scope)
    private fun reply(body: JSONObject) = MockResponse().setBody(body.toString())
    private fun summary() = JSONObject().put("item_id", item).put("source_id", source)
        .put("title", "Show").put("source_name", "Source").put("ready_count", 1).put("total_count", 3)
    private fun library(row: JSONObject) = JSONObject().put("enabled", true).put("items", JSONArray().put(row))
    private fun progress(vararg states: String) = JSONObject().put("item_id", item).put("enabled", true)
        .put("entries", cache(states.toList()).getJSONArray("entries"))
    private fun api(server: MockWebServer) = OnlineApi(JzApi(server.url("/prefix").toString(), "write-token",
        ViewingSession(mode = "normal", token = "device-token")))
    private fun request() = OnlinePlaybackRequest(identity(1), "Show · 第1集", "show_1", scopeToken = scope,
        autoplay = true, localCache = true)

    private fun taskId(n: Int) = "oc_" + "%032x".format(n)
    private fun retrySnapshot() = cache(listOf("failed", "ready", "failed")).put("supports_batch_retry", true).also {
        val rows = it.getJSONArray("entries")
        for (index in 0 until rows.length()) rows.getJSONObject(index).put("id", taskId(index))
    }

    @Test fun retryOnlySubmitsCurrentFailuresAndVerifiesIndividualResults() = runBlocking {
        MockWebServer().use { server ->
            val client = api(server)
            val snapshot = OnlineCacheDetail.fromJson(retrySnapshot())
            assertEquals(listOf(taskId(0), taskId(2)), snapshot.retryIds)
            fun result(id: Int, retried: Boolean) = JSONObject().put("id", taskId(id)).put("retried", retried)
            server.enqueue(reply(JSONObject().put("results", JSONArray().put(result(2, false)).put(result(0, true)))))
            assertEquals(1, client.retryFailedCache(snapshot))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/prefix/api/online/cache/tasks/retry", request.path)
            assertEquals("write-token", request.getHeader("X-Api-Token"))
            assertEquals("device-token", request.getHeader("X-Viewing-Session"))
            assertEquals(JSONArray(snapshot.retryIds).toString(), JSONObject(request.body.readUtf8()).getJSONArray("ids").toString())
            for (foreign in listOf(0, 1)) {
                server.enqueue(reply(JSONObject().put("results", JSONArray().put(result(0, true)).put(result(foreign, true)))))
                try { client.retryFailedCache(snapshot); fail("Duplicate or unrelated result") }
                catch (e: ApiException) { assertEquals("invalid_online_response", e.code) }
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun retryDisabledForLegacyMissingOrAmbiguousIdsAndProtectedSessions() = runBlocking {
        val legacy = retrySnapshot().also { it.remove("supports_batch_retry") }
        assertTrue(OnlineCacheDetail.fromJson(legacy).retryIds.isEmpty())
        val snapshot = OnlineCacheDetail.fromJson(retrySnapshot())
        for (id in listOf(taskId(1), taskId(2), "../invalid", "")) {
            val row = retrySnapshot()
            row.getJSONArray("entries").getJSONObject(0).put("id", id)
            assertTrue(snapshot.withProgress(row.put("item_id", item)).retryIds.isEmpty())
        }
        MockWebServer().use { server ->
            for (mode in listOf("children", "normal", "private")) {
                val locked = OnlineApi(JzApi(server.url("/").toString(), viewing = ViewingSession(mode, enabled = true)))
                try { locked.retryFailedCache(snapshot); fail("No management access") }
                catch (e: ApiException) { assertEquals(403, e.status) }
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun libraryRequestsOnlySeriesSummariesAndReadsOlderServersOnTheSameRequest() = runBlocking {
        MockWebServer().use { server ->
            val counts = mapOf("ready" to 1, "downloading" to 1, "queued" to 1)
            val compact = summary().put("state_counts", JSONObject(counts))
            val entries = cache(listOf("ready", "downloading", "queued")).getJSONArray("entries")
            val old = summary().put("entries", entries)
            server.enqueue(reply(library(compact)))
            server.enqueue(reply(library(compact.put("active_entry", entries.getJSONObject(1)))))
            server.enqueue(reply(library(old).put("storage", JSONObject().put("used_bytes", 123))))

            val client = api(server)
            val expected = OnlineCacheItem(item, source, "Show", "Source", 1, 3, counts)
            repeat(3) { index ->
                val loaded = client.cacheLibrary()
                val active = if (index == 0) null else OnlineCacheEntry(identity(2), "downloading")
                assertEquals(expected.copy(activeEntry = active), loaded.items.single())
                assertTrue(loaded.hasActiveTasks)
                val call = server.takeRequest(1, TimeUnit.SECONDS)!!
                assertEquals("GET", call.method)
                assertEquals("/prefix/api/online/cache/items?include_storage=false&include_entries=false", call.path)
                assertEquals("device-token", call.getHeader("X-Viewing-Session"))
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun summaryBindsThePosterAndActiveTransferToTheSameItemAndSource() {
        val poster = "/api/online/cache/artwork/$item"
        val task = JSONObject().put("identity", identity(2).toJson()).put("state", "downloading")
            .put("label", "第2集").put("line_label", "高清").put("speed_bytes_per_second", 8192.5)
            .put("downloaded_bytes", 3_000_000_000L).put("total_bytes", 6_000_000_000L)
            .put("completed_resources", 2).put("total_resources", 10)
        val row = summary().put("poster_path", poster).put("active_entry", task)
            .put("state_counts", JSONObject(mapOf("ready" to 1, "queued" to 1, "downloading" to 1)))
        val parsed = OnlineCacheItem.fromJson(row)
        assertEquals(poster, parsed.posterPath)
        val active = parsed.activeEntry!!
        assertEquals("第2集", active.label)
        assertEquals("高清", active.lineLabel)
        assertEquals(8192L, active.speedBytesPerSecond)
        assertEquals(0.5f, active.fraction)
        assertEquals(0.2f, OnlineCacheEntry.fromJson(task.put("total_bytes", JSONObject.NULL)).fraction)
        assertNull(active.copy(totalBytes = 0, totalResources = 1).fraction)
        assertEquals(1f, active.copy(state = "ready").fraction)
        assertEquals(1f, active.copy(downloadedBytes = 8_000_000_000L).fraction)
        assertThrows(IllegalArgumentException::class.java) { OnlineCacheEntry.fromJson(task.put("total_bytes", -1)) }
        task.put("total_bytes", 0)
        for (invalid in listOf("https://example.org/poster", poster + "?v=2", "/api/online/cache/artwork/itm_" + "9".repeat(32))) {
            assertThrows(IllegalArgumentException::class.java) { OnlineCacheItem.fromJson(row.put("poster_path", invalid)) }
        }
        assertNull(OnlineCacheItem.fromJson(row.put("poster_path", "")).posterPath)
        task.put("identity", identity(2).copy(sourceId = "src_" + "9".repeat(32)).toJson())
        assertThrows(IllegalArgumentException::class.java) { OnlineCacheItem.fromJson(row) }
    }

    @Test fun refreshReplacesTaskStatesByExactIdentityAndLeavesTheOriginalEpisodeOrderAlone() = runBlocking {
        MockWebServer().use { server ->
            val previous = OnlineCacheDetail.fromJson(cache(listOf("ready", "downloading", "queued")))
            val update = progress("ready", "ready", "paused")
            val rows = update.getJSONArray("entries")
            update.put("entries", JSONArray().put(rows.getJSONObject(2)).put(rows.getJSONObject(1)))
            server.enqueue(reply(update))
            val current = api(server).refreshCacheProgress(previous)
            assertSame(previous.detail, current.detail)
            assertTrue(previous.hasActiveTasks)
            assertFalse(current.hasActiveTasks)
            assertNull(current.entryFor(null))
            assertNull(current.entryFor(identity(1)))
            assertEquals("paused", current.entryFor(identity(3))?.state)
            assertFalse(current.isReady(identity(2).copy(lineId = "ln_" + "4".repeat(32))))
            assertEquals(listOf(false, true, false), current.playableDetail().lines.single().entries.map { it.supported })
            val call = server.takeRequest()
            assertEquals("/prefix/api/online/cache/items/$item/progress", call.path)
            assertEquals("device-token", call.getHeader("X-Viewing-Session"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun playableRowsAreReusableOnlyWithTheSameSnapshotAndExactSetOfReadyIdentities() {
        val previous = OnlineCacheDetail.fromJson(cache(listOf("ready", "queued")))
        val inFlight = previous.withProgress(progress("ready", "downloading"))
        assertTrue(previous.samePlayableEntries(inFlight))
        assertFalse(previous.samePlayableEntries(inFlight.copy(detail = previous.detail.copy(year = "2025"))))
        val swapped = previous.withProgress(progress("queued", "ready"))
        assertFalse(previous.samePlayableEntries(swapped))
        val update = progress("ready", "queued", "ready")
        update.getJSONArray("entries").remove(1)
        val replaced = previous.withProgress(update)
        assertFalse(previous.samePlayableEntries(replaced))
        assertFalse(replaced.samePlayableEntries(previous))
        assertEquals(listOf(true, false, true), replaced.playableDetail().lines.single().entries.map { it.supported })
    }

    @Test fun newTasksReloadTheSnapshotOnlyWhenTheCatalogueIsMissingAnEpisode() = runBlocking {
        MockWebServer().use { server ->
            val previous = OnlineCacheDetail.fromJson(cache(listOf("ready", "queued")))
            val client = api(server)
            server.enqueue(reply(progress("ready", "downloading", "queued")))
            server.enqueue(reply(progress("ready", "downloading", "queued", "queued")))
            server.enqueue(reply(cache(listOf("ready", "ready", "ready", "downloading")).put("detail", detail(4))))
            server.enqueue(reply(progress("ready", "ready", "ready", "ready")))
            val known = client.refreshCacheProgress(previous)
            assertSame(previous.detail, known.detail)
            assertEquals(1, server.requestCount)
            val extended = client.refreshCacheProgress(known)
            assertEquals(4, extended.detail.lines.single().entries.size)
            assertEquals("downloading", extended.entryFor(identity(4))?.state)
            assertNull(extended.playableDetail().findEntry(identity(4)))
            val finished = client.refreshCacheProgress(extended)
            assertSame(extended.detail, finished.detail)
            assertNotNull(finished.playableDetail().findEntry(identity(4)))
            val path = "/prefix/api/online/cache/items/$item"
            assertEquals(4, server.requestCount)
            assertEquals(listOf("$path/progress", "$path/progress", path, "$path/progress"),
                List(4) { server.takeRequest().path })
        }
    }

    @Test fun changingLineRequiresAFreshSnapshotAndItsErrorsAreNeverAProgressRouteFallback() = runBlocking {
        MockWebServer().use { server ->
            val previous = OnlineCacheDetail.fromJson(cache())
            val client = api(server)
            val changed = progress("ready", "ready", "queued")
            changed.getJSONArray("entries").getJSONObject(2).put("identity",
                identity(3).copy(lineId = "ln_" + "4".repeat(32)).toJson())
            val errors = listOf(MockResponse().setResponseCode(404).setBody("{}") to "",
                reply(JSONObject().put("code", "viewing_locked")).setResponseCode(403) to "viewing_locked",
                reply(cache().put("external_id", "other")) to "invalid_online_response")
            for ((response, expected) in errors) {
                server.enqueue(reply(changed))
                server.enqueue(response)
                try { client.refreshCacheProgress(previous); fail("Unexpected snapshot") }
                catch (error: ApiException) { assertEquals(expected, error.code) }
            }
            assertEquals(6, server.requestCount)
            repeat(3) {
                assertEquals("/prefix/api/online/cache/items/$item/progress", server.takeRequest().path)
                assertEquals("/prefix/api/online/cache/items/$item", server.takeRequest().path)
            }
        }
    }

    @Test fun progressCannotOverrideDisabledAccessOrImportForeignOrDuplicateEntries() = runBlocking {
        MockWebServer().use { server ->
            val previous = OnlineCacheDetail.fromJson(cache())
            val client = api(server)
            val foreign = progress("ready").apply {
                getJSONArray("entries").getJSONObject(0).put("identity", identity(1).copy(sourceId = "src_" + "9".repeat(32)).toJson())
            }
            val duplicate = progress("ready", "ready").apply {
                getJSONArray("entries").getJSONObject(1).put("identity", identity(1).toJson())
            }
            val cases = listOf(reply(progress("ready").put("enabled", false)) to "online_disabled",
                reply(progress("ready").put("item_id", "itm_" + "9".repeat(32))) to "invalid_online_response",
                reply(foreign) to "invalid_online_response", reply(duplicate) to "invalid_online_response",
                reply(JSONObject().put("code", "online_cache_item_not_found")).setResponseCode(404) to "online_cache_item_not_found",
                reply(JSONObject().put("code", "viewing_locked")).setResponseCode(403) to "viewing_locked")
            for ((response, expected) in cases) {
                server.enqueue(response)
                try { client.refreshCacheProgress(previous); fail("Must not refresh: $expected") }
                catch (error: ApiException) { assertEquals(expected, error.code) }
            }
            assertEquals(cases.size, server.requestCount)
        }
    }

    @Test fun missingProgressRouteFallsBackOnceToTheSameCachedSnapshotOnly() = runBlocking {
        MockWebServer().use { server ->
            val previous = OnlineCacheDetail.fromJson(cache())
            val client = api(server)
            server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
            server.enqueue(reply(cache(listOf("ready", "ready", "ready"))))
            server.enqueue(reply(cache().put("external_id", "different")))
            val refreshed = client.refreshCacheProgress(previous)
            assertTrue(refreshed.isReady(identity(3)))
            try { client.refreshCacheProgress(refreshed); fail("Unexpected external ID") }
            catch (error: ApiException) { assertEquals("invalid_online_response", error.code) }
            assertEquals(3, server.requestCount)
            assertEquals("/prefix/api/online/cache/items/$item/progress", server.takeRequest().path)
            repeat(2) { assertEquals("/prefix/api/online/cache/items/$item", server.takeRequest().path) }
        }
    }

    @Test fun activityComesFromTaskStatesAndStopsWhenOnlyPausedOrFailedTasksRemain() {
        val row = summary()
        assertFalse(OnlineCacheLibrary.fromJson(library(row)).hasActiveTasks)
        for ((states, active) in listOf(listOf("ready", "paused", "failed") to false,
            listOf("ready", "deleting", "paused") to true)) {
            row.put("entries", cache(states).getJSONArray("entries"))
            assertEquals(active, OnlineCacheLibrary.fromJson(library(row)).hasActiveTasks)
        }
    }

    @Test fun preferredDetailReadsTheSnapshotBeforeAnyProviderAndCarriesViewingCredentials() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(reply(cache()))
            val opened = api(server).preferredDetail(source, "show_1")
            assertNotNull(opened.cache)
            assertFalse(opened.detail.source.enabled)
            assertTrue(opened.detail.lines.single().entries.first().supported)
            val call = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("/prefix/api/online/cache/lookup?source_id=$source&external_id=show_1", call.path)
            assertEquals("device-token", call.getHeader("X-Viewing-Session"))
            assertEquals("write-token", call.getHeader("X-Api-Token"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun onlyAMissingCacheFallsBackToTheExistingProviderDetail() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
            server.enqueue(reply(detail()))
            val opened = api(server).preferredDetail(source, "show_1")
            assertNull(opened.cache)
            assertEquals(2, server.requestCount)
            assertTrue(server.takeRequest().path!!.contains("/cache/lookup"))
            assertTrue(server.takeRequest().path!!.contains("/catalog/detail"))
        }
    }

    @Test fun deniedCacheAccessNeverTriesTheProvider() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(403).setBody("{}"))
            try { api(server).preferredDetail(source, "show_1"); fail("Must retain access denial") }
            catch (error: ApiException) { assertEquals(403, error.status) }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun globallyDisabledCacheStopsOpeningDetailsAndContinuingPlayback() = runBlocking {
        MockWebServer().use { server ->
            val disabled = cache().put("enabled", false)
            val client = api(server)
            server.enqueue(reply(disabled))
            try { client.preferredDetail(source, "show_1"); fail("Disabled snapshot must not open") }
            catch (error: ApiException) { assertEquals("online_disabled", error.code) }
            server.enqueue(reply(disabled))
            try { resolveOnlineEpisode(client, request(), OnlineEpisodeDirection.Next); fail("Disabled snapshot must not continue") }
            catch (error: ApiException) { assertEquals("online_disabled", error.code) }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun cacheSelectionPreservesOriginalOrderAndNeverMakesIncompleteEpisodesPlayable() {
        val snapshot = OnlineCacheDetail.fromJson(cache(listOf("ready", "downloading", "ready")))
        val entries = snapshot.playableDetail().lines.single().entries
        assertEquals(listOf("第1集", "第2集", "第3集"), entries.map { it.label })
        assertEquals(listOf(true, false, true), entries.map { it.supported })
        assertEquals("cache_not_ready", entries[1].reason)
        assertFalse(snapshot.isReady(identity(2)))
        assertTrue(snapshot.isReady(identity(3)))
    }

    @Test fun cachedMovieAcceptsNoEpisodeIdAndNeverLooksForNeighbors() = runBlocking {
        val film = OnlineIdentity(source, item, "movie", lineId = line)
        val row = summary().put("kind", "movie").put("total_count", 1)
        assertEquals("movie", OnlineCacheLibrary.fromJson(library(row)).items.single().kind)
        val movie = cache(listOf("ready"))
        val detail = movie.getJSONObject("detail")
        detail.getJSONObject("item").put("kind", "movie")
        val entry = detail.getJSONArray("lines").getJSONObject(0).getJSONArray("entries").getJSONObject(0)
        val identity = film.toJson().also { it.remove("episode_id") }
        entry.put("identity", identity)
        detail.getJSONArray("lines").getJSONObject(0).put("entries", JSONArray().put(entry))
        movie.getJSONArray("entries").getJSONObject(0).put("identity", identity)
        val parsed = OnlineCacheDetail.fromJson(movie).playableDetail()
        assertNotNull(parsed.findEntry(film))
        assertTrue(parsed.episodeDirections(film).isEmpty())
        MockWebServer().use { server ->
            val client = api(server)
            for (direction in OnlineEpisodeDirection.entries)
                assertNull(resolveOnlineEpisode(client, request().copy(identity = film), direction))
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun offlineArtworkMustBelongToTheSnapshotAndCrossItemEntriesAreRejected() {
        val wrongPoster = cache().also { it.getJSONObject("detail").put("poster_path", "/api/online/cache/artwork/itm_" + "9".repeat(32)) }
        try { OnlineCacheDetail.fromJson(wrongPoster); fail("Cross-item artwork") } catch (_: IllegalArgumentException) { }
        val wrongEntry = cache().also { it.getJSONArray("entries").getJSONObject(0).put("identity", identity(1).copy(itemId = "itm_" + "9".repeat(32)).toJson()) }
        try { OnlineCacheDetail.fromJson(wrongEntry); fail("Cross-item entry") } catch (_: IllegalArgumentException) { }
    }

    @Test fun cachedNextEpisodeReadsOnlyLocalSnapshotAndViewingState() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(reply(cache())); server.enqueue(reply(state()))
            val next = resolveOnlineEpisode(api(server), request(), OnlineEpisodeDirection.Next)!!
            assertFalse(next.requiresNetwork)
            assertTrue(next.request.localCache)
            assertEquals(identity(2), next.request.identity)
            assertEquals("/prefix/api/online/cache/items/$item", server.takeRequest().path)
            assertTrue(server.takeRequest().path!!.startsWith("/prefix/api/online/state/items/"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun previousUsesItsOwnResumePositionAndWriterAndKeepsAutoplayOff() = runBlocking {
        MockWebServer().use { server ->
            val client = api(server)
            val current = request().copy(identity = identity(2), position = 70.0, writerRevision = 42, autoplay = false)
            for (completed in listOf(false, true)) {
                val progress = JSONObject().put("identity", identity(1).toJson()).put("position", 33.0)
                    .put("duration", 90).put("updated_at", 100).put("paused", true)
                    .put("completed", completed).put("writer_revision", 7)
                server.enqueue(reply(cache()))
                server.enqueue(reply(state().put("selected_progress", progress)))
                val previous = resolveOnlineEpisode(client, current, OnlineEpisodeDirection.Previous)!!
                assertFalse(previous.requiresNetwork)
                assertEquals(identity(1), previous.request.identity)
                assertEquals(setOf(OnlineEpisodeDirection.Next), previous.request.episodeDirections)
                assertEquals(if (completed) 0.0 else 33.0, previous.request.position, 0.001)
                assertEquals(7L, previous.request.writerRevision)
                assertFalse(previous.request.autoplay)
                assertTrue(previous.request.localCache)
                assertEquals("/prefix/api/online/cache/items/$item", server.takeRequest().path)
                assertEquals("/prefix/api/online/state/items/$item?episode_id=${identity(1).episodeId}&line_id=$line",
                    server.takeRequest().path)
            }
        }
    }

    @Test fun previousNeverSkipsAnUncachedEpisodeOrChangesViewingIdentity() = runBlocking {
        MockWebServer().use { server ->
            val client = api(server)
            val current = request().copy(identity = identity(3))
            server.enqueue(reply(cache(listOf("ready", "queued", "ready"))))
            server.enqueue(reply(state()))
            val previous = resolveOnlineEpisode(client, current, OnlineEpisodeDirection.Previous)!!
            assertTrue(previous.requiresNetwork)
            assertEquals(identity(2), previous.request.identity)
            server.enqueue(reply(cache()))
            server.enqueue(reply(state().put("scope_token", "b".repeat(64))))
            try { resolveOnlineEpisode(client, current, OnlineEpisodeDirection.Previous); fail("Scope changed") }
            catch (e: ApiException) { assertEquals("online_state_scope_changed", e.code) }
            assertEquals(4, server.requestCount)
            repeat(4) { assertFalse(server.takeRequest().path!!.contains("/catalog/")) }
        }
    }

    @Test fun anUncachedAdjacentEpisodeRequiresExplicitNetworkChoiceAndDoesNotSkipToTheNextReadyOne() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(reply(cache(listOf("ready", "paused", "ready")))); server.enqueue(reply(state()))
            val next = resolveOnlineEpisode(api(server), request(), OnlineEpisodeDirection.Next)!!
            assertTrue(next.requiresNetwork)
            assertFalse(next.request.localCache)
            assertEquals(identity(2), next.request.identity)
            repeat(2) { assertFalse(server.takeRequest().path!!.contains("/catalog/")) }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun aDeletedCacheStopsContinuousPlaybackWithoutTryingTheProvider() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404).setBody("{}"))
            try { resolveOnlineEpisode(api(server), request(), OnlineEpisodeDirection.Next); fail("Deleted snapshot") }
            catch (error: ApiException) { assertEquals(404, error.status) }
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun aDeletedEpisodeSendsTheAtomicCacheOnlyHeaderAndNeverRetriesOnline() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(409).setBody("{\"code\":\"online_cache_not_ready\"}"))
            try { api(server).createSession(identity(1), cacheOnly = true); fail("Deleted entry must stop") }
            catch (error: ApiException) { assertEquals("online_cache_not_ready", error.code) }
            val call = server.takeRequest()
            assertEquals("/prefix/api/online/sessions", call.path)
            assertEquals("true", call.getHeader("X-Online-Cache-Only"))
            assertEquals(identity(1).toJson().toString(), JSONObject(call.body.readUtf8()).toString())
            assertEquals(1, server.requestCount)
        }
    }
}
