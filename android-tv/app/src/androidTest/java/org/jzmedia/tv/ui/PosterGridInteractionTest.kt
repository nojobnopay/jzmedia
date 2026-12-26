package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.jzmedia.tv.data.JzApi

class PosterGridInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val device = InstrumentationRegistry.getInstrumentation()

    private fun press(key: Int) {
        device.sendKeyDownUpSync(key)
        rule.waitForIdle()
    }

    private fun focused(title: String) {
        val matcher = hasText(title) and isFocused()
        rule.waitUntil(5_000) { rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
        rule.waitForIdle()
    }

    private fun launch(server: MockWebServer, actor: Boolean) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.requestUrl?.encodedPath == "/api/persons/7") {
                    // Hard line breaks used to truncate even a short bio without offering the dialog.
                    return MockResponse().setBody("""{"biography":"演员。\n曾在剧院工作。\n也参与影片剪辑。"}""")
                }
                val start = request.requestUrl!!.queryParameter("offset")!!.toInt() + 1
                val items = (start until start + 24).joinToString { id ->
                    val title = if (id == 8) "最后一班穿过山谷的列车" else "作品$id"
                    """{"kind":"movie","id":$id,"title":"$title","year":2025}"""
                }
                return MockResponse().setBody("""{"actor":{"name":"林知远"},"items":[$items],"total":48,"has_more":${start == 1}}""")
            }
        }
        val api = JzApi(server.url("/").toString())
        val route = TvRoute("actor-works", actorKey = "tmdb:7")
        device.setInTouchMode(false)
        rule.setContent {
            val pages = rememberSaveableStateHolder()
            var detail by remember { mutableStateOf(false) }
            BackHandler(enabled = detail) { detail = false }
            if (!detail) pages.SaveableStateProvider("wall") {
                val memory = rememberFocusMemory(if (actor) "work:first" else "card:1")
                val open: (TvRoute) -> Unit = { memory.leaving = true; detail = true }
                // Content viewport of a 960 x 540 dp TV after the navigation and safe area.
                CompositionLocalProvider(LocalDensity provides Density(1f)) {
                    MaterialTheme(typography = TvTypography) {
                        Box(Modifier.size(880.dp, 432.dp).testTag("viewport")) {
                            if (actor) ActorWorksScreen(api, 1, route, memory, open, {})
                            else BrowseScreen(api, "movies", 1, 0, memory, open)
                        }
                    }
                }
            }
        }
        focused("作品1")
    }

    @Test fun wrappedTitleDoesNotMoveTheRowAndBackRestoresThePosterAndPreview() {
        MockWebServer().use { server ->
            launch(server, actor = false)
            val viewport = rule.onNodeWithTag("viewport").fetchSemanticsNode().boundsInRoot
            fun card(title: String) = rule.onNodeWithText(title).fetchSemanticsNode().boundsInRoot
            val fullHeight = card("作品1").height
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            focused("作品7")
            val next = card("作品7")
            assertEquals(fullHeight, next.height, 1f)
            // The previous row still shows art in addition to both lines of text.
            assertTrue(card("作品1").height > fullHeight * .5f)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            val wrapped = "最后一班穿过山谷的列车"
            rule.onNodeWithText(wrapped).assertIsFocused()
            assertEquals(next.top, card(wrapped).top, 2f)
            assertTrue(card(wrapped).bottom < viewport.bottom)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            focused("作品14")
            val saved = card("作品14")
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            rule.onNodeWithTag("viewport").assertDoesNotExist()
            press(KeyEvent.KEYCODE_BACK)
            focused("作品14")
            assertEquals(saved.top, card("作品14").top, 2f)
            press(KeyEvent.KEYCODE_DPAD_UP)
            focused(wrapped)
            assertEquals(next.top, card(wrapped).top, 2f)
        }
    }

    @Test fun actorOpensOnFirstWorkAndCanReachBiographyAndNextPage() {
        MockWebServer().use { server ->
            launch(server, actor = true)
            val first = rule.onNodeWithText("作品1").fetchSemanticsNode().boundsInRoot
            assertTrue(first.height > 230f)
            press(KeyEvent.KEYCODE_DPAD_UP)
            focused("完整简介")
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            rule.onNodeWithText("人物简介").assertExists()
            press(KeyEvent.KEYCODE_BACK)
            focused("完整简介")
            repeat(5) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
            focused("下一页")
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            focused("作品25")
            rule.onNodeWithText("本库 48 部作品 · 第 2 页").assertExists()
        }
    }
}
