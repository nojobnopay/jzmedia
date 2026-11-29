package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.jzmedia.tv.data.JzApi
import java.util.concurrent.TimeUnit

class WatchlistLibraryChoiceTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun selectAnEnabledLibraryWithTheRemoteWhenBrowsingAllLibraries() {
        MockWebServer().use { server ->
            val api = JzApi(server.url("/").toString())
            server.enqueue(MockResponse().setBody("""{"items":[{"id":1,"name":"家庭库","enabled":true},
                {"id":2,"name":"停用库","enabled":false},{"id":3,"name":"儿童库","enabled":true}]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[],"has_more":false}"""))
            val device = InstrumentationRegistry.getInstrumentation()
            device.setInTouchMode(false)
            rule.setContent {
                var library by remember { mutableLongStateOf(0L) }
                MaterialTheme {
                    WatchlistScreen(api, library, "", rememberFocusMemory("watchlist-library:1"),
                        { id, _ -> library = id }, { error("Unexpected detail navigation") })
                }
            }
            rule.waitUntil(5_000) { rule.onAllNodesWithText("家庭库").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("家庭库").assertIsFocused()
            rule.onNodeWithText("停用库").assertDoesNotExist()
            rule.onNodeWithText("全部媒体库").assertDoesNotExist()
            device.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN)
            rule.onNodeWithText("儿童库").assertIsFocused()
            device.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            rule.waitUntil(5_000) {
                rule.onAllNodesWithText("在本地电影或剧集详情选择「加入想看」。").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("/api/media-libraries", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertEquals("3", server.takeRequest(5, TimeUnit.SECONDS)?.requestUrl?.queryParameter("media_library"))
        }
    }
}
