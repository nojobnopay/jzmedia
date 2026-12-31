package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.jzmedia.tv.data.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

class OnlineCacheRecoveryInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun completionDoesNotMoveFailureCountFromTheTopRightOfThePoster() {
        val api = JzApi("http://127.0.0.1/")
        val id = OnlineIdentity("src_" + "1".repeat(32), "itm_" + "2".repeat(32),
            "episode", "ep_" + "4".repeat(32), "ln_" + "3".repeat(32))
        val downloading = OnlineCacheEntry(id, "downloading", "第3集", downloadedBytes = 60, totalBytes = 100)
        val item = OnlineCacheItem(id.itemId, id.sourceId, "测试剧集", "合成片源", 1, 3,
            mapOf("failed" to 1, "downloading" to 1), activeEntry = downloading)
        val snapshot = mutableStateOf(item)
        rule.setContent {
            MaterialTheme(typography = TvTypography) {
                OnlineCacheCard(api, snapshot.value, {}, Modifier.width(166.dp))
            }
        }
        fun bounds(text: String) = rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val failure = bounds("1 集失败")
        assertTrue(failure.left > bounds("第3集").left)
        assertTrue(failure.bottom < bounds("60%").top)
        rule.runOnIdle {
            snapshot.value = item.copy(readyCount = 2, activeEntry = null, stateCounts = mapOf("failed" to 1))
        }
        assertEquals(failure, bounds("1 集失败"))
        assertTrue(failure.bottom < bounds("2/3 集").top)
    }

    @Test fun cancelledUnlockDoesNotWriteAndConfirmedRetryRereadsTheServer() {
        val source = OnlineSource("src_" + "1".repeat(32), "测试", "maccms")
        val item = OnlineCatalogItem("itm_" + "2".repeat(32), source.id, "tv", "测试剧集")
        val line = "ln_" + "3".repeat(32)
        val identity = OnlineIdentity(source.id, item.id, "episode", "ep_" + "4".repeat(32), line)
        val id = "oc_" + "5".repeat(32)
        val entry = OnlineEntry("第1集", identity, "hls", true, "")
        val detail = OnlineDetail(source, item, "", "", listOf(OnlineLine(line, "测试线路", listOf(entry))))
        val snapshot = OnlineCacheDetail(detail, "1", listOf(OnlineCacheEntry(identity, "failed", taskId = id)), true)
        val page = OnlineScreenState().apply {
            section = "cache"; sourceId = source.id; lineId = line
            detailSourceId = source.id; detailExternalId = "1"; cacheItemId = item.id
            cacheLibrary = OnlineCacheLibrary(true, emptyList())
            cacheDetail = snapshot; this.detail = snapshot.playableDetail()
        }
        val state = AtomicReference("failed")
        val posts = CopyOnWriteArrayList<String>()
        val visible = mutableStateOf(true)
        val session = ViewingSession(enabled = true, token = "test-only")
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/api/online/catalog/sources" -> MockResponse().setBody(
                        """{"enabled":true,"items":[{"id":"${source.id}","name":"测试","provider":"maccms"}]}""")
                    "/api/online/cache/items/${item.id}/progress" -> MockResponse().setBody(
                        """{"item_id":"${item.id}","entries":[{"id":"$id","identity":${identity.toJson()},"state":"${state.get()}"}]}""")
                    "/api/online/cache/tasks/retry" -> {
                        posts.add(request.body.readUtf8())
                        state.set("queued")
                        MockResponse().setBody("""{"results":[{"id":"$id","retried":true}]}""")
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
            val api = JzApi(server.url("/").toString(), viewing = session)
            val memory = FocusMemory("nav:online")
            var unlocks = 0
            val remote = InstrumentationRegistry.getInstrumentation()
            remote.setInTouchMode(false)
            rule.setContent {
                MaterialTheme(typography = TvTypography) {
                    OnlineScreen(api, memory, state = page, onPlay = { error("不应起播") }, back = {},
                        visible = visible.value, onRequestManagement = { finish ->
                            val grant = ++unlocks == 2
                            if (grant) api.updateViewingMetadata(session.copy(managementUnlocked = true))
                            finish(grant)
                        })
                }
            }
            fun awaitStatus(status: String) {
                rule.waitUntil(12_000) { page.cacheDetail?.entries?.singleOrNull()?.state == status }
            }
            fun press(text: String) {
                rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                remote.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
                rule.waitForIdle()
            }
            press("重试本剧失败项 (1)")
            rule.runOnIdle { assertEquals(1, unlocks); assertEquals(0, posts.size) }
            press("重试本剧失败项 (1)")
            awaitStatus("queued")
            assertEquals(listOf("""{"ids":["$id"]}"""), posts)
            state.set("failed")
            press("刷新缓存状态")
            awaitStatus("failed")
            rule.runOnIdle { visible.value = false }
            rule.runOnIdle { state.set("ready"); visible.value = true }
            awaitStatus("ready")
            assertEquals(1, posts.size)
        }
    }
}
