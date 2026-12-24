package org.jzmedia.tv.data

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PgsDownloadTest {
    @get:Rule val files = TemporaryFolder()
    private val path = "/api/stream/42/sub/3.sup?kind=episode"

    @Test fun streamsChunkedSubtitlesLargerThanArtworkWithViewingCredentials() = runBlocking {
        MockWebServer().use { server ->
            val api = JzApi(server.url("/prefix").toString(), "api-token", ViewingSession(mode = "private", token = "viewer"))
            val payload = ByteArray(4 * 1024 * 1024 + 7) { it.toByte() }
            server.enqueue(MockResponse().setChunkedBody(Buffer().write(payload), 4096))
            val output = files.newFile()
            api.downloadPgs(path, output)
            assertArrayEquals(payload, output.readBytes())
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("GET", request.method)
            assertEquals("/prefix$path", request.path)
            assertEquals("api-token", request.getHeader("X-Api-Token"))
            assertEquals("tv", request.getHeader("X-Viewing-Client"))
            assertEquals("viewer", request.getHeader("X-Viewing-Session"))
        }
    }

    @Test fun rejectsOversizeBeforeCopyingAndPreservesViewingErrors() = runBlocking {
        MockWebServer().use { server ->
            val api = JzApi(server.url("/").toString())
            val output = files.newFile()
            server.enqueue(MockResponse().setBody("PG").setHeader("Content-Length", 128 * 1024 * 1024 + 1))
            try { api.downloadPgs(path, output); fail("Expected SUP size limit") }
            catch (e: ApiException) { assertTrue(e.message!!.contains("过大")) }
            assertEquals(0L, output.length())
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":{"code":"viewing_locked"}}"""))
            try { api.downloadPgs(path, output); fail("Expected viewing lock") }
            catch (e: ApiException) { assertEquals("viewing_locked", e.code) }
            assertEquals(0L, output.length())
        }
    }

    @Test fun neverFollowsRedirectsOutsideTheServer() = runBlocking {
        MockWebServer().use { server -> MockWebServer().use { other ->
            val api = JzApi(server.url("/").toString(), "api-token")
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url(path)))
            other.enqueue(MockResponse().setBody("PG"))
            try { api.downloadPgs(path, files.newFile()); fail("Expected redirect rejection") }
            catch (e: ApiException) { assertEquals(302, e.status) }
            assertEquals(0, other.requestCount)
        } }
    }

    @Test fun cancellationDuringStreamingLetsCallerRemoveThePartialFile() = runBlocking {
        MockWebServer().use { server ->
            val api = JzApi(server.url("/").toString())
            server.enqueue(MockResponse().setBody("x".repeat(256 * 1024))
                .throttleBody(4096, 100, TimeUnit.MILLISECONDS))
            val output = files.newFile()
            val job = launch { api.downloadPgs(path, output) }
            withTimeout(5000) { while (output.length() == 0L) delay(10) }
            assertTrue(output.length() < 256 * 1024)
            withTimeout(2000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
            assertTrue(output.delete())
        }
    }
}
