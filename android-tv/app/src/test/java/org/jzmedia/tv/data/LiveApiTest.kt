package org.jzmedia.tv.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LiveApiTest {
    private val sid = "s".repeat(43)
    private val media = "/api/live/sessions/$sid/media"
    private val session = """{"session_id":"$sid","channel_id":"cctv_1","line_id":"line2","transport":"hls","media_url":"$media"}"""

    private suspend fun connect(server: MockWebServer, feature: Boolean = true): JzApi {
        val api = JzApi(server.url("/jz/").toString(), "token")
        val features = if (feature) """["live_tv"]""" else """["online_vod"]"""
        server.enqueue(MockResponse().setBody("""{"protocol_version":1,"features":$features}"""))
        server.enqueue(MockResponse().setBody("""{"protocol_version":1}"""))
        api.checkConnection()
        repeat(2) { server.takeRequest() }
        return api.withViewingSession(ViewingSession("normal", token = "device"))
    }

    @Test fun liveIsIndependentFromOnlineVodAndProtectedByViewingMode() = runBlocking {
        MockWebServer().use { server ->
            val legacy = connect(server, false)
            assertFalse(legacy.supportsLiveTv)
            assertTrue(legacy.supportsOnlineVod)
            val api = connect(server)
            assertTrue(api.supportsLiveTv)
            assertFalse(api.supportsOnlineVod)
            val child = api.withViewingSession(ViewingSession("children", token = "child"))
            for (client in listOf(legacy, child)) {
                try { LiveApi(client).catalog(); fail("Expected unavailable feature") }
                catch (e: ApiException) { assertEquals(if (client === legacy) 404 else 403, e.status) }
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun listFavoritePlaybackFeedbackAndReleaseKeepTheDeviceAndProxyPrefix() = runBlocking {
        MockWebServer().use { server ->
            val live = LiveApi(connect(server))
            fun expect(method: String, path: String): JSONObject {
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("/jz/api/live/$path", request.path)
                assertEquals("token", request.getHeader("X-Api-Token"))
                assertEquals("device", request.getHeader("X-Viewing-Session"))
                assertNull(request.getHeader("X-Online-State-Scope"))
                return JSONObject(request.body.readUtf8().ifEmpty { "{}" })
            }
            server.enqueue(MockResponse().setBody("""{"enabled":true,"channels":[
                {"id":"local","number":20,"name":"本地台","group":"地方台","favorite":false,"lines":[]},
                {"id":"cctv_1","number":1,"name":"CCTV-1","group":"央视","aliases":["央视一套"],"favorite":true,
                 "last_played":1700000010,"lines":[{"id":"line1","name":"待重试","available":false},
                    {"id":"line2","name":"主线","height":null,"available":true}]}]}"""))
            val catalog = live.catalog()
            expect("GET", "channels")
            assertTrue(catalog.enabled)
            assertNull(catalog.summary)
            assertTrue(catalog.officialPages.isEmpty())
            assertEquals(listOf(1), catalog.channels.map { it.number })
            val channel = catalog.channels.first()
            assertEquals(listOf("央视一套"), channel.aliases)
            assertTrue(channel.available)
            assertNull(channel.lines.single().height)
            assertEquals("line2", channel.lines.single().id)
            server.enqueue(MockResponse().setBody("""{"favorite":false}"""))
            assertFalse(live.favorite(channel.id, false))
            assertFalse(expect("PUT", "channels/cctv_1/favorite").getBoolean("enabled"))
            server.enqueue(MockResponse().setBody(session))
            val active = live.create(channel.id, LiveQuality.HD, null, setOf("line1"))
            val body = expect("POST", "sessions")
            assertEquals("cctv_1", body.getString("channel_id"))
            assertEquals("hd", body.getString("quality"))
            assertEquals("line1", body.getJSONArray("exclude_line_ids").getString(0))
            assertFalse(body.has("line_id"))
            assertEquals(media, active.media)
            server.enqueue(MockResponse().setBody("{}"))
            live.feedback(active.id, "playing", 1080, 2150)
            val event = expect("POST", "sessions/$sid/feedback")
            assertEquals("playing", event.getString("event"))
            assertEquals(2150, event.getInt("startup_ms"))
            assertEquals(1080, event.getInt("height"))
            server.enqueue(MockResponse().setBody("{}"))
            live.probe(channel.id)
            expect("POST", "channels/cctv_1/probe")
            server.enqueue(MockResponse().setBody("{}"))
            live.release(active.id)
            expect("DELETE", "sessions/$sid")
            Unit
        }
    }

    @Test fun catalogUsesDefaultVerifiedListAndReadsLineCountsEvenWithoutChannels() = runBlocking {
        MockWebServer().use { server ->
            val live = LiveApi(connect(server))
            server.enqueue(MockResponse().setBody("""{"enabled":true,"channels":[],
                "summary":{"ready":0,"pending":4,"failed":2}}"""))
            val catalog = live.catalog()
            assertEquals("/jz/api/live/channels", server.takeRequest().path)
            assertEquals(LiveSummary(0, 4, 2), catalog.summary)
            assertTrue(catalog.channels.isEmpty())
        }
    }

    @Test fun onlyEnabledReviewedOfficialPagesCanOpenOutsideTheApp() {
        val linan = "https://web.guangdianyun.tv/tv/2747?uin=3568"
        val hangzhou = "https://tv.hoolo.tv/"
        val suzhou = (1..4).map { "https://www.csztv.com/zhibo$it.shtml" }
        val urls = listOf(linan, hangzhou, hangzhou + "xhmz/", hangzhou + "hzsh/", hangzhou + "utv/", hangzhou + "hzse/") + suzhou
        val others = listOf("http://tv.hoolo.tv/", "https://tv.hoolo.tv@example.org/", "intent://tv.hoolo.tv/",
            "https://www.csztv.com/zhibo5.shtml", suzhou.first() + "?channel=1", "https://csztv.com/zhibo1.shtml",
            "https://www.csztv.com.evil/zhibo1.shtml", "http://www.csztv.com/zhibo1.shtml",
            hangzhou + "?target=evil", hangzhou + "live.m3u8", linan + "&token=private", "https://tv.hoolo.tv.evil/")
        val pages = (urls + others + linan).joinToString(",") {
            """{"name":"测试频道","url":"$it","aliases":["测试别名",null]}"""
        }
        val json = JSONObject("""{"enabled":true,"channels":[],"official_pages":[$pages,null,{},3]}""")
        val catalog = parseLiveCatalog(json)
        assertEquals(urls, catalog.officialPages.map { it.url })
        assertEquals(listOf("测试别名"), catalog.officialPages.first().aliases)
        assertTrue(catalog.channels.isEmpty())
        assertTrue(parseLiveCatalog(json.put("enabled", false)).officialPages.isEmpty())
    }

    @Test fun customPagesRequireAnExplicitAdminMarkerAndValidateTheDestination() {
        val url = "https://live.example.com/tv/watch?channel=7"
        val rows = JSONArray()
        fun page(address: String, marker: Any = true) {
            rows.put(JSONObject().put("url", address).put("name", "测试电视台").put("custom", marker))
        }
        val invalid = listOf("http://live.example.com", "file:///tmp/live", "intent://live.example.com",
            "https://127.0.0.1/", "https://[::1]/", "https://0x7f.1/", "https://0177.0.0.1/",
            "https://127.0.0.0x1/", "https://localhost/", "https://server/", "https://example.local/",
            "https://example.lan/", "https://example.internal/", "https://example.home.arpa/",
            "https://example.test/", "https://user:pass@example.org/", "https://example.org:8443/",
            "https://live.example.com%40example.org/", "https://live.example.com\\@example.org/",
            "https://live.example.com:/", "https://live.example.com/#secret", "https://example.org/a b",
            "https://live.example.com/watch\nmore", "https://live.example.com/video.M3U8?channel=1",
            "https://example.org/%5c", "https://example.org/?q=%0d", "https://example.org/?wsSecret=private",
            "https://example.org/live.%6dp4", "https://example.org/live?api_key=private",
            "$url&authToken=private", "$url&access-token=private", "$url&%73ig=private", url + "x".repeat(4096))
        invalid.forEach { page(it) }
        page(url + "1", "true")
        page(url + "2", false)
        page(url)
        page(url)
        page("https://watch.example.org:443/")
        val json = JSONObject().put("enabled", true).put("channels", JSONArray()).put("official_pages", rows)
        val catalog = parseLiveCatalog(json)
        assertEquals(listOf("live.example.com", "watch.example.org"), catalog.officialPages.map { it.customHost })
        assertEquals(url, catalog.officialPages.first().url)
        assertTrue(catalog.channels.isEmpty())
        assertTrue(parseLiveCatalog(json.put("enabled", false)).officialPages.isEmpty())
    }

    @Test fun mismatchedSessionIsDiscardedWithoutFollowingItsMediaUrl() = runBlocking {
        MockWebServer().use { server ->
            val live = LiveApi(connect(server))
            for (invalid in listOf(session.replace(media, "https://other.example/media"),
                session.replace("line2", "lineX"), session.replace("cctv_1", "cctv_2"), session.replace("hls", "mp4"))) {
                server.enqueue(MockResponse().setBody(invalid))
                server.enqueue(MockResponse().setBody("{}"))
                try { live.create("cctv_1", LiveQuality.AUTO, "line2", emptySet()); fail("Accepted invalid session") }
                catch (e: ApiException) { assertFalse(e.message.orEmpty().contains("other.example")) }
                assertEquals("POST", server.takeRequest().method)
                val deletion = server.takeRequest()
                assertEquals("DELETE", deletion.method)
                assertEquals("/jz/api/live/sessions/$sid", deletion.path)
            }
            try { live.probe("../key"); fail("Path traversal") }
            catch (_: IllegalArgumentException) { assertEquals(10, server.requestCount) }
        }
    }
}
