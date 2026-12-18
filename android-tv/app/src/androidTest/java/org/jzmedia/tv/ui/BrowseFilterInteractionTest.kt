package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Rule
import org.junit.Test
import org.jzmedia.tv.data.JzApi

class BrowseFilterInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun closingMovesToFirstResultOnlyWhenFiltersChanged() {
        MockWebServer().use { server ->
            val facets = """{"genres":[{"value":"剧情","count":1}]}"""
            server.enqueue(MockResponse().setBody("""{"items":[{"id":1,"title":"原始影片"}]}"""))
            repeat(2) { server.enqueue(MockResponse().setBody(facets)) }
            server.enqueue(MockResponse().setBody("""{"items":[{"id":2,"title":"筛选结果"}]}"""))
            val device = InstrumentationRegistry.getInstrumentation()
            val api = JzApi(server.url("/").toString())
            device.setInTouchMode(false)
            rule.setContent {
                MaterialTheme {
                    BrowseScreen(api, "movies", 1, 0, rememberFocusMemory("filter")) {
                        error("Unexpected navigation")
                    }
                }
            }
            fun waitFor(text: String) {
                rule.waitUntil(5_000) { rule.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
            }
            fun press(key: Int) {
                device.sendKeyDownUpSync(key)
                rule.waitForIdle()
            }
            waitFor("原始影片")
            rule.onNodeWithText("筛选").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("剧情 (1)")
            press(KeyEvent.KEYCODE_BACK)
            rule.onNodeWithText("筛选").assertIsFocused()

            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("剧情 (1)")
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            rule.onNodeWithText("剧情 (1)").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("筛选结果")
            press(KeyEvent.KEYCODE_BACK)
            rule.waitUntil(5_000) {
                rule.onAllNodes(hasText("筛选结果") and isFocused()).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }
}
