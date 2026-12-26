package org.jzmedia.tv.data

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class LocalStreamClientTest {
    @Test fun reusesDecisionConnectionButHasIndependentCancellationAndNoMovieDeadline() = runBlocking {
        MockWebServer().use { server ->
            val api = JzApi(server.url("/tv/").toString(), "api", ViewingSession(token = "viewer"))
            server.enqueue(MockResponse().setBody("{}"))
            api.postPlayback("/api/stream/1/decide")
            assertEquals(0, server.takeRequest().sequenceNumber)

            val stream = api.newLocalStreamClient()
            assertEquals(0, stream.callTimeoutMillis)
            assertEquals(35_000, stream.readTimeoutMillis)
            server.enqueue(MockResponse().setBody("video"))
            val request = Request.Builder().url(api.absoluteUrl("/movie.mp4")).build()
            stream.newCall(request).execute().use { assertEquals("video", it.body!!.string()) }
            val media = server.takeRequest()
            assertEquals(1, media.sequenceNumber)
            assertEquals("viewer", media.getHeader("X-Viewing-Session"))
            assertEquals("api", media.getHeader("X-Api-Token"))

            server.enqueue(MockResponse().setBody("""{"saved":true}""").setBodyDelay(200, TimeUnit.MILLISECONDS))
            val save = async(start = CoroutineStart.UNDISPATCHED) { api.post("/api/stream/progress") }
            assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
            stream.dispatcher.cancelAll()
            assertTrue(save.await().getBoolean("saved"))
        }
    }

    @Test fun rejectsRedirectAndOutOfScopePlaylistUrlsBeforeSendingCredentials() {
        MockWebServer().use { server ->
            val api = JzApi(server.url("/tv/").toString(), "api")
            val stream = api.newLocalStreamClient()
            val target = server.url("/outside")
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target))
            server.enqueue(MockResponse().setBody("unexpected"))
            for (url in listOf(server.url("/tv/stream"), target)) {
                val request = Request.Builder().url(url).build()
                assertThrows(IOException::class.java) { stream.newCall(request).execute().close() }
            }
            assertEquals(1, server.requestCount)
        }
    }
}
