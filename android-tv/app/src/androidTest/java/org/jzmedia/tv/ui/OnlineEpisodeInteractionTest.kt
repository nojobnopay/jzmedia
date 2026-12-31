package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.OnlineCacheDetail
import org.jzmedia.tv.data.OnlineCacheEntry
import org.jzmedia.tv.data.OnlineCatalogItem
import org.jzmedia.tv.data.OnlineDetail
import org.jzmedia.tv.data.OnlineEntry
import org.jzmedia.tv.data.OnlineIdentity
import org.jzmedia.tv.data.OnlineItemState
import org.jzmedia.tv.data.OnlineLine
import org.jzmedia.tv.data.OnlineProgress
import org.jzmedia.tv.data.OnlineSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class OnlineEpisodeInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun openingTheLiveCatalogueFocusesResumeWithoutPlaying() {
        val device = InstrumentationRegistry.getInstrumentation()
        device.setInTouchMode(false)
        val api = JzApi("http://127.0.0.1/")
        val source = OnlineSource("src_" + "1".repeat(32), "合成片源", "maccms")
        val item = OnlineCatalogItem("itm_" + "2".repeat(32), source.id, "tv", "测试剧集")
        val line = "ln_" + "3".repeat(32)
        val entries = (1..2).map { number ->
            val id = OnlineIdentity(source.id, item.id, "episode", "ep_" + number.toString().repeat(32), line)
            OnlineEntry("第${number}集", id, "hls", true, "")
        }
        val detail = OnlineDetail(source, item, "简介", "", listOf(OnlineLine(line, "线路", entries)))
        val saved = OnlineProgress(entries.last().identity!!, 30.0, 300.0, true, false, 100.0, 1)
        val record = OnlineItemState(item.id, false, saved, null, true, "", 0, "a".repeat(64))
        val snapshot = OnlineCacheDetail(detail, "1", listOf(OnlineCacheEntry(saved.identity, "ready")))
        val ui = OnlineDetailUiState()
        val memory = FocusMemory("nav:online")
        val page = mutableStateOf("cache")
        var transition: OnlineFocusTicket? = null
        rule.setContent {
            MaterialTheme(typography = TvTypography) {
                if (page.value != "loading") {
                    val cache = snapshot.takeIf { page.value == "cache" }
                    OnlineDetailScreen(api, cache?.playableDetail() ?: detail, record, line, false, false, true, false, "",
                        ui, memory, { transition?.isCurrent(0, memory) != false },
                        onSelectLine = {}, onPlay = { error("联网查看不应起播") },
                        onFavorite = {}, onAutoplayChange = {}, localCache = cache != null, cache = cache,
                        canOpenOnline = cache != null, onOpenOnline = {
                            transition = OnlineFocusTicket(0, memory.key, memory.revision, memory.directionalMoves)
                            page.value = "loading"
                        })
                }
            }
        }
        rule.runOnIdle { ui.focus("detail:online", memory) }
        rule.onNodeWithText("联网查看分集").assertIsFocused()
        device.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
        rule.runOnIdle {
            assertEquals("loading", page.value)
            memory.focused("nav:home")
            page.value = "live"
        }
        rule.onNodeWithText("继续播放 · 第2集").assertIsFocused()
    }

    @Test fun remoteLocatesFailuresAcrossPagesAndCanRetryWithoutStartingPlayback() {
        val device = InstrumentationRegistry.getInstrumentation()
        device.setInTouchMode(false)
        val api = JzApi("http://127.0.0.1/")
        val source = OnlineSource("src_" + "1".repeat(32), "合成片源", "maccms")
        val item = OnlineCatalogItem("itm_" + "2".repeat(32), source.id, "tv", "测试剧集")
        val line = "ln_" + "3".repeat(32)
        val entries = List(152) { index ->
            val id = OnlineIdentity(source.id, item.id, "episode", "ep_" + index.toString(16).padStart(32, '0'), line)
            OnlineEntry("第${index + 1}集", id, "hls", true, "")
        }
        val detail = OnlineDetail(source, item, "", "", listOf(OnlineLine(line, "线路", entries)))
        val tasks = listOf(101, 151).map { n ->
            OnlineCacheEntry(entries[n].identity!!, "failed", taskId = "oc_" + n.toString(16).padStart(32, '0'))
        }
        val snapshot = mutableStateOf(OnlineCacheDetail(detail, "1", tasks, supportsBatchRetry = true))
        val ui = OnlineDetailUiState()
        val memory = FocusMemory("nav:online")
        var attempts = 0
        rule.setContent {
            MaterialTheme(typography = TvTypography) {
                OnlineDetailScreen(api, snapshot.value.playableDetail(), null, line, false, false, true, false, "",
                    ui, memory, null, onSelectLine = {}, onPlay = { error("定位不应起播") },
                    onFavorite = {}, onAutoplayChange = {}, localCache = true, cache = snapshot.value,
                    onRetryFailed = {
                        attempts++
                        snapshot.value = snapshot.value.copy(entries = tasks.map { it.copy(state = "queued") })
                    })
            }
        }
        fun press(action: String) {
            rule.onNodeWithText(action).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            device.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_CENTER)
            rule.waitForIdle()
        }
        press("定位失败 (2)")
        rule.onNodeWithText("第102集").assertIsFocused()
        press("定位失败 (2)")
        rule.onNodeWithText("第152集").assertIsFocused()
        press("重试本剧失败项 (2)")
        rule.onNodeWithText("刷新缓存状态").assertIsFocused()
        rule.onNodeWithText("定位失败 (2)").assertDoesNotExist()
        assertEquals(1, attempts)
    }

    @Test fun remoteJumpProgressAndPlaybackReturnKeepTheSameEpisode() {
        val device = InstrumentationRegistry.getInstrumentation()
        device.setInTouchMode(false)
        val api = JzApi("http://127.0.0.1/")
        val source = OnlineSource("src_" + "1".repeat(32), "合成片源", "maccms")
        val item = OnlineCatalogItem("itm_" + "2".repeat(32), source.id, "tv", "长篇剧集")
        val line = "ln_" + "3".repeat(32)
        val entries = List(2000) { index ->
            val identity = OnlineIdentity(source.id, item.id, "episode", "ep_" + index.toString(16).padStart(32, '0'), line)
            OnlineEntry("第${index + 1}集", identity, "hls", true, "")
        }
        val detail = OnlineDetail(source, item, "", "", listOf(OnlineLine(line, "线路", entries)))
        val first = OnlineCacheEntry(entries.first().identity!!, "ready")
        val last = OnlineCacheEntry(entries.last().identity!!, "downloading", "第2000集", totalBytes = 100)
        val snapshot = mutableStateOf(OnlineCacheDetail(detail, "1", listOf(first, last)))
        val ui = OnlineDetailUiState()
        val memory = FocusMemory("nav:online")
        val playing = mutableStateOf<OnlineEntry?>(null)
        rule.setContent {
            MaterialTheme {
                if (playing.value == null) OnlineDetailScreen(
                    api, snapshot.value.playableDetail(), null, line, autoplay = false, starting = false,
                    playableSource = true, mutationBusy = false, notice = "", ui = ui, focusMemory = memory,
                    allowInitialFocus = null, onSelectLine = {}, onPlay = { playing.value = it },
                    onFavorite = {}, onAutoplayChange = {}, localCache = true, cache = snapshot.value,
                )
            }
        }
        fun click(text: String) { rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick) }
        fun press(code: Int) { device.sendKeyDownUpSync(code); rule.waitForIdle() }
        rule.onNodeWithText("跳至集数").performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        rule.onNodeWithText("1").assertIsFocused()
        press(KeyEvent.KEYCODE_BACK)
        rule.onNodeWithText("跳至集数").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        listOf("1", "9", "9", "9", "跳转").forEach(::click)
        rule.onNodeWithText("第1999集").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        rule.onNodeWithText("第2000集").assertIsFocused()
        rule.runOnIdle { snapshot.value = snapshot.value.copy(entries = listOf(first, last.copy(downloadedBytes = 68))) }
        val context = rule.onNodeWithText("下载中 68%", substring = true).fetchSemanticsNode().boundsInRoot
        assertTrue(context.bottom <= rule.onNodeWithText("第2000集").fetchSemanticsNode().boundsInRoot.top)
        rule.onNodeWithText("第2000集").assertIsFocused()
        rule.runOnIdle {
            snapshot.value = snapshot.value.copy(entries = entries.map { OnlineCacheEntry(it.identity!!, "ready") })
        }
        rule.onNodeWithText("集均已缓存", substring = true).assertExists()
        rule.onNodeWithText("第2000集").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        rule.runOnIdle {
            assertEquals(entries.last().identity, playing.value?.identity)
            playing.value = null
        }
        rule.onNodeWithText("第2000集").assertIsFocused()
    }
}
