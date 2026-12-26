package org.jzmedia.tv.ui

import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.jzmedia.tv.data.LiveChannel
import org.jzmedia.tv.data.LiveLine
import org.jzmedia.tv.data.LiveOfficialPage
import org.jzmedia.tv.data.LiveQuality
import org.jzmedia.tv.data.MediaQuality
import org.jzmedia.tv.playback.VideoStats
import org.jzmedia.tv.playback.LivePlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Send actual Android D-pad events through the activity, including separate press and release frames. */
class LivePlayerInteractionTest {
    private val channels = (1..3).map {
        LiveChannel("tv$it", it, "测试台$it", "央视", emptyList(), it == 2, 0,
            listOf(LiveLine("a", "线路 A", null, true)))
    }
    private val state = mutableStateOf(LivePlaybackState(channels, "tv1", loading = false, playing = true))
    private val tunes = mutableListOf<Int>()
    private val favorites = mutableListOf<Int>()
    private val page = LiveOfficialPage("临安综合", "https://web.guangdianyun.tv/tv/2747?uin=3568", listOf("杭州临安"))
    private val opened = mutableListOf<LiveOfficialPage>()
    private var browserAvailable = true
    private var exits = 0
    private lateinit var scenario: ActivityScenario<ComponentActivity>

    private fun mounted(test: () -> Unit) {
        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
            scenario = activity
            scenario.onActivity { host ->
                host.setContent {
                    MaterialTheme {
                        LivePlayerContent(state.value, { channel, quality, line ->
                            tunes.add(channel.number)
                            state.value = state.value.copy(selected = channel.id, quality = quality, line = line)
                        }, { favorites.add(it.number) }, {}, { exits++ }, { opened.add(it); browserAvailable })
                    }
                }
            }
            settle()
            test()
        }
    }

    private fun settle() {
        // The panel and its focus requester are installed on different frames.
        val ready = CountDownLatch(1)
        scenario.onActivity {
            val clock = Choreographer.getInstance()
            clock.postFrameCallback { clock.postFrameCallback { clock.postFrameCallback { ready.countDown() } } }
        }
        assertTrue("UI did not produce frames", ready.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun press(code: Int, release: Boolean = true) {
        val start = SystemClock.uptimeMillis()
        val actions = if (release) listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP) else listOf(KeyEvent.ACTION_DOWN)
        for (action in actions) {
            scenario.onActivity {
                it.dispatchKeyEvent(KeyEvent(start, SystemClock.uptimeMillis(), action, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_DPAD))
            }
            settle()
        }
    }

    private fun back() {
        scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
        settle()
    }

    // From the channel list, preview a category on the left, then enter its rows.
    private fun browseCategory(index: Int) {
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        repeat(index) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
    }

    @Test fun railPreviewsAndRemembersEachListWithoutChangingTheChannel() = mounted {
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        browseCategory(1) // Favorites contains only channel two.
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_CENTER) // Enter All, with focus back on channel three.
        assertTrue(tunes.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(3), tunes)
    }

    @Test fun emptyRecentGroupKeepsTheRemoteInTheCategoryRail() = mounted {
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        browseCategory(2)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_UP)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertTrue(tunes.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(2), tunes)
    }

    @Test fun missingReleaseWhenOpeningGuideDoesNotSwallowTheNextConfirm() = mounted {
        press(KeyEvent.KEYCODE_DPAD_CENTER, release = false)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertTrue(tunes.isEmpty())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(2), tunes)
    }

    @Test fun onlyConfirmedGroupAffectsFullScreenChannelStepping() {
        state.value = state.value.copy(channels = channels.map { it.copy(favorite = it.number != 2) })
        mounted {
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            browseCategory(1)
            back()
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(listOf(2), tunes)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            browseCategory(1)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(listOf(2, 1, 3), tunes)
        }
    }

    @Test fun longListReopensAtThePreviouslyFocusedChannel() {
        state.value = state.value.copy(channels = (1..60).map {
            channels.first().copy(id = "tv$it", number = it, name = "频道$it")
        })
        mounted {
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            repeat(18) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
            back()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(tunes.isEmpty())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(19), tunes)
        }
    }

    @Test fun keyReleaseDoesNotTuneAndReturningToChannelListRestoresFocus() = mounted {
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        back()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(emptyList<Int>(), tunes)
        // Restored focus must be on the second row even though channel one is still playing.
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(listOf(2, 3), tunes)
        assertEquals(0, exits)
    }

    @Test fun qualityAndLineSelectionStayReachableWithFullVideoMetrics() {
        val sample = MediaQuality(1920, 1080, "H.264", 50.0, 5100.0, "segment")
        state.value = state.value.copy(video = VideoStats(sample, 1, 3), channels = channels.map {
            it.copy(lines = listOf(LiveLine("a", "线路 A", 1080, true, sample)))
        })
        mounted {
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            repeat(2) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(LiveQuality.HD, state.value.quality)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            repeat(5) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals("a", state.value.line)
            assertEquals(LiveQuality.HD, state.value.quality)
            assertEquals(listOf(1, 1), tunes)
        }
    }

    @Test fun groupsSettingsNumbersAndBackDoNotTuneUntilConfirmed() = mounted {
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        browseCategory(1)
        assertEquals(emptyList<Int>(), tunes)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(2), tunes)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(2), favorites)
        back()
        assertEquals(0, exits)
        press(KeyEvent.KEYCODE_3)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf(2, 3), tunes)
        back()
        assertEquals(1, exits)
    }

    @Test fun officialPageNeedsConfirmationAndMissingBrowserKeepsPlaybackOpen() {
        state.value = state.value.copy(officialPages = listOf(page))
        browserAvailable = false
        mounted {
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            browseCategory(6)
            assertTrue(opened.isEmpty())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(page), opened)
            assertTrue(tunes.isEmpty())
            assertEquals(0, exits)
            back()
            assertEquals(0, exits)
        }
    }

    @Test fun officialPageWorksWithoutAnHlsChannelAndClosesLiveOnLaunch() {
        state.value = LivePlaybackState(loading = false, error = "暂无可用频道", officialPages = listOf(page))
        mounted {
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(opened.isEmpty())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(page), opened)
            assertTrue(tunes.isEmpty())
            assertEquals(1, exits)
        }
    }

    @Test fun manualChannelChangeKeepsTheOfficialPagesCategory() {
        state.value = state.value.copy(officialPages = listOf(page))
        mounted {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertEquals(listOf(2), tunes)
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            browseCategory(6)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(page), opened)
            assertEquals(listOf(2), tunes)
        }
    }

    @Test fun managedPageRequiresDomainConfirmationAndBackRestoresItsFocus() {
        val custom = LiveOfficialPage("演示电视台", "https://live.example.org/tv", emptyList(), "live.example.org")
        state.value = state.value.copy(officialPages = listOf(page, custom))
        mounted {
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            browseCategory(6)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(opened.isEmpty())
            back()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(opened.isEmpty())
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals(listOf(custom), opened)
            assertTrue(tunes.isEmpty())
            assertEquals(1, exits)
        }
    }

    @Test fun replacingACustomPageCancelsPendingNavigation() {
        val custom = LiveOfficialPage("演示电视台", "https://live.example.org/tv", emptyList(), "live.example.org")
        state.value = state.value.copy(officialPages = listOf(custom))
        mounted {
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            browseCategory(6)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(opened.isEmpty())
            state.value = state.value.copy(officialPages = listOf(custom.copy(url = custom.url + "2")))
            settle()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(opened.isEmpty())
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            assertTrue(opened.isEmpty())
            assertTrue(tunes.isEmpty())
            assertEquals(0, exits)
        }
    }
}
