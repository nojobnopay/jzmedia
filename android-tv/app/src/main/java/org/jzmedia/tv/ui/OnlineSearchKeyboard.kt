package org.jzmedia.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jzmedia.tv.data.OnlinePinyinDictionary
import org.jzmedia.tv.data.TV_SEARCH_KEYS
import org.jzmedia.tv.data.deleteSearchInput
import org.jzmedia.tv.ui.generated.DesignTokens

/** Some TVs briefly focus the first field before the dialog's initial focus request. */
@Composable
internal fun OnlineKeyboardInput(label: String, value: String, onValue: (String) -> Unit,
                                keyboardType: KeyboardType = KeyboardType.Text, inlineLabel: Boolean = false) {
    var editing by remember { mutableStateOf(false) }
    if (!editing) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!inlineLabel) Text(label, style = MaterialTheme.typography.labelLarge, color = Muted)
            TvAction(value.ifBlank { if (inlineLabel) "$label · 使用系统输入法" else "使用系统输入法" },
                { editing = true }, Modifier.fillMaxWidth(),
                icon = "keyboard", fillContent = true, maxLines = 1)
        }
        return
    }
    val field = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var entered by remember { mutableStateOf(false) }
    TvInput(label, value, onValue, Modifier.fillMaxWidth().focusRequester(field).onFocusChanged {
        if (it.isFocused) entered = true
        else if (entered) editing = false
    }, keyboardType = keyboardType)
    LaunchedEffect(Unit) {
        withFrameNanos { }
        if (field.requestFocus()) {
            withFrameNanos { }
            keyboard?.show()
        } else editing = false
    }
}

@Composable
internal fun OnlineSearchKeyboardDialog(query: String, onQuery: (String) -> Unit, onSubmit: () -> Unit, onClose: () -> Unit,
                                        allowEmpty: Boolean = false, title: String = "搜索当前来源", fieldName: String = "片名") {
    val requester = remember { FocusRequester() }
    val keyboardRequester = remember { FocusRequester() }
    val editRequester = remember { FocusRequester() }
    val firstCandidateRequester = remember { FocusRequester() }
    val height = tvDialogMaxHeight(.94f)
    val context = LocalContext.current
    val dictionaryResult by produceState<Result<OnlinePinyinDictionary>?>(null, context) {
        value = withContext(Dispatchers.IO) { runCatching { OnlinePinyinDictionary.load(context) } }
    }
    val dictionary = dictionaryResult?.getOrNull()
    var pinyinMode by remember { mutableStateOf(true) }
    var composition by remember { mutableStateOf("") }
    var page by remember { mutableStateOf(0) }
    var hint by remember { mutableStateOf("") }
    val candidates = remember(dictionary, composition) { dictionary?.candidates(composition).orEmpty() }
    fun cannotLeave(): Boolean {
        if (composition.isEmpty()) return false
        hint = "请先选择候选、保留字母，或清空拼音。"
        return true
    }
    fun appendLiteral(value: String) {
        val next = query + value
        if (onlineSearchInput(next) == next) { onQuery(next); hint = "" } else hint = "${fieldName}最多输入 100 个字符。"
    }
    fun focusEditing() {
        if (!runCatching { keyboardRequester.requestFocus() }.getOrDefault(false))
            runCatching { editRequester.requestFocus() }
    }
    fun type(value: String) {
        if (pinyinMode && value.single().isLetter()) {
            when {
                composition.length >= OnlinePinyinDictionary.MAX_COMPOSITION -> hint = "请先选择候选，再继续输入。"
                query.length + composition.length >= 100 -> hint = "${fieldName}最多输入 100 个字符。"
                else -> { composition += value.lowercase(); page = 0; hint = "" }
            }
        } else if (!cannotLeave()) appendLiteral(value)
    }
    Dialog(onDismissRequest = { if (!cannotLeave()) onClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.imePadding().widthIn(max = 900.dp).fillMaxWidth(.94f).heightIn(max = height)
            .background(Panel, RoundedCornerShape(DesignTokens.DialogRadius))) {
            // Budget for the largest state even before a syllable has any candidates.
            // Only shorten the grid on unusually short displays; retain the normal 6x6 map.
            val density = LocalDensity.current
            val style = MaterialTheme.typography.labelLarge
            val line = with(density) { style.lineHeight.toDp() }
            val glyph = with(density) { style.fontSize.toDp() }
            val compact = maxHeight < 500.dp
            val inset = if (compact) 10.dp else 16.dp
            val gap = if (compact) 4.dp else 6.dp
            val minKey = maxOf(28.dp, line + 4.dp)
            val header = maxOf(DesignTokens.ControlHeight, line + 16.dp)
            val space = maxHeight - inset * 2 - header - 8.dp
            val columns = if (space < (minKey + gap) * 9 && maxWidth >= (glyph + 24.dp) * 9) 9 else 6
            val rows = remember(columns) { TV_SEARCH_KEYS.chunked(columns) }
            val keyHeight = (space / (rows.size + 3) - gap).coerceIn(minKey, maxOf(minKey, 46.dp))
            val room = maxWidth - inset * 2
            val icons = room >= glyph * 23 + 240.dp
            val wordLength = remember(candidates) { candidates.maxOfOrNull { it.text.length } ?: 1 }
            val wordWidth = maxOf(60.dp, glyph * wordLength + 16.dp)
            val pagerWidth = glyph * 12 + 64.dp
            val pageSize = ((room - pagerWidth) / (wordWidth + gap)).toInt().coerceIn(1, 5)
            val pageCount = ((candidates.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            val currentPage = page.coerceIn(0, pageCount - 1)
            val visible = candidates.drop(currentPage * pageSize).take(pageSize)
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(inset),
                verticalArrangement = Arrangement.spacedBy(gap)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1)
                    Box(Modifier.weight(1f)) { OnlineKeyboardInput(fieldName, query, onQuery, inlineLabel = true) }
                }
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(gap)) {
                    KeyboardButton("拼音", keyHeight, Modifier.focusRequester(requester), selected = pinyinMode) {
                        if (!pinyinMode) { pinyinMode = true; hint = "" }
                    }
                    KeyboardButton("英文/数字", keyHeight, selected = !pinyinMode) {
                        if (!cannotLeave()) { pinyinMode = false; hint = "" }
                    }
                    KeyboardButton("退格", keyHeight, Modifier.focusRequester(editRequester), icon = "backspace".takeIf { icons }) {
                        if (composition.isNotEmpty()) { composition = composition.dropLast(1); page = 0 }
                        else onQuery(deleteSearchInput(query))
                        hint = ""
                    }
                    KeyboardButton("全部清空", keyHeight, icon = "trash".takeIf { icons }) {
                        onQuery(""); composition = ""; page = 0; hint = ""
                    }
                    KeyboardButton(if (allowEmpty && query.isBlank() && composition.isEmpty()) "查看目录" else "搜索",
                        keyHeight, icon = "search".takeIf { icons }, enabled = query.isNotBlank() || composition.isNotBlank() || allowEmpty) {
                        if (!cannotLeave()) onSubmit()
                    }
                    KeyboardButton("关闭", keyHeight) { if (!cannotLeave()) onClose() }
                }
                if (pinyinMode || hint.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().height(keyHeight), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(gap)) {
                        val scroll = rememberScrollState()
                        val message = hint.ifBlank {
                            if (composition.isEmpty()) "输入拼音后选择候选词（v 表示 ü）" else "拼音：$composition"
                        }
                        LaunchedEffect(message) { scroll.scrollTo(scroll.maxValue) }
                        Text(message, Modifier.weight(1f).horizontalScroll(scroll), style = style,
                            color = if (composition.isEmpty()) Muted else DesignTokens.TextStrong, maxLines = 1)
                        if (composition.isNotEmpty()) {
                            KeyboardButton("保留字母", keyHeight) {
                                val next = query + composition
                                if (onlineSearchInput(next) == next) { focusEditing(); onQuery(next); composition = ""; page = 0; hint = "" }
                                else hint = "${fieldName}最多输入 100 个字符。"
                            }
                            KeyboardButton("清空拼音", keyHeight) { focusEditing(); composition = ""; page = 0; hint = "" }
                        }
                    }
                }
                if (composition.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().height(keyHeight).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
                        if (visible.isEmpty()) Text(when {
                            dictionaryResult == null -> "正在准备拼音词库…"
                            dictionary == null -> "拼音词库不可用，可保留字母或使用系统输入法。"
                            else -> "没有候选，可退格、保留字母或使用系统输入法。"
                        }, style = style, color = Muted)
                        visible.forEachIndexed { index, candidate -> key("candidate:$index") {
                            KeyboardButton(candidate.text, keyHeight,
                                if (index == 0) Modifier.focusRequester(firstCandidateRequester) else Modifier) {
                                val next = query + candidate.text
                                if (onlineSearchInput(next) == next) {
                                    val remaining = composition.drop(candidate.consumed)
                                    if (dictionary?.candidates(remaining).isNullOrEmpty()) focusEditing()
                                    else if (!runCatching { firstCandidateRequester.requestFocus() }.getOrDefault(false)) focusEditing()
                                    onQuery(next); composition = remaining; page = 0; hint = ""
                                } else hint = "${fieldName}最多输入 100 个字符。"
                            }
                        } }
                        if (pageCount > 1) {
                            KeyboardButton("上一页", keyHeight) { page = (currentPage + pageCount - 1) % pageCount }
                            Text("${currentPage + 1}/$pageCount", style = style, color = Muted)
                            KeyboardButton("下一页", keyHeight) { page = (currentPage + 1) % pageCount }
                        }
                    }
                }
                rows.forEachIndexed { rowIndex, keys ->
                    key("keyboard:$rowIndex") {
                        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                            keys.forEachIndexed { index, value ->
                                val first = rowIndex == 0 && index == 0
                                val modifier = if (first) Modifier.focusRequester(keyboardRequester) else Modifier
                                KeyboardButton(value, keyHeight, modifier.weight(1f).focusProperties {
                                    if (index == 0) left = FocusRequester.Cancel
                                    if (index == keys.lastIndex) right = FocusRequester.Cancel
                                    if (rowIndex == rows.lastIndex) down = FocusRequester.Cancel
                                }, gridKey = true) { type(value) }
                            }
                        }
                    }
                }
            }
        }
        LaunchedEffect(Unit) { withFrameNanos { }; requester.requestFocus() }
    }
}

@Composable
private fun KeyboardButton(text: String, height: Dp, modifier: Modifier = Modifier, selected: Boolean = false,
                           icon: String? = null, enabled: Boolean = true, gridKey: Boolean = false, onClick: () -> Unit) {
    Button(onClick, modifier.height(height).tvSelected(selected), enabled = enabled, shape = tvButtonShape(),
        colors = tvButtonColors(selected, surface = DesignTokens.Surface), scale = tvButtonScale(),
        contentPadding = PaddingValues(horizontal = 6.dp)) {
        if (icon != null) TvIcon(icon, Modifier.padding(end = 6.dp))
        // Only grid keys own a fixed-width cell. Editing actions must leave room for the syllable and their siblings.
        Box(if (gridKey) Modifier.fillMaxWidth() else Modifier, contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}
