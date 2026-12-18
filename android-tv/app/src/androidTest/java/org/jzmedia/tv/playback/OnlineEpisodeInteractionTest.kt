package org.jzmedia.tv.playback

import android.view.Choreographer
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.jzmedia.tv.data.OnlineEpisodeDirection
import org.jzmedia.tv.data.OnlineEpisodeDirection.Next
import org.jzmedia.tv.data.OnlineEpisodeDirection.Previous
import org.jzmedia.tv.data.OnlineIdentity

/** Dispatch D-pad events through the Android activity with a synthetic playback state. */
class OnlineEpisodeInteractionTest {
    private val state = mutableStateOf(OnlinePlaybackState(localCache = true, loading = false, playing = false,
        playWhenReady = false, firstFrame = true, position = 30.0, duration = 600.0, seekable = true))
    private val selected = mutableListOf<OnlineEpisodeDirection>()
    private var confirmed: OnlineEpisode? = null
    private var cancelled = 0
    private lateinit var activity: ActivityScenario<ComponentActivity>

    private fun request(number: String, directions: Set<OnlineEpisodeDirection>) = OnlinePlaybackRequest(
        OnlineIdentity("src_" + "1".repeat(32), "itm_" + "2".repeat(32), "episode",
            "ep_" + number.repeat(32), "ln_" + "3".repeat(32)),
        "合成剧集", "show", scopeToken = "", localCache = true, episodeDirections = directions)

    private fun mounted(request: OnlinePlaybackRequest, test: () -> Unit) {
        val actions = OnlinePlayerActions(toggle = {}, setPlaying = {}, skip = {}, seek = {}, retry = {},
            selectEpisode = { selected += it }, playNetworkEpisode = { confirmed = it },
            cancelEpisode = { cancelled++; state.value = state.value.copy(episodeLoading = null, episode = null) },
            setRate = {}, setTrack = { _, _ -> }, close = { error("Unexpected exit") })
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            activity = scenario
            scenario.onActivity { host ->
                host.setContent { MaterialTheme { OnlinePlayerContent(request, state.value, actions) } }
            }
            settle()
            test()
        }
    }

    private fun settle() {
        // Allow composition, scrolling and the subsequent focus request to run.
        val ready = CountDownLatch(1)
        activity.onActivity {
            val clock = Choreographer.getInstance()
            fun afterFrames(count: Int) {
                if (count == 0) ready.countDown() else clock.postFrameCallback { afterFrames(count - 1) }
            }
            afterFrames(4)
        }
        assertTrue("Player did not render", ready.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun press(code: Int) {
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            activity.onActivity { it.dispatchKeyEvent(KeyEvent(action, code)) }
            settle()
        }
    }

    @Test fun manualSwitchesBeforeAndAfterTheEndWithoutAutoplay() = mounted(request("5", setOf(Previous, Next))) {
        state.value = state.value.copy(playing = true, playWhenReady = true)
        activity.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(Previous, Next), selected)
        state.value = state.value.copy(ended = true, playing = false, playWhenReady = false)
        settle()
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(Previous, Next, Previous), selected)
    }

    @Test fun firstEpisodeOnlyOffersNextAndMoviesGoStraightToSettings() {
        state.value = state.value.copy(ended = true)
        mounted(request("1", setOf(Next))) {
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(Next), selected)
        }
        selected.clear()
        val movie = OnlineIdentity("src_" + "1".repeat(32), "itm_" + "2".repeat(32), "movie")
        mounted(OnlinePlaybackRequest(movie, "合成电影", "film", scopeToken = "", localCache = true)) {
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(selected.isEmpty())
        }
    }

    @Test fun lastEpisodeAllowsBackToCancelAndRequiresExplicitNetworkChoice() {
        state.value = state.value.copy(ended = true)
        mounted(request("5", setOf(Previous))) {
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            state.value = state.value.copy(episodeLoading = Previous)
            settle()
            activity.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            settle()
            assertEquals(1, cancelled)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(Previous, Previous), selected)
            val previous = OnlineEpisode(request("4", setOf(Previous, Next)).copy(localCache = false), Previous, true)
            state.value = state.value.copy(episode = previous)
            settle()
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            assertNull(confirmed)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(previous, confirmed)
        }
    }
}
