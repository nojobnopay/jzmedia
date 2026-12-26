package org.jzmedia.tv.ui

import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.ViewingSession

/** Exercise the real TV window and the separate keyboard dialog using native remote events. */
class OnlineSearchInteractionTest {
    private val device = InstrumentationRegistry.getInstrumentation()
    private val memory = FocusMemory("nav:online")
    private val state = OnlineScreenState()
    private lateinit var scenario: ActivityScenario<ComponentActivity>

    private fun catalogue() = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val source = """{"id":"src_${"1".repeat(32)}","name":"测试","provider":"maccms","capabilities":{"browse":true,"year_filter":true}}"""
            val films = (1..24).joinToString { """{"external_id":"$it","title":"合成影片$it","year":"2026","kind":"movie","description":""}""" }
            return when (request.path?.substringBefore('?')) {
                "/api/online/catalog/sources" -> MockResponse().setBody("""{"enabled":true,"items":[$source]}""")
                "/api/online/catalog/browse" -> MockResponse().setBody("""{"source":$source,"page":1,"page_count":1,"total":24,
                    "categories":[{"id":"film","name":"电影"},{"id":"action","name":"动作","parent_id":"film"}],
                    "items":[$films]}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    private fun await(label: String, check: (ComponentActivity) -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 8000
        while (SystemClock.uptimeMillis() < deadline) {
            var ready = false
            scenario.onActivity { ready = check(it) }
            if (ready) return
            SystemClock.sleep(30)
        }
        fail("Expected $label, focus=${memory.key}, keyboard=${state.keyboard}, ${state.sourcesError} ${state.searchError}")
    }

    private fun press(code: Int) {
        device.sendKeyDownUpSync(code)
        device.waitForIdleSync()
    }

    @Test fun crossingSearchNeverEditsAndBackFromPinyinReturnsInOnePress() {
        MockWebServer().use { server ->
            server.dispatcher = catalogue()
            val api = JzApi(server.url("/").toString(), viewing = ViewingSession(mode = "normal"))
            device.setInTouchMode(false)
            ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
                scenario = activity
                scenario.onActivity { host ->
                    host.setContent {
                        MaterialTheme {
                            Column {
                                TvNavigation("online", "测试", memory, showOnline = true) { error("Unexpected navigation") }
                                OnlineScreen(api, memory, state = state, onPlay = { error("Unexpected playback") },
                                    back = { error("Unexpected exit") })
                            }
                        }
                    }
                }
                await("catalogue") { it.hasWindowFocus() && memory.restored && state.results != null }
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                repeat(5) { press(KeyEvent.KEYCODE_DPAD_LEFT) }
                await("search button") { memory.key == "online:search" }
                scenario.onActivity {
                    assertFalse(state.keyboard)
                    assertNull(it.currentFocus?.onCreateInputConnection(EditorInfo()))
                }
                press(KeyEvent.KEYCODE_DPAD_RIGHT)
                await("browse button") { memory.key == "online:tab:search" }
                press(KeyEvent.KEYCODE_DPAD_LEFT)
                press(KeyEvent.KEYCODE_DPAD_CENTER)
                await("pinyin dialog") { state.keyboard && !it.hasWindowFocus() }
                press(KeyEvent.KEYCODE_BACK)
                await("search focus after one Back") { !state.keyboard && it.hasWindowFocus() && memory.key == "online:search" }
                repeat(5) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
                await("more button") { memory.key == "online:tab:more" }
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                repeat(4) { press(KeyEvent.KEYCODE_DPAD_LEFT) }
                await("first filter") { memory.key == "online:root" }
                repeat(4) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
                await("last filter") { memory.key == "online:source-button" }
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("catalogue poster") { memory.key.startsWith("online:result:") }
                val poster = memory.key
                val id = poster.substringAfterLast(':').toInt()
                press(KeyEvent.KEYCODE_DPAD_DOWN)
                await("next row in the same column") { memory.key == "online:result:${id + state.resultColumns}" }
                press(KeyEvent.KEYCODE_DPAD_UP)
                await("previous poster") { memory.key == poster }
            }
        }
    }
}
