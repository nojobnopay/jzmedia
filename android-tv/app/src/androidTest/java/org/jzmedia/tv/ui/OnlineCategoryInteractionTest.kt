package org.jzmedia.tv.ui

import android.os.SystemClock
import android.view.Choreographer
import android.view.KeyEvent.KEYCODE_BACK
import android.view.KeyEvent.KEYCODE_DPAD_CENTER as OK
import android.view.KeyEvent.KEYCODE_DPAD_DOWN as DOWN
import android.view.KeyEvent.KEYCODE_DPAD_LEFT as LEFT
import android.view.KeyEvent.KEYCODE_DPAD_RIGHT as RIGHT
import android.view.KeyEvent.KEYCODE_DPAD_UP as UP
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.ViewingSession

/** Native keys cross the dialog window. Count only catalogue reads, independently of health reads. */
class OnlineCategoryInteractionTest {
    private val device = InstrumentationRegistry.getInstrumentation()
    private val memory = FocusMemory("nav:online")
    private val state = OnlineScreenState()
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var scenario: ActivityScenario<ComponentActivity>

    private fun catalogue() = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val source = """{"id":"src_${"1".repeat(32)}","name":"测试","provider":"maccms","capabilities":{"browse":true,"year_filter":true}}"""
            return when (request.path?.substringBefore('?')) {
                "/api/online/catalog/sources" -> MockResponse().setBody("""{"enabled":true,"items":[$source]}""")
                "/api/online/catalog/browse" -> {
                    val category = request.requestUrl?.queryParameter("category_id").orEmpty()
                    requests.add(category)
                    val tail = (1..18).joinToString(",") { """{"id":"c$it","name":"分类$it","parent_id":"doc"}""" }
                    MockResponse().setBody("""{"source":$source,"page":1,"page_count":1,"total":1,
                        "categories":[{"id":"film","name":"电影"},{"id":"drama","name":"剧情片","parent_id":"film"},
                        {"id":"love","name":"爱情片","parent_id":"film"},{"id":"tv","name":"剧集"},
                        {"id":"city","name":"都市剧","parent_id":"tv"},{"id":"crime","name":"悬疑剧","parent_id":"tv"},
                        {"id":"doc","name":"纪录片"},$tail,{"id":"sport","name":"体育"}],
                        "items":[{"external_id":"1","title":"合成影片","year":"2026","kind":"movie","description":""}]}""")
                        .also { if (category == "crime") it.setBodyDelay(750, TimeUnit.MILLISECONDS) }
                }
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
        fail("Expected $label, focus=${memory.key}, requests=$requests, ${state.sourcesError} ${state.searchError}")
    }

    private fun press(vararg codes: Int) {
        for (code in codes) {
            device.sendKeyDownUpSync(code)
            // A column transfer can involve a lazy scroll followed by a focus request.
            val done = CountDownLatch(1)
            scenario.onActivity {
                val clock = Choreographer.getInstance()
                fun frame(left: Int) {
                    if (left == 0) done.countDown() else clock.postFrameCallback { frame(left - 1) }
                }
                frame(4)
            }
            assertTrue(done.await(8, TimeUnit.SECONDS))
            device.waitForIdleSync()
        }
    }

    private fun mounted(test: () -> Unit) {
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
                press(DOWN, LEFT, LEFT, LEFT, LEFT, DOWN, LEFT, LEFT)
                applied("")
                test()
            }
        }
    }

    private fun applied(id: String) = await("category $id") {
        it.hasWindowFocus() && memory.key == "online:root" && state.categoryId == id &&
            !state.searching && state.results != null
    }

    @Test fun previewCancelCommitAndReopenRespectTheAppliedCategoryAndRemoteFocus() = mounted {
        press(OK, DOWN, RIGHT, OK)
        applied("drama")
        press(OK, DOWN, RIGHT, DOWN, LEFT, RIGHT, KEYCODE_BACK)
        applied("drama")
        assertEquals(listOf("", "drama"), requests)
        press(OK, DOWN, RIGHT, DOWN, OK)
        await("selection") { it.hasWindowFocus() && state.categoryId == "crime" }
        press(RIGHT)
        await("year after delayed results") { memory.key == "online:year" && !state.searching }
        press(LEFT, OK, OK, OK)
        applied("crime")
        assertEquals(listOf("", "drama", "crime"), requests)
        press(OK, UP, RIGHT, DOWN, DOWN, OK)
        applied("film")
        press(OK, DOWN, RIGHT, OK)
        applied("crime")
        assertEquals(listOf("", "drama", "crime", "film", "crime"), requests)
    }

    @Test fun offscreenChildFlatCategoryAndResetRemainReachable() = mounted {
        press(OK, DOWN, DOWN, DOWN, OK)
        repeat(17) { press(DOWN) }
        press(OK)
        applied("c18")
        press(OK, RIGHT, UP, OK)
        applied("c17")
        press(OK, DOWN, OK)
        applied("sport")
        press(OK, UP, UP, UP, UP, OK)
        applied("")
        assertEquals(listOf("", "c18", "c17", "sport", ""), requests)
    }
}
