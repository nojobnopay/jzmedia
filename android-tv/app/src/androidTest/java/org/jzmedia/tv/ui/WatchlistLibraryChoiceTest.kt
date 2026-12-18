package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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

    @Test fun selectAnEnabledLibraryAndRestoreItsFocusWhenReturningToAllLibraries() {
        MockWebServer().use { server ->
            val api = JzApi(server.url("/").toString())
            val choices = """{"items":[{"id":1,"name":"家庭库","enabled":true},
                {"id":2,"name":"停用库","enabled":false},{"id":3,"name":"儿童库","enabled":true}]}"""
            server.enqueue(MockResponse().setBody(choices))
            server.enqueue(MockResponse().setBody("""{"items":[],"has_more":false}"""))
            server.enqueue(MockResponse().setBody(choices))
            val device = InstrumentationRegistry.getInstrumentation()
            device.setInTouchMode(false)
            rule.setContent {
                val pages = rememberSaveableStateHolder()
                val all = remember { TvRoute("watchlist") }
                var page by remember { mutableStateOf(all) }
                BackHandler(enabled = page != all) { page = all }
                MaterialTheme {
                    pages.SaveableStateProvider(page.key) {
                        val memory = rememberFocusMemory("watchlist:start")
                        WatchlistScreen(api, page.id, page.title, memory,
                            { id, name -> memory.leaving = true; page = TvRoute("watchlist", id, title = name) },
                            { error("Unexpected detail navigation") })
                    }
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
            rule.onNodeWithText("刷新").assertIsFocused()
            assertEquals("/api/media-libraries", server.takeRequest(5, TimeUnit.SECONDS)?.path)
            assertEquals("3", server.takeRequest(5, TimeUnit.SECONDS)?.requestUrl?.queryParameter("media_library"))
            device.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            rule.waitUntil(5_000) { rule.onAllNodesWithText("儿童库").fetchSemanticsNodes().isNotEmpty() }
            rule.onNodeWithText("儿童库").assertIsFocused()
            assertEquals("/api/media-libraries", server.takeRequest(5, TimeUnit.SECONDS)?.path)
        }
    }
}
