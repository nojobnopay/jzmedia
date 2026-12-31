package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.jzmedia.tv.data.JzApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class LocalEpisodeInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun cancelSeasonMarkAndLocateMergedEpisodeOnAnotherPage() {
        MockWebServer().use { server ->
            val writes = AtomicInteger()
            val index = (1..51).joinToString { "[$it,$it,${if (it == 51) 52 else it}]" }
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "GET") writes.incrementAndGet()
                    val offset = request.requestUrl?.queryParameter("offset")?.toInt() ?: 0
                    val files = (offset + 1..minOf(51, offset + 50)).joinToString {
                        val progress = if (it <= 2) ""","progress":{"position":80,"duration":400}""" else ""
                        """{"id":$it,"episode":$it,"season":1,"episode_end":${if (it == 51) 52 else it}$progress}"""
                    }
                    return MockResponse().setBody("""{"season":1,"show_title":"合成剧集","episode_count":51,
                        "total":51,"distinct_count":52,"last_played_episode_id":1,"has_more":${offset == 0},
                        "episodes":[$files],"episode_index":[$index]}""")
                }
            }
            val device = InstrumentationRegistry.getInstrumentation()
            device.setInTouchMode(false)
            val api = JzApi(server.url("/").toString())
            val route = TvRoute("season", 1, 1)
            rule.setContent {
                MaterialTheme(typography = TvTypography) {
                    DetailScreen(api, route, 0, rememberFocusMemory("more"), { error("不应打开详情") },
                        { error("不应起播") }, {})
                }
            }
            fun waitFor(text: String, focused: Boolean = false) {
                rule.waitUntil(10_000) {
                    val query = if (focused) hasText(text) and isFocused() else hasText(text)
                    rule.onAllNodes(query).fetchSemanticsNodes().isNotEmpty()
                }
            }
            fun press(text: String) {
                waitFor(text)
                rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                device.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                rule.waitForIdle()
            }
            press("更多操作")
            press("标记本季全部版本已看")
            waitFor("取消", focused = true)
            device.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            rule.waitForIdle()
            assertEquals(0, writes.get())
            press("跳至集数")
            listOf("5", "2", "跳转").forEach { rule.onNodeWithText(it).performSemanticsAction(SemanticsActions.OnClick) }
            waitFor("51–52", focused = true)
            press("定位上次观看")
            waitFor("01", focused = true)
            rule.onNodeWithText("01").assertIsSelected()
            device.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_RIGHT)
            waitFor("02", focused = true)
            rule.onNodeWithText("02").assertIsNotSelected()
            rule.onNodeWithText("01").assertIsSelected()
            val context = rule.onNodeWithText("S01 · E02", substring = true).fetchSemanticsNode().boundsInRoot
            assertTrue(context.bottom <= rule.onNodeWithText("02").fetchSemanticsNode().boundsInRoot.top)
            assertEquals(0, writes.get())
        }
    }
}
