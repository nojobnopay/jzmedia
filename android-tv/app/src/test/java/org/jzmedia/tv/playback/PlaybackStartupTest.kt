package org.jzmedia.tv.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.jzmedia.tv.data.ApiException
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.OnlineApi
import org.jzmedia.tv.data.OnlineDescriptor
import org.jzmedia.tv.data.OnlineIdentity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PlaybackStartupTest {
    private val local = PlaybackRequest("movie", 42, "test")

    @Test fun nativeAssIsOnlyNeededForAssOrSsaIncludingNonDefaultTracks() {
        assertFalse(hasAssTrack(JSONObject()))
        assertFalse(hasAssTrack(JSONObject("""{"subs":[{"codec":"subrip"},{"codec":"hdmv_pgs_subtitle"}]}""")))
        for (codec in listOf("ass", "ssa")) {
            assertTrue(hasAssTrack(JSONObject("""{"subs":[{"codec":"srt","default":1},{"codec":"$codec","default":0}]}""")))
        }
    }

    @Test fun resumeOverlapsMediaAndWaitsForBothResults() = runBlocking {
        val media = CompletableDeferred<Unit>()
        val read = CompletableDeferred<Unit>()
        val position = withTimeout(3000) {
            localPlaybackStart(local, {
                media.complete(Unit); read.await(); 600.0
            }, {
                read.complete(Unit); media.await(); 120.0
            }, { error("Unexpected reset") })
        }
        assertEquals(120.0, position, 0.0)
        assertEquals(0.0, localPlaybackStart(local, { 600.0 }, { 580.0 }, { error("reset") }), 0.0)
    }

    @Test fun explicitHandoffNeverReadsOrClearsAndReplayWaitsForMedia() = runBlocking {
        for (resume in listOf(true, false)) {
            val position = localPlaybackStart(local.copy(position = 5.0, resume = resume), { 600.0 },
                { error("Unexpected read") }, { error("Unexpected reset") })
            assertEquals(5.0, position, 0.0)
        }
        val replay = local.copy(resume = false)
        val actions = mutableListOf<String>()
        val failure = runCatching {
            localPlaybackStart(replay, { error("probe") }, { error("Unexpected read") }, { actions += "clear" })
        }
        assertEquals("probe", failure.exceptionOrNull()?.message)
        assertTrue(actions.isEmpty())
        val position = localPlaybackStart(replay, { actions += "media"; 600.0 },
            { error("Unexpected read") }, { actions += "clear" })
        assertEquals(listOf("media", "clear"), actions)
        assertEquals(0.0, position, 0.0)
    }

    @Test fun failedProbeAndCancellationBothStopTheProgressRead() = runBlocking {
        for (cancel in listOf(true, false)) {
            val reading = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            withTimeout(3000) {
                val job = launch {
                    try {
                        localPlaybackStart(local, {
                            reading.await()
                            if (cancel) awaitCancellation()
                            throw ApiException(403, "denied")
                        }, {
                            reading.complete(Unit)
                            try { awaitCancellation() } finally { stopped.complete(Unit) }
                        }, { error("Unexpected reset") })
                        fail("Playback started")
                    } catch (error: ApiException) { assertEquals(403, error.status) }
                }
                reading.await()
                if (cancel) job.cancelAndJoin() else job.join()
                assertTrue(stopped.isCompleted)
            }
        }
    }

    private val identity = OnlineIdentity("src_" + "a".repeat(32), "itm_" + "1".repeat(32),
        "movie", lineId = "ln_" + "2".repeat(32))
    private val descriptor = OnlineDescriptor(identity, "s".repeat(42), "/media", "mp4", 90.0, 123456L)

    @Test fun onlineAndCacheOpenOneSessionDuringTheProgressReadAndHandItOffOnce() = runBlocking {
        for (cacheOnly in listOf(true, false)) MockWebServer().use { server ->
            val sent = CountDownLatch(1)
            val allowSession = CountDownLatch(1)
            val session = descriptor.sessionId
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") {
                        sent.countDown()
                        if (!allowSession.await(4, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                        return MockResponse().setBody(JSONObject().put("identity", identity.toJson())
                            .put("session_id", session).put("media_url", "/api/online/sessions/$session/media")
                            .put("transport", "mp4").put("processing", "passthrough").put("seekable", true)
                            .put("cached", cacheOnly).put("time_offset_seconds", 0).put("expires_at", 2345678900L).toString())
                    }
                    if (!sent.await(3, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                    return MockResponse().setBody(JSONObject().put("item_id", identity.itemId).put("favorite", false)
                        .put("available", true).put("reason", "").put("generation", 1)
                        .put("scope_token", "a".repeat(64)).toString())
                }
            }
            val online = OnlineApi(JzApi(server.url("/").toString()))
            var handedOff: PendingOnlineSession? = null
            try {
                prepareOnlinePlayback(online, identity, cacheOnly, null) { current, pending ->
                    assertEquals(identity.itemId, current?.itemId)
                    handedOff = pending
                    true
                }
            } finally { allowSession.countDown() }
            val pending = requireNotNull(handedOff)
            assertEquals(cacheOnly, pending.take()?.cached)
            assertNull(pending.take())
            pending.discard()
            val requests = List(2) { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
            val post = requests.single { it.method == "POST" }
            assertEquals("/api/online/sessions", post.path)
            assertEquals(if (cacheOnly) "true" else null, post.getHeader("X-Online-Cache-Only"))
            assertEquals(identity, OnlineIdentity.fromJson(JSONObject(post.body.readUtf8())))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun deniedPlaybackStateNeverHandsOffToTheController() = runBlocking {
        for (status in listOf(401, 403)) MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(status)
            }
            val online = OnlineApi(JzApi(server.url("/").toString()))
            val failure = runCatching {
                prepareOnlinePlayback(online, identity, false, null) { _, _ -> error("Denied handoff") }
            }
            assertEquals(status, (failure.exceptionOrNull() as ApiException).status)
        }
    }

    @Test fun cancellingAnUnclaimedLateSessionReleasesOnlyThatSessionOnce() = runBlocking {
        val requested = CompletableDeferred<Unit>()
        val respond = CompletableDeferred<Unit>()
        val deleted = CompletableDeferred<String>()
        val deletes = AtomicInteger()
        val pending = PendingOnlineSession({
            withContext(NonCancellable) { requested.complete(Unit); respond.await(); descriptor }
        }, { deletes.incrementAndGet(); deleted.complete(it) }, null)
        withTimeout(3000) {
            requested.await()
            pending.discard()
            pending.discard()
            respond.complete(Unit)
            assertEquals(descriptor.sessionId, deleted.await())
            assertEquals(1, deletes.get())
        }
    }

    @Test fun preparationFailureReachesThePlayerWithoutCreatingAnotherSession() = runBlocking {
        val starts = AtomicInteger()
        val pending = PendingOnlineSession({ starts.incrementAndGet(); throw ApiException(429, "busy") },
            { error("Unexpected deletion") }, null)
        val error = runCatching { pending.take() }.exceptionOrNull()
        pending.discard()
        assertEquals(429, (error as ApiException).status)
        assertEquals(1, starts.get())
    }
}
