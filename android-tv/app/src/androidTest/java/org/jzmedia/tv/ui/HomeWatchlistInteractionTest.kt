package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.jzmedia.tv.data.JzApi
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HomeWatchlistInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val device = InstrumentationRegistry.getInstrumentation()
    private val listRequests = AtomicInteger()
    @Volatile private var showSaved = true

    private fun launch(server: MockWebServer, supported: Boolean = true, onlyShow: Boolean = false,
                       longList: Boolean = false, delayedAfterRemoval: String? = null) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.requestUrl?.encodedPath) {
                    "/api/stream/client-info" -> """{"protocol_version":1,"features":{"local_watchlist":$supported}}"""
                    "/api/stream/client-check" -> """{"protocol_version":1}"""
                    "/api/movies" -> """{"items":[{"id":1,"title":"新片甲"},{"id":2,"title":"新片乙"}]}"""
                    "/api/movies/recent-played" -> if (onlyShow) """{"items":[]}""" else
                        """{"items":[{"id":3,"title":"横幅","progress":{"version_id":3,"position":300,"duration":7200,"last_played_at":99}},
                           {"id":4,"title":"待续","progress":{"version_id":4,"position":300,"duration":7200,"last_played_at":98}}]}"""
                    "/api/tv-client/watchlist" -> {
                        listRequests.incrementAndGet()
                        // Movie and show identifiers are only unique within their own kind.
                        fun movies(ids: IntRange) = ids.map { """{"kind":"movie","id":$it,"title":"片单$it"}""" }
                        val pair = listOfNotNull(
                            """{"kind":"movie","id":7,"title":"远山来信"}""".takeUnless { onlyShow },
                            """{"kind":"show","id":7,"title":"群岛之间"}""".takeIf { showSaved },
                        )
                        val cards = if (longList) movies(10..16) + pair + movies(17..19) else pair
                        """{"items":[${cards.joinToString()}],"has_more":false}"""
                    }
                    "/api/movies/7" -> """{"id":7,"title":"远山来信","media_library_id":1}"""
                    "/api/tv/shows/7" -> """{"id":7,"title":"群岛之间","media_library_id":1}"""
                    "/api/tv-client/watchlist/movie/7" -> """{"saved":true}"""
                    "/api/tv-client/watchlist/show/7" -> {
                        if (request.method == "DELETE") showSaved = false
                        """{"saved":$showSaved}"""
                    }
                    else -> """{"items":[]}"""
                }
                val response = MockResponse().setBody(body)
                if (!showSaved && delayedAfterRemoval != null && request.requestUrl?.encodedPath == delayedAfterRemoval) {
                    response.setBodyDelay(300, TimeUnit.MILLISECONDS)
                }
                return response
            }
        }
        val api = JzApi(server.url("/").toString())
        runBlocking { api.checkConnection() }
        device.setInTouchMode(false)
        rule.setContent {
            MaterialTheme {
                val pages = rememberSaveableStateHolder()
                var child by remember { mutableStateOf<TvRoute?>(null) }
                val route = child
                BackHandler(enabled = route != null) { child = null }
                pages.SaveableStateProvider(route?.key ?: "home") {
                    val memory = rememberFocusMemory(when (route?.kind) {
                        null -> "nav:home"
                        "watchlist" -> "watchlist:start"
                        else -> "detail:primary"
                    })
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        TvNavigation("home", "家庭库", memory, showOnline = true) { error("Unexpected channel") }
                        when {
                            route == null -> HomeScreen(api, 1, 0, memory, { memory.leaving = true; child = it },
                                { error("Unexpected playback") }) {}
                            route.kind == "watchlist" -> WatchlistScreen(api, 1, "家庭库", memory,
                                { _, _ -> error("Unexpected library change") }, {})
                            else -> DetailScreen(api, route, 0, memory, {}, {}, { child = null }, mediaLibrary = 1)
                        }
                    }
                }
            }
        }
    }

    private fun press(code: Int) {
        device.sendKeyDownUpSync(code)
        rule.waitForIdle()
    }

    private fun waitFor(text: String, focused: Boolean = false) {
        val matcher = if (focused) hasText(text) and isFocused() else hasText(text)
        rule.waitUntil(8_000) { rule.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun focus(text: String) {
        waitFor(text)
        rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
    }

    @Test fun watchlistBetweenContinueAndNewMoviesRestoresTheCorrectPosterAfterEachDetail() {
        MockWebServer().use { server ->
            launch(server)
            waitFor("我的想看")
            focus("待续")
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            rule.onNodeWithText("远山来信").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("移出想看")
            rule.onNodeWithText("从头开始").assertExists()
            press(KeyEvent.KEYCODE_BACK)
            waitFor("远山来信", focused = true)
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            rule.onNodeWithText("群岛之间").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("选季")
            press(KeyEvent.KEYCODE_BACK)
            waitFor("群岛之间", focused = true)
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            rule.onNodeWithText("新片乙").assertIsFocused()
        }
    }

    @Test fun returningToAScrolledRowPreservesThePosterPosition() {
        MockWebServer().use { server ->
            launch(server, longList = true)
            waitFor("我的想看")
            focus("待续")
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            repeat(7) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
            val poster = rule.onNodeWithText("远山来信")
            val before = poster.assertIsFocused().fetchSemanticsNode().boundsInRoot
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("移出想看")
            press(KeyEvent.KEYCODE_BACK)
            waitFor("远山来信", focused = true)
            rule.waitForIdle()
            val after = poster.fetchSemanticsNode().boundsInRoot
            assertEquals(before.left, after.left, 2f)
            assertEquals(before.top, after.top, 2f)
        }
    }

    @Test fun rightFromTheOnlyPosterReachesViewAllAndBackRestoresTheAction() {
        MockWebServer().use { server ->
            launch(server, onlyShow = true)
            focus("群岛之间")
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            rule.onNodeWithText("查看全部").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("群岛之间", focused = true)
            rule.onNodeWithText("想看").assertExists()
            press(KeyEvent.KEYCODE_BACK)
            waitFor("查看全部", focused = true)
        }
    }

    @Test fun removingTheLastPosterInDetailsHidesTheRailAndRestoresTheBanner() =
        removeLastPoster(null)

    @Test fun emptyWatchlistBeforeMoviesWaitsForTheBanner() = removeLastPoster("/api/movies")

    @Test fun emptyWatchlistAfterMoviesRestoresTheBanner() = removeLastPoster("/api/tv-client/watchlist")

    private fun removeLastPoster(delayedPath: String?) {
        MockWebServer().use { server ->
            launch(server, onlyShow = true, delayedAfterRemoval = delayedPath)
            focus("群岛之间")
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("更多操作", focused = true)
            waitFor("移出想看")
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            rule.onNodeWithText("移出想看").assertIsFocused()
            press(KeyEvent.KEYCODE_DPAD_CENTER)
            waitFor("加入想看")
            press(KeyEvent.KEYCODE_BACK)
            waitFor("查看详情", focused = true)
            rule.onNodeWithText("我的想看").assertDoesNotExist()
            rule.onNodeWithText("查看全部").assertDoesNotExist()
        }
    }

    @Test fun olderServersSkipWatchlistAndCollectionsIsNextToOnline() {
        MockWebServer().use { server ->
            launch(server, supported = false)
            waitFor("横幅")
            focus("合集")
            press(KeyEvent.KEYCODE_DPAD_RIGHT)
            rule.onNodeWithText("在线").assertIsFocused()
            rule.onNodeWithText("想看").assertDoesNotExist()
            rule.onNodeWithText("我的想看").assertDoesNotExist()
            assertEquals(0, listRequests.get())
        }
    }
}
