package org.jzmedia.tv.playback

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.jzmedia.tv.data.ApiException
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.OnlineApi
import org.jzmedia.tv.data.OnlineEpisodeDirection.Next
import org.jzmedia.tv.data.OnlineEpisodeDirection.Previous
import org.jzmedia.tv.data.OnlineIdentity

class OnlineEpisodeTest {
    private val source = "src_" + "1".repeat(32)
    private val item = "itm_" + "2".repeat(32)
    private val line = "ln_" + "3".repeat(32)
    private val scope = "a".repeat(64)
    private fun id(n: Int) = OnlineIdentity(source, item, "episode", "ep_" + n.toString(16).padStart(32, '0'), line)
    private fun request(n: Int) = OnlinePlaybackRequest(id(n), "Show", "show", scopeToken = scope)
    private fun detail(vararg numbers: Int) = JSONObject()
        .put("source", JSONObject().put("id", source).put("name", "Source").put("provider", "maccms"))
        .put("item", JSONObject().put("id", item).put("source_id", source).put("kind", "tv").put("title", "Show"))
        .put("description", "").put("year", "").put("attribution", JSONArray())
        .put("lines", JSONArray().put(JSONObject().put("id", line).put("label", "Main")
            .put("entries", JSONArray(numbers.map { number -> JSONObject().put("label", "第${number}集")
                .put("identity", id(number).toJson()).put("supported", true).put("transport", "hls").put("reason", "") }))))
    private fun snapshot() = JSONObject().put("external_id", "show").put("detail", detail(49, 50))
        .put("entries", JSONArray().put(JSONObject().put("identity", id(49).toJson()).put("state", "ready")))
    private fun state() = JSONObject().put("item_id", item).put("favorite", false).put("available", true)
        .put("reason", "").put("generation", 0).put("scope_token", scope)
    private fun MockWebServer.reply(body: JSONObject) = enqueue(MockResponse().setBody(body.toString()))

    @Test fun onlyConfirmedNetworkPlaybackCanDiscoverNewEpisodesBeyondTheSnapshot() = runBlocking {
        MockWebServer().use { server ->
            val online = OnlineApi(JzApi(server.url("/").toString()))
            server.reply(snapshot())
            server.reply(state())
            val pending = resolveOnlineEpisode(online, request(49).copy(localCache = true), Next)!!
            assertEquals("/api/online/cache/items/$item", server.takeRequest().path)
            assertTrue(server.takeRequest().path!!.startsWith("/api/online/state/items/"))
            assertTrue(pending.requiresNetwork)
            assertEquals(id(50), pending.request.identity)
            assertNull(pending.request.episodeDirections)
            assertEquals(2, server.requestCount)

            // Only the confirmed handoff mounts the new player and asks for its navigation.
            server.reply(detail(49, 50, 52))
            val directions = onlinePlaybackDirections(online, pending.request, localCache = false)
            assertEquals(setOf(Previous, Next), directions)
            assertTrue(server.takeRequest().path!!.startsWith("/api/online/catalog/detail?"))
            for (automatic in listOf(false, true)) {
                server.reply(detail(49, 50, 51, 52))
                server.reply(state())
                val next = resolveOnlineEpisode(online, pending.request.copy(autoplay = automatic), Next)!!
                assertTrue(server.takeRequest().path!!.startsWith("/api/online/catalog/detail?"))
                assertTrue(server.takeRequest().path!!.startsWith("/api/online/state/items/"))
                assertFalse(next.requiresNetwork)
                assertEquals(id(51), next.request.identity)
                assertEquals(automatic, next.request.autoplay)
                assertEquals(setOf(Previous, Next), next.request.episodeDirections)
                assertEquals(next.request.episodeDirections, onlinePlaybackDirections(online, next.request, false))
            }
            assertEquals(7, server.requestCount)
        }
    }

    @Test fun switchingVersionsUsesTheTargetLineAndDoesNotInventBoundaryButtons() = runBlocking {
        MockWebServer().use { server ->
            val online = OnlineApi(JzApi(server.url("/").toString()))
            server.reply(detail(1, 2))
            assertEquals(setOf(Next), onlinePlaybackDirections(online, request(1), false))
            server.reply(detail(1, 2))
            assertEquals(setOf(Previous), onlinePlaybackDirections(online, request(2), false))
            server.reply(detail(2))
            assertTrue(onlinePlaybackDirections(online, request(2), false).isEmpty())
            repeat(3) { assertTrue(server.takeRequest().path!!.startsWith("/api/online/catalog/detail?")) }
            // A server-side cache hit replaces the catalogue context even if the request was online.
            server.reply(snapshot())
            val network = request(49).copy(episodeDirections = setOf(Previous, Next))
            assertEquals(setOf(Next), onlinePlaybackDirections(online, network, localCache = true))
            assertEquals("/api/online/cache/items/$item", server.takeRequest().path)
            server.enqueue(MockResponse().setResponseCode(404))
            try { onlinePlaybackDirections(online, network, true); fail("Missing cache must not contact a provider") }
            catch (error: ApiException) { assertEquals(404, error.status) }
            assertEquals("/api/online/cache/items/$item", server.takeRequest().path)
            assertEquals(5, server.requestCount)
        }
    }
}
