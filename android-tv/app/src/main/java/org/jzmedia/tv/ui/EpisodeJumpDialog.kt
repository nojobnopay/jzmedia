package org.jzmedia.tv.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import org.jzmedia.tv.ui.generated.DesignTokens

@Composable
internal fun EpisodeJumpDialog(error: String, busy: Boolean = false, onEdit: () -> Unit,
                               onJump: (Int) -> Unit, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    var value by remember { mutableStateOf("") }
    fun edit(input: String) {
        if (busy) return
        value = input.mapNotNull { it.digitToIntOrNull() }.take(8).joinToString("")
        onEdit()
    }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.imePadding().widthIn(max = 520.dp).fillMaxWidth(.9f).heightIn(max = tvDialogMaxHeight(.94f))
            .background(Panel, RoundedCornerShape(DesignTokens.DialogRadius)).verticalScroll(rememberScrollState())
            .padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("跳至集数", style = MaterialTheme.typography.headlineSmall)
            OnlineKeyboardInput("输入集号", value, ::edit, keyboardType = KeyboardType.Number, inlineLabel = true)
            if (error.isNotBlank()) Text(error, color = DesignTokens.Error)
            listOf("12345", "67890").forEach { digits ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    digits.forEach { digit ->
                        TvAction(digit.toString(), { edit(value + digit) },
                            (if (digit == '1') Modifier.focusRequester(first) else Modifier).weight(1f), centerLabel = true)
                    }
                }
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TvAction(if (busy) "定位中…" else "跳转", {
                    if (!busy) value.toIntOrNull()?.let(onJump)
                }, primary = true, enabled = !busy && value.isNotBlank())
                TvAction("退格", { edit(value.dropLast(1)) }, icon = "backspace")
                TvAction("清空", { edit("") })
                TvAction("取消", onClose)
            }
        }
        LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
    }
}
