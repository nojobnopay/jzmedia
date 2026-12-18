package org.jzmedia.tv.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test

class HomeWatchlistTest {
    private fun movies(vararg ids: Int): MockResponse {
        val rows = ids.joinToString { """{"kind":"movie","id":$it}""" }
        return MockResponse().setBody("""{"items":[$rows],"has_more":false}""")
    }

    private fun MockWebServer.serve(libraries: String, page: (Long) -> MockResponse) {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/media-libraries") return MockResponse().setBody("""{"items":[$libraries]}""")
                val id = request.requestUrl?.queryParameter("media_library")?.toLongOrNull()
                return if (id == null) MockResponse().setResponseCode(400) else page(id)
            }
        }
    }

    @Test fun selectedLibraryReadsOnlyItsFirstTwelveInTheCurrentViewingMode() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(movies(*(1..14).toList().toIntArray()))
            val api = JzApi(server.url("/").toString(), viewing = ViewingSession("private", generation = 9, token = "device"))
            val preview = api.homeWatchlist(7)
            assertEquals((1L..12L).toList(), preview.items.map { it.target.id })
            assertFalse(preview.incomplete)
            assertEquals(1, server.requestCount)
            val call = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("/api/tv-client/watchlist?media_library=7&limit=12&offset=0", call.path)
            assertEquals("private", call.getHeader("X-Watchlist-Mode"))
            assertEquals("9", call.getHeader("X-Watchlist-Generation"))
            assertEquals("device", call.getHeader("X-Viewing-Session"))
        }
    }

    @Test fun allLibrariesInterleavesEnabledListsInServerOrderAndLabelsEachPoster() = runBlocking {
        MockWebServer().use { server ->
            server.serve("""{"id":3,"name":"家庭"},{"id":1,"enabled":false},{"id":2,"name":"动画"},{"id":3}""") {
                if (it == 3L) movies(8, 5, 9) else movies(4, 1)
            }
            val api = JzApi(server.url("/").toString(), viewing = ViewingSession("children", generation = 17, token = "device"))
            val preview = api.homeWatchlist(0)
            assertFalse(preview.incomplete)
            assertEquals(listOf(8L, 4L, 5L, 1L, 9L), preview.items.map { it.target.id })
            assertEquals(listOf(3L, 2L, 3L, 2L, 3L), preview.items.map { it.target.library })
            assertEquals(listOf("家庭", "动画", "家庭", "动画", "家庭"), preview.items.map { mediaLibraryLabel(it.row) })
            assertEquals(3, server.requestCount)
            assertEquals("/api/media-libraries", server.takeRequest(1, TimeUnit.SECONDS)!!.path)
            repeat(2) {
                val call = server.takeRequest(1, TimeUnit.SECONDS)!!
                assertEquals("children", call.getHeader("X-Watchlist-Mode"))
                assertEquals("17", call.getHeader("X-Watchlist-Generation"))
                assertEquals("device", call.getHeader("X-Viewing-Session"))
            }
        }
    }

    @Test fun allLibrariesStopsWhenFurtherLibrariesCannotEnterThePreview() = runBlocking {
        MockWebServer().use { server ->
            server.serve((1..21).joinToString { """{"id":$it}""" }) { movies(it.toInt(), it.toInt() + 100) }
            val preview = JzApi(server.url("/").toString()).homeWatchlist(0)
            assertEquals((1L..12L).toList(), preview.items.map { it.target.id })
            assertEquals(13, server.requestCount)
        }
    }

    @Test fun partialFailureKeepsOtherLibrariesAndDoesNotLookLikeAnEmptyList() = runBlocking {
        for (includeMovie in listOf(false, true)) MockWebServer().use { server ->
            server.serve("""{"id":1},{"id":2}""") {
                if (it == 1L) MockResponse().setResponseCode(503) else if (includeMovie) movies(7) else movies()
            }
            val result = JzApi(server.url("/").toString()).homeWatchlist(0)
            assertTrue(result.incomplete)
            assertEquals(if (includeMovie) listOf(7L) else emptyList(), result.items.map { it.target.id })
        }
    }

    @Test fun sessionAndScopeFailuresDiscardEvenSuccessfulLibraries() = runBlocking {
        for (status in listOf(401, 403, 409)) MockWebServer().use { server ->
            server.serve("""{"id":1},{"id":2}""") {
                if (it == 1L) movies(5) else MockResponse().setResponseCode(status)
            }
            try {
                JzApi(server.url("/").toString()).homeWatchlist(0)
                fail("A changed viewing scope cannot show a partial list")
            } catch (e: ApiException) { assertEquals(status, e.status) }
        }
    }

    @Test fun emptyDisabledMalformedAndUnavailableLibrariesAreDistinct() = runBlocking {
        MockWebServer().use { server ->
            val api = JzApi(server.url("/").toString())
            server.enqueue(MockResponse().setBody("""{"items":[{"id":1,"enabled":false}]}"""))
            assertEquals(HomeWatchlist(emptyList()), api.homeWatchlist(0))
            server.enqueue(MockResponse().setBody("{}"))
            try { api.homeWatchlist(0); fail("Missing library list") }
            catch (e: ApiException) { assertEquals(0, e.status) }
            server.enqueue(MockResponse().setBody("""{"items":[{"id":2}]}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            try { api.homeWatchlist(0); fail("All watchlist requests failed") }
            catch (e: ApiException) { assertEquals(503, e.status) }
        }
    }
}
