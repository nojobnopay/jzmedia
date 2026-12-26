package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.jzmedia.tv.data.JzApi
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DetailCastInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun restoresOffscreenCastThenPreservesBothAxesWhenReturningFromAnActor() {
        MockWebServer().use { server ->
            val people = (1..12).joinToString { """{"id":$it,"name":"演员$it","role":"actor"}""" }
            // Extras put the cast below the fold. The collection and recommendations
            // allow the list to scroll past it if the target index is one too high.
            val movie = """{"id":1,"title":"远山来信","persons":[$people],
                "extras":[{"id":11,"title":"访谈"},{"id":12,"title":"花絮"}],
                "collections":[{"id":9,"name":"山河"}]}"""
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                    when (request.requestUrl?.encodedPath) {
                        "/api/movies/1" -> movie
                        "/api/movies/1/similar" -> """{"items":[{"id":2,"title":"群岛之间"}]}"""
                        else -> "{}"
                    }
                )
            }
            val device = InstrumentationRegistry.getInstrumentation()
            val api = JzApi(server.url("/").toString())
            val route = TvRoute("movie", 1)
            device.setInTouchMode(false)
            rule.setContent {
                MaterialTheme(typography = TvTypography) {
                    val pages = rememberSaveableStateHolder()
                    var opened by remember { mutableStateOf(false) }
                    BackHandler(enabled = opened) { opened = false }
                    if (!opened) pages.SaveableStateProvider(route.key) {
                        val memory = rememberFocusMemory("cast:tmdb:1")
                        Box(Modifier.size(620.dp, 260.dp)) {
                            DetailScreen(api, route, 0, memory, { next ->
                                assertEquals("actor-works", next.kind)
                                assertEquals("tmdb:9", next.actorKey)
                                memory.leaving = true
                                opened = true
                            }, {}, {})
                        }
                    }
                }
            }
            fun press(code: Int) {
                device.sendKeyDownUpSync(code)
                rule.waitForIdle()
            }
            fun focusedActor(name: String) = (hasContentDescription(name) and isFocused()).let { matcher ->
                rule.waitUntil(5_000) { rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
                rule.waitForIdle()
                rule.onNode(matcher).fetchSemanticsNode().boundsInRoot
            }
            focusedActor("演员1")
            repeat(8) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
            val before = focusedActor("演员9")
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            rule.onNode(hasContentDescription("演员9")).assertDoesNotExist()
            press(KeyEvent.KEYCODE_BACK)
            val after = focusedActor("演员9")
            assertEquals(before.left, after.left, 2f)
            assertEquals(before.top, after.top, 2f)
        }
    }
}
