package org.jzmedia.tv.playback

import android.content.Context
import android.content.ContextWrapper
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.OnlineAlternative
import org.jzmedia.tv.data.OnlineApi
import org.jzmedia.tv.data.OnlineEpisodeDirection
import org.jzmedia.tv.ui.Accent
import org.jzmedia.tv.ui.Muted
import org.jzmedia.tv.ui.TvAction
import org.jzmedia.tv.ui.generated.DesignTokens

/** Native TV controls; online playback never mounts the NAS preview/quality workflow. */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun TvOnlinePlayer(api: JzApi, request: OnlinePlaybackRequest, onClose: () -> Unit,
                   onPlayNext: (OnlinePlaybackRequest) -> Unit = { it.preparedSession?.discard() },
                   onPlayingChanged: (Boolean) -> Unit = {},
                   onController: (OnlinePlaybackController, Boolean) -> Unit = { _, _ -> }) {
    val context = LocalContext.current
    val controller = remember(api, request) { OnlinePlaybackController(context, api, request) }
    val state = controller.state
    val close by rememberUpdatedState(onClose)
    val next by rememberUpdatedState(onPlayNext)
    val playingChanged by rememberUpdatedState(onPlayingChanged)
    val controllerChanged by rememberUpdatedState(onController)
    fun leave() { controller.close(); close() }
    DisposableEffect(controller) {
        controllerChanged(controller, true)
        val lifecycle = context.onlineActivity()?.lifecycle
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) leave() }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            controllerChanged(controller, false); playingChanged(false); controller.close()
        }
    }
    LaunchedEffect(state.playing) { playingChanged(state.playing) }
    fun switchEpisode(episode: OnlineEpisode, allowNetwork: Boolean) {
        controller.consumeEpisode(episode, allowNetwork)?.let { value -> controller.close(); next(value) }
    }
    LaunchedEffect(controller, state.episode) {
        state.episode?.let { switchEpisode(it, allowNetwork = false) }
    }
    val actions = remember(controller) {
        OnlinePlayerActions(controller::toggle, controller::setPlaying, controller::skip, controller::seek,
            controller::retry, controller::selectEpisode, controller::cancelEpisode,
            { switchEpisode(it, allowNetwork = true) },
            controller::setRate, controller::setTrack, ::leave, controller::setQuality)
    }
    key(controller) {
        val online = remember { OnlineApi(api) }
        var directions by remember(state.localCache) {
            mutableStateOf(request.episodeDirections?.takeIf { request.localCache == state.localCache })
        }
        LaunchedEffect(state.localCache, state.firstFrame) {
            if (state.firstFrame && directions == null) {
                directions = try { onlinePlaybackDirections(online, request, state.localCache) }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { emptySet() } // Navigation metadata must not interrupt playback.
            }
        }
        val scope = rememberCoroutineScope()
        val alternatives = remember { OnlineAlternativeSearch(online, scope, request.identity) }
        val comparison = remember { OnlineAlternativeSearch(online, scope, request.identity, quality = true) }
        val canCompare = api.supportsAlternativeTasks && state.networkPlayback && !state.ended &&
            state.episodeLoading == null && state.episode == null && !alternatives.selecting
        val trigger = alternativeTrigger(state, api.supportsAlternativeTasks && comparison.notice == null)
        var lastAuto by remember { mutableStateOf<Long?>(null) }
        LaunchedEffect(trigger, alternatives.selecting) {
            if (trigger == AlternativeTrigger.Inactive && !alternatives.selecting) alternatives.clear()
        }
        LaunchedEffect(trigger) {
            // Error is distinct from recovery: leave a running comparison alive on the error screen.
            if (trigger == AlternativeTrigger.Waiting) {
                delay(5000)
                val now = android.os.SystemClock.elapsedRealtime()
                lastAuto?.let { delay((60_000 - (now - it)).coerceAtLeast(0L)) }
                if (!alternatives.busy && !alternatives.selecting && alternatives.notice == null) {
                    lastAuto = android.os.SystemClock.elapsedRealtime()
                    alternatives.probe()
                }
            }
        }
        val mayRetry = !alternatives.busy && !alternatives.selecting &&
            (trigger == AlternativeTrigger.Error || alternatives.notice != null && trigger == AlternativeTrigger.Waiting)
        OnlinePlayerContent(request, state, actions, alternatives.notice, alternatives.items, alternatives.selecting,
            if (alternatives.selecting) alternatives::cancelSelection else if (mayRetry) alternatives::probe else null, { target ->
                scope.launch { alternatives.choose(target, request) { destination -> next(destination) } }
            }, comparison = if (!canCompare) null else { dismiss ->
                QualityComparison(state.video, comparison, dismiss) { target ->
                    scope.launch { comparison.choose(target, request) { destination -> next(destination) } }
                }
            }, episodeDirections = directions.orEmpty()) {
            TvVideoSurface(controller.player, state.playing)
        }
    }
}

private fun alternativeLabel(candidate: OnlineAlternative): String {
    val speed = candidate.throughputKbps?.let { " · 下载 %.1f Mbps".format(it / 1000.0) }.orEmpty()
    return "切换到 ${candidate.sourceName} · ${candidate.lineLabel}$speed"
}

/** Keeps remote interaction testable without creating a decoder or a network session. */
internal data class OnlinePlayerActions(
    val toggle: () -> Unit,
    val setPlaying: (Boolean) -> Unit,
    val skip: (Double) -> Unit,
    val seek: (Double) -> Unit,
    val retry: () -> Unit,
    val selectEpisode: (OnlineEpisodeDirection) -> Unit,
    val cancelEpisode: () -> Unit,
    val playNetworkEpisode: (OnlineEpisode) -> Unit,
    val setRate: (Float) -> Unit,
    val setTrack: (Int, OnlineTrackOption?) -> Unit,
    val close: () -> Unit,
    val setQuality: (OnlineQuality) -> Unit = {},
)

@Composable
internal fun OnlinePlayerContent(request: OnlinePlaybackRequest, state: OnlinePlaybackState,
                                 actions: OnlinePlayerActions, alternativeNotice: String? = null,
                                 alternatives: List<OnlineAlternative> = emptyList(), selecting: Boolean = false,
                                 retryAlternatives: (() -> Unit)? = null, switchSource: (OnlineAlternative) -> Unit = {},
                                 comparison: @Composable ((() -> Unit) -> Unit)? = null,
                                 episodeDirections: Set<OnlineEpisodeDirection> = request.episodeDirections.orEmpty(),
                                 video: @Composable () -> Unit = {}) {
    var controls by remember { mutableStateOf(true) }
    var menu by remember { mutableStateOf<String?>(null) }
    var interaction by remember { mutableIntStateOf(0) }
    var preview by remember { mutableStateOf<Double?>(null) }
    var seekFocused by remember { mutableStateOf(false) }
    var seekUnit by remember { mutableIntStateOf(10) }
    var seekHold by remember { mutableStateOf<Job?>(null) }
    var lastControl by remember { mutableStateOf("") }
    val uiScope = rememberCoroutineScope()
    val rootFocus = remember { FocusRequester() }
    val actionFocus = remember { FocusRequester() }
    val menuFocus = remember { FocusRequester() }
    val errorFocus = remember { FocusRequester() }
    val actionList = rememberLazyListState()
    val confirmPress = remember { PlaybackConfirmPress() }
    val canSeek = state.seekable && state.duration > 0 && !state.ended
    val networkEpisode = state.episode?.takeIf { it.requiresNetwork }
    val switchingEpisode = state.episodeLoading != null || state.episode != null

    fun controlFocus(name: String): Modifier = Modifier.onFocusChanged { if (it.isFocused) lastControl = name }
    fun togglePlayback() { if (state.ended) actions.retry() else actions.toggle() }
    fun focusedControlRemoved(): Boolean = when (lastControl) {
        "seek", "rewind", "forward" -> !canSeek
        "cancel-episode" -> state.episodeLoading == null
        "network-episode" -> networkEpisode == null
        OnlineEpisodeDirection.Previous.name, OnlineEpisodeDirection.Next.name -> selecting
        "probe" -> retryAlternatives == null
        "compare" -> comparison == null
        else -> lastControl.startsWith("alternative:") && alternatives.none { lastControl == "alternative:" + it.identity }
    }

    fun stopSeekHold() { seekHold?.cancel(); seekHold = null }
    fun moveSeek(direction: Int, repeats: Int) {
        if (state.seekable && state.duration > 0 && !state.ended)
            preview = seekPreviewPosition(preview ?: state.position, state.duration, direction, repeats, seekUnit)
    }
    fun startSeekHold(direction: Int) {
        if (!canSeek || seekHold != null) return
        moveSeek(direction, 0)
        seekHold = uiScope.launch {
            delay(450)
            var repeats = 0
            while (true) { moveSeek(direction, ++repeats); delay(100) }
        }
    }
    fun commitSeek() { stopSeekHold(); preview?.let(actions.seek); preview = null }
    suspend fun focusPrimaryAction(onlyIfRemoved: Boolean = false) {
        actionList.scrollToItem(0)
        withFrameNanos { }
        if (!onlyIfRemoved || focusedControlRemoved()) actionFocus.requestFocus()
    }
    DisposableEffect(Unit) { onDispose { stopSeekHold() } }
    LaunchedEffect(state.error, controls, menu) {
        withFrameNanos { }
        when {
            state.error != null -> errorFocus.requestFocus()
            menu == "compare" -> Unit // The comparison owns its own primary action.
            menu != null -> menuFocus.requestFocus()
            controls -> focusPrimaryAction()
            else -> rootFocus.requestFocus()
        }
    }
    LaunchedEffect(comparison != null) {
        if (comparison == null && menu == "compare") menu = null
    }
    LaunchedEffect(alternativeNotice != null) {
        if (alternativeNotice != null && (state.loading || state.awaitingSeek || !state.firstFrame)) controls = true
    }
    LaunchedEffect(canSeek, state.episodeLoading, networkEpisode, selecting, alternatives.map { it.identity }, retryAlternatives != null, comparison != null, controls, menu, state.error) {
        // Only recover a control that disappeared; background next-episode work must not steal focus.
        if (controls && menu == null && state.error == null && focusedControlRemoved()) {
            withFrameNanos { }
            if (focusedControlRemoved()) focusPrimaryAction(onlyIfRemoved = true)
        }
    }
    LaunchedEffect(state.ended, state.error) {
        if (state.ended || state.error != null) { stopSeekHold(); preview = null; controls = true }
        if (state.error != null) menu = null
    }
    LaunchedEffect(controls, interaction, menu, state.playing, state.ended, state.error, preview, seekFocused, switchingEpisode) {
        if (controls && state.playing && menu == null && !state.ended && state.error == null && preview == null && !seekFocused && !switchingEpisode) {
            delay(6000); controls = false
        }
    }
    BackHandler {
        interaction++
        stopSeekHold()
        when {
            menu != null -> menu = null
            preview != null -> preview = null
            switchingEpisode -> actions.cancelEpisode()
            controls && state.error == null -> controls = false
            else -> actions.close()
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).onPreviewKeyEvent { event ->
        if (confirmPress.consume(event.nativeKeyEvent.keyCode, event.nativeKeyEvent.action == KeyEvent.ACTION_UP))
            return@onPreviewKeyEvent true
        if (event.nativeKeyEvent.action == KeyEvent.ACTION_UP && seekHold != null
            && event.nativeKeyEvent.keyCode in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
            stopSeekHold(); return@onPreviewKeyEvent true
        }
        if (event.nativeKeyEvent.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
        interaction++
        when (event.nativeKeyEvent.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlayback(); controls = true; true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { actions.setPlaying(true); true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { actions.setPlaying(false); controls = true; true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { actions.skip(30.0); true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { actions.skip(-30.0); true }
            else -> if (!controls && menu == null && state.error == null) when (event.nativeKeyEvent.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { startSeekHold(-1); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { startSeekHold(1); true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    confirmPress.handle(event.nativeKeyEvent.keyCode)
                    stopSeekHold()
                    if (preview != null) commitSeek() else { togglePlayback(); controls = true }
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { stopSeekHold(); preview = null; controls = true; true }
                else -> false
            } else false
        }
    }.focusRequester(rootFocus).focusable()) {
        video()
        if ((state.loading || state.awaitingSeek && state.playWhenReady) && state.error == null) Box(Modifier.align(Alignment.Center)
            .background(DesignTokens.SurfaceRaised).padding(24.dp)) { Text(when {
                state.awaitingSeek -> "正在跳转…"
                state.firstFrame -> "正在缓冲…"
                state.localCache -> "正在准备本地缓存…"
                else -> "正在准备在线原片…"
            }) }
        if (preview != null && !controls) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth()
            .background(Color.Black.copy(alpha = .88f)).padding(28.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("跳转至 ${playbackTime(preview!!)} / ${playbackTime(state.duration)}", style = MaterialTheme.typography.headlineSmall)
            Text("短按 ${playbackTime(seekUnit.toDouble())} · 按住加速 · 确定跳转 · 返回取消", color = Muted)
        }
        if (controls && menu == null && state.error == null) Column(Modifier.align(Alignment.BottomCenter)
            .fillMaxWidth().background(Color.Black.copy(alpha = .88f)).padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(request.title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val origin = if (state.localCache) "本地缓存" else "在线原片"
            Text(listOf(origin, state.transport.uppercase(), "由本电视解码", state.video.summary)
                .filter { it.isNotEmpty() }.joinToString(" · "), color = Muted)
            Box(Modifier.fillMaxWidth().height(48.dp).onFocusChanged {
                seekFocused = it.isFocused
                if (it.isFocused) lastControl = "seek"
                else { stopSeekHold(); preview = null }
            }
                .onPreviewKeyEvent { event ->
                    if (event.nativeKeyEvent.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent false
                    when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> { startSeekHold(-1); true }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { startSeekHold(1); true }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            stopSeekHold()
                            if (preview == null) preview = state.position else commitSeek()
                            true
                        }
                        else -> false
                    }
                }.semantics {
                    contentDescription = "在线播放进度"
                    stateDescription = "${playbackTime(preview ?: state.position)} / ${playbackTime(state.duration)}"
                }.border(2.dp, if (seekFocused) Color.White else Color.Transparent, RoundedCornerShape(8.dp))
                .padding(horizontal = 10.dp).focusable(enabled = canSeek),
                contentAlignment = Alignment.Center) {
                val buffered = if (state.duration > 0) (state.buffered / state.duration).toFloat().coerceIn(0f, 1f) else 0f
                val played = if (state.duration > 0) ((preview ?: state.position) / state.duration).toFloat().coerceIn(0f, 1f) else 0f
                Box(Modifier.fillMaxWidth().height(5.dp).background(DesignTokens.Border)) {
                    Box(Modifier.fillMaxWidth(buffered).height(5.dp).background(DesignTokens.TextDim))
                    Box(Modifier.fillMaxWidth(played).height(5.dp).background(Accent))
                }
            }
            Text("${if (preview != null) "跳转至 " else ""}${playbackTime(preview ?: state.position)} / ${playbackTime(state.duration)} · ${state.rate}×")
            if (seekFocused) Text("左右预选 · 确定跳转 · 返回取消 · 步长${playbackTime(seekUnit.toDouble())}", color = Muted)
            state.notice?.let { Text(it, color = Muted, style = MaterialTheme.typography.bodySmall) }
            alternativeNotice?.let { Text(it, color = Muted) }
            if (state.ended) Text("播放结束")
            state.episodeLoading?.let { Text("正在读取${it.label}…") }
            networkEpisode?.let {
                Text("${it.direction.label}尚未完成本地缓存。选择“联网播放${it.direction.label}”后才会请求视频源。", color = Muted)
            }
            LazyRow(state = actionList, contentPadding = PaddingValues(6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                item("play") {
                    // One call site preserves the focused node across pause, resume and replay.
                    TvAction(if (state.ended) "重新播放" else if (state.playWhenReady) "暂停" else "播放",
                        { togglePlayback(); interaction++ },
                        Modifier.focusRequester(actionFocus).then(controlFocus("play")),
                        icon = if (state.ended) "replay" else if (state.playWhenReady) "pause" else "play")
                }
                if (request.identity.kind == "episode") {
                    for (direction in OnlineEpisodeDirection.entries) {
                        if (direction !in episodeDirections) continue
                        item(direction.name) {
                            TvAction(direction.label, { actions.selectEpisode(direction) },
                                controlFocus(direction.name).focusProperties { canFocus = !selecting }, enabled = !selecting,
                                icon = if (direction == OnlineEpisodeDirection.Previous) "previous" else "next")
                        }
                    }
                }
                if (networkEpisode != null) item("network-episode") {
                    TvAction("联网播放${networkEpisode.direction.label}", { actions.playNetworkEpisode(networkEpisode) },
                        controlFocus("network-episode"), icon = "forward")
                }
                item("rewind") { TvAction("后退10秒", { actions.skip(-10.0); interaction++ }, controlFocus("rewind").focusProperties { canFocus = canSeek }, enabled = canSeek, icon = "rewind") }
                item("forward") { TvAction("前进10秒", { actions.skip(10.0); interaction++ }, controlFocus("forward").focusProperties { canFocus = canSeek }, enabled = canSeek, icon = "forward10") }
                item("settings") { TvAction("播放设置", { menu = "settings" }, controlFocus("settings"), icon = "settings") }
                if (comparison != null) item("compare") {
                    TvAction("比较画质", { menu = "compare" }, controlFocus("compare"), icon = "quality")
                }
                if (state.episodeLoading != null) item("cancel-episode") {
                    TvAction(if (state.ended && state.episodeLoading == OnlineEpisodeDirection.Next) "取消连续播放" else "取消切集",
                        actions.cancelEpisode, controlFocus("cancel-episode"))
                }
                item("exit") { TvAction("退出播放", actions.close, controlFocus("exit"), icon = "close") }
                items(alternatives, key = { "alternative:" + it.identity }) { target ->
                    TvAction(alternativeLabel(target), { switchSource(target) }, controlFocus("alternative:" + target.identity), enabled = !selecting && !switchingEpisode)
                }
                if (retryAlternatives != null) item("probe") {
                    TvAction(if (selecting) "取消切换" else "重新探测", retryAlternatives, controlFocus("probe"))
                }
            }
        }
        state.error?.let { error -> Column(Modifier.align(Alignment.Center).widthIn(max = 920.dp)
            .background(DesignTokens.SurfaceRaised).padding(32.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Text(error, style = MaterialTheme.typography.titleLarge)
            alternativeNotice?.let { Text(it, color = Muted) }
            Text("在线不提供服务器转码；可返回选择其他线路。", color = Muted)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(6.dp)) {
                item("retry") { TvAction("重试播放", actions.retry, Modifier.focusRequester(errorFocus), icon = "refresh") }
                items(alternatives, key = { "alternative:" + it.identity }) { target ->
                    TvAction(alternativeLabel(target), { switchSource(target) }, enabled = !selecting)
                }
                if (retryAlternatives != null) item("probe") {
                    TvAction(if (selecting) "取消切换" else if (alternativeNotice == null) "查找备用线路" else "重新探测", retryAlternatives)
                }
                item("back") { TvAction("返回选集", actions.close, icon = "arrow-left") }
            }
        } }
        if (menu == "compare" && state.error == null) {
            Box(Modifier.align(Alignment.CenterEnd)) { comparison?.invoke { menu = null } }
        } else if (menu != null && state.error == null) key(menu) { Column(Modifier.align(Alignment.CenterEnd).fillMaxWidth(.48f)
            .background(DesignTokens.SurfaceRaised).padding(28.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(when (menu) {
                "rate" -> "播放速度"
                "audio" -> "音轨"
                "subtitle" -> "字幕"
                "quality" -> "画质"
                else -> "播放设置"
            }, style = MaterialTheme.typography.headlineSmall)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { TvAction(if (menu == "settings") "返回播放" else "返回播放设置",
                    { menu = if (menu == "settings") null else "settings" },
                    Modifier.fillMaxWidth().focusRequester(menuFocus), icon = "arrow-left", fillContent = true) }
                when (menu) {
                    "settings" -> {
                        item { TvAction("播放速度 · ${state.rate}×", { menu = "rate" }, Modifier.fillMaxWidth(), fillContent = true) }
                        item { TvAction("画质 · ${state.quality.label}", { menu = "quality" }, Modifier.fillMaxWidth(), icon = "quality", fillContent = true) }
                        item { TvAction("音轨", { menu = "audio" }, Modifier.fillMaxWidth(), enabled = state.audios.isNotEmpty(), fillContent = true) }
                        item { TvAction("字幕", { menu = "subtitle" }, Modifier.fillMaxWidth(), enabled = state.subtitles.isNotEmpty(), fillContent = true) }
                        item { Text("跳转步长", color = Muted) }
                        items(listOf(10, 60, 300)) { seconds -> TvAction(playbackTime(seconds.toDouble()),
                            { seekUnit = seconds }, Modifier.fillMaxWidth(), selected = seekUnit == seconds, fillContent = true) }
                        item { Text("音量使用遥控器音量键；音轨、字幕能力由本电视播放器决定。", color = Muted) }
                    }
                    "quality" -> {
                        item {
                            Text(state.video.summary.ifBlank { "等待读取画质信息" }, color = Muted)
                            if (state.video.variants == 1) Text("本片当前只有一档可播，设置将用于多档片源。", color = Muted)
                        }
                        items(OnlineQuality.entries) { quality ->
                            TvAction(quality.label + "\n" + quality.hint, { actions.setQuality(quality); menu = null },
                                Modifier.fillMaxWidth(), selected = state.quality == quality, fillContent = true, maxLines = 4)
                        }
                    }
                    "rate" -> items(PLAYBACK_RATES) { rate -> TvAction("${rate}×", { actions.setRate(rate); menu = null },
                        Modifier.fillMaxWidth(), selected = state.rate == rate, fillContent = true) }
                    "audio" -> items(state.audios) { option -> TvAction(option.label, { actions.setTrack(C.TRACK_TYPE_AUDIO, option); menu = null },
                        Modifier.fillMaxWidth(), selected = option.selected, fillContent = true) }
                    "subtitle" -> {
                        item { TvAction("关闭字幕", { actions.setTrack(C.TRACK_TYPE_TEXT, null); menu = null }, Modifier.fillMaxWidth(),
                            selected = state.subtitles.none { it.selected }, icon = "subtitles", fillContent = true) }
                        items(state.subtitles) { option -> TvAction(option.label, { actions.setTrack(C.TRACK_TYPE_TEXT, option); menu = null },
                            Modifier.fillMaxWidth(), selected = option.selected, fillContent = true) }
                    }
                }
            }
        } }
    }
}

private tailrec fun Context.onlineActivity(): ComponentActivity? = when (this) {
    is ComponentActivity -> this
    is ContextWrapper -> baseContext.onlineActivity()
    else -> null
}
