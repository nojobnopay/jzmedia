package org.jzmedia.tv.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import androidx.tv.material3.MaterialTheme
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.TV_SEARCH_KEYS
import org.jzmedia.tv.data.ViewingSession

class OnlineKeyboardInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val device = InstrumentationRegistry.getInstrumentation()

    private fun mount(compact: Boolean = false) {
        device.setInTouchMode(false)
        rule.setContent {
            val window = LocalWindowInfo.current.containerSize
            val density = if (compact) Density(window.width / 640f, fontScale = 1.3f) else LocalDensity.current
            CompositionLocalProvider(LocalDensity provides density) {
                MaterialTheme {
                    var query by remember { mutableStateOf("") }
                    OnlineSearchKeyboardDialog(query, { query = it }, { error("Unexpected submission") },
                        { error("Unexpected dismissal") }, title = if (compact) "搜索直播频道" else "搜索当前来源",
                        fieldName = if (compact) "频道名称、别名或号码" else "片名")
                }
            }
        }
        rule.onNodeWithText("拼音").assertIsFocused()
        rule.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    private fun press(code: Int) {
        device.sendKeyDownUpSync(code)
        rule.waitForIdle()
    }

    private fun confirm(label: String) {
        rule.onNodeWithText(label).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
    }

    private fun checkVisible(extra: List<String> = emptyList()) {
        // assertIsDisplayed alone also accepts a clipped last row.
        val actions = listOf("拼音", "英文/数字", "退格", "全部清空", "搜索", "关闭")
        assertFullyVisible(TV_SEARCH_KEYS + actions + extra)
    }

    private fun assertFullyVisible(labels: List<String>) {
        for (text in labels) {
            val node = rule.onNodeWithText(text).assertIsDisplayed().fetchSemanticsNode()
            val bounds = node.boundsInRoot
            assertTrue("按键 $text 超出弹窗，$bounds / ${node.size}",
                bounds.height + 1 >= node.size.height && bounds.width + 1 >= node.size.width)
        }
    }

    private fun checkCandidates() {
        for (letter in "SHAN") confirm(letter.toString())
        rule.onNodeWithText("拼音：shan").assertIsDisplayed()
        rule.waitUntil(8000) { rule.onAllNodesWithText("下一页").fetchSemanticsNodes().isNotEmpty() }
        checkVisible(listOf("拼音：shan", "保留字母", "清空拼音", "上一页", "下一页", "珊"))
        confirm("下一页")
        rule.onNodeWithText("珊").assertDoesNotExist()
        confirm("上一页")
        rule.onNodeWithText("珊").assertIsDisplayed()
        confirm("清空拼音")
        rule.onNodeWithText("A").assertIsFocused()
        confirm("英文/数字")
        checkVisible()
        rule.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test fun pinyinCandidatesAndDigitsFitWithoutScrolling() {
        mount()
        checkVisible()
        checkCandidates()
    }

    @Test fun compactLiveKeyboardFitsAtLargeFontScale() {
        mount(compact = true)
        checkCandidates()
    }

    @Test fun compactTitleAndActorSearchKeepAllSixRowsVisible() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"items":[],"total":0}"""))
            val api = JzApi(server.url("/").toString(), viewing = ViewingSession(mode = "private"))
            device.setInTouchMode(false)
            rule.setContent {
                val density = Density(LocalWindowInfo.current.containerSize.width / 854f, fontScale = 1.3f)
                CompositionLocalProvider(LocalDensity provides density) {
                    MaterialTheme {
                        val memory = rememberFocusMemory("key:A")
                        Column(Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 20.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            TvNavigation("search", "全部媒体库", memory) {}
                            SearchScreen(api, 0, "all", memory, {}, {})
                        }
                    }
                }
            }
            rule.onNodeWithText("A").assertIsFocused()
            assertFullyVisible(TV_SEARCH_KEYS)
            confirm("演员")
            rule.onNodeWithText("输入姓名首字母").assertIsDisplayed()
            assertFullyVisible(TV_SEARCH_KEYS)
        }
    }

    @Test fun arrowsReachLastDigitAndOnlyConfirmEnablesSystemInput() {
        mount()
        repeat(6) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        repeat(8) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        rule.onNodeWithText("0").assertIsFocused()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        repeat(8) { press(KeyEvent.KEYCODE_DPAD_UP) }
        rule.onNode(hasSetTextAction()).assertDoesNotExist()
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        rule.onNode(hasSetTextAction()).assertIsFocused()
    }
}
