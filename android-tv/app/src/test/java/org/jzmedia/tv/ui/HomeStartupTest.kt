package org.jzmedia.tv.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.jzmedia.tv.data.ApiException
import org.junit.Assert.*
import org.junit.Test

class HomeStartupTest {
    @Test fun bothRecentReadsGetPriorityWithIndependentRetryAndBoundedWait() = runBlocking {
        val order = HomeLoadOrder("nav:home")
        val wall = async(start = CoroutineStart.UNDISPATCHED) { order.awaitRecent() }
        assertFalse(wall.isCompleted)
        order.settled(1)
        order.settled(1)
        yield()
        assertFalse(wall.isCompleted)
        order.settled(0)
        wall.await()
        withTimeout(2_000L) { HomeLoadOrder("nav:home").awaitRecent() }
        for (key in listOf("home-watchlist:all", "newmovie:3", "newshow:5")) {
            val restored = async(start = CoroutineStart.UNDISPATCHED) { HomeLoadOrder(key).awaitRecent() }
            assertTrue(restored.isCompleted)
        }
    }

    @Test fun slowBackdropShowsOneCoverThenUpgradesAndDoesNotHoldUpQuickHits() = runBlocking {
        val shown = CompletableDeferred<String>()
        val paths = mutableListOf<String>()
        val result = loadHomeArtwork<String>("wide", "cover", true, { shown.complete(it) }) {
            paths += it
            if (it == "wide") withTimeout(2_000L) { assertEquals("cover", shown.await()) }
            it
        }
        assertEquals("wide", result)
        assertEquals(listOf("wide", "cover"), paths)
        assertEquals("wide", loadHomeArtwork<String>("wide", "cover", true, { fail() }) {
            assertEquals("wide", it)
            it
        })
    }

    @Test fun deniedBackdropClearsPreviewAndCancelsOutstandingCover() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        val result = loadHomeArtwork<String>("wide", "cover", true, { fail() }) {
            if (it == "wide") {
                withTimeout(2_000L) { started.await() }
                throw ApiException(403, "denied")
            }
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled = true }
        }
        assertNull(result)
        assertTrue(cancelled)
        assertNull(loadHomeArtwork<String>("wide", "cover", false, { fail() }) {
            assertEquals("wide", it)
            throw ApiException(401, "denied")
        })
    }
}
