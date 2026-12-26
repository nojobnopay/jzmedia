package org.jzmedia.tv.data

import kotlinx.coroutines.runBlocking
import okhttp3.Cache
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PosterCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val normal = ViewingSession(token = "device-credential")
    private val path = "/posters/movies/123.jpg"

    @Test fun revalidatesEveryHitAndNeverReplaysAfterDenial() = runBlocking {
        MockWebServer().use { server ->
            Cache(temp.newFolder(), 1024 * 1024L).use { cache ->
                val api = JzApi(server.url("/prefix/").toString(), "user-credential", normal, posterCache = cache)
                server.enqueue(MockResponse().setHeader("ETag", "\"v1\"").setHeader("Cache-Control", "max-age=600").setBody("cover"))
                assertEquals("cover", api.getPosterBytes(path).decodeToString())
                assertNull(server.takeRequest().getHeader("If-None-Match"))
                server.enqueue(MockResponse().setResponseCode(304))
                assertEquals("cover", api.getPosterBytes(path).decodeToString())
                val conditional = server.takeRequest()
                assertEquals("\"v1\"", conditional.getHeader("If-None-Match"))
                assertEquals(normal.token, conditional.getHeader("X-Viewing-Session"))
                assertEquals(1, cache.hitCount())
                server.enqueue(MockResponse().setResponseCode(403))
                try { api.getPosterBytes(path); fail("Expected access denied") }
                catch (e: ApiException) { assertEquals(403, e.status) }
                server.takeRequest()
                server.enqueue(MockResponse().setHeader("ETag", "\"v2\"").setBody("updated"))
                assertEquals("updated", api.getPosterBytes(path).decodeToString())
                server.takeRequest()
                val child = api.withViewingSession(normal.copy(mode = "children", enabled = true))
                server.enqueue(MockResponse().setBody("child"))
                assertEquals("child", child.getPosterBytes(path).decodeToString())
                assertNull(server.takeRequest().getHeader("If-None-Match"))
                cache.flush()
                assertFalse(temp.root.walk().filter { it.isFile }.any { it.readText().contains("-credential") })
            }
        }
    }

    @Test fun cardAndOriginalUseDifferentValidatorsAndOnlyLocalFilesOptIn() = runBlocking {
        MockWebServer().use { server ->
            Cache(temp.newFolder(), 1024 * 1024L).use { cache ->
                val api = JzApi(server.url("/prefix/").toString(), viewing = normal, posterCache = cache)
                for (card in listOf(true, false)) {
                    val variant = if (card) "card" else "original"
                    server.enqueue(MockResponse().setHeader("ETag", "\"$variant\"").setBody(variant))
                    assertEquals(variant, api.getPosterBytes(path, card).decodeToString())
                    val request = server.takeRequest()
                    assertEquals("/prefix$path" + (if (card) "?thumb=card" else ""), request.path)
                    assertNull(request.getHeader("If-None-Match"))
                }
                server.enqueue(MockResponse().setResponseCode(304))
                assertEquals("card", api.getPosterBytes(path, card = true).decodeToString())
                assertEquals("\"card\"", server.takeRequest().getHeader("If-None-Match"))
                for (other in listOf("/api/movies/1/backdrop", "/api/online/catalog/artwork/1/token", "$path?v=1")) {
                    server.enqueue(MockResponse().setBody("same"))
                    api.getPosterBytes(other, card = true)
                    assertEquals("/prefix$other", server.takeRequest().path)
                }
                val child = api.withViewingSession(normal.copy(mode = "children", enabled = true))
                server.enqueue(MockResponse().setBody("child"))
                child.getPosterBytes(path, card = true)
                val request = server.takeRequest()
                assertEquals("/prefix$path?thumb=card", request.path)
                assertNull(request.getHeader("If-None-Match"))
            }
        }
    }

    @Test fun respectsNoStoreAndNeverPersistsCredentialsNamedInVary() = runBlocking {
        MockWebServer().use { server ->
            Cache(temp.newFolder(), 1024 * 1024L).use { cache ->
                val api = JzApi(server.url("/").toString(), "user-credential", normal, posterCache = cache)
                for ((name, value) in listOf("Cache-Control" to "no-store", "Vary" to "X-Api-Token",
                    "Vary" to "X-Viewing-Session", "Set-Cookie" to "secret", "X-Viewing-Mode" to "private")) {
                    server.enqueue(MockResponse().setHeader("ETag", "\"v1\"").setHeader(name, value).setBody("private"))
                    assertEquals("private", api.getPosterBytes(path).decodeToString())
                    assertNull(server.takeRequest().getHeader("If-None-Match"))
                }
                assertEquals(0, cache.writeSuccessCount())
            }
        }
    }

    @Test fun onlyOrdinaryLocalArtworkWithoutQueryParametersIsEligible() {
        for (session in listOf(null, normal.copy(mode = "private"), normal.copy(enabled = true),
            normal.copy(mode = "children"), normal.copy(managementUnlocked = true))) {
            assertFalse(PosterCache.allowed(path, session))
        }
        for (url in listOf("$path?token=test", "/api/movies/1/backdrop", "/posters/tv/../other.jpg",
            "/api/online/catalog/artwork/token", "/posters/custom/abc.png")) {
            assertFalse(PosterCache.allowed(url, normal))
        }
    }
}
