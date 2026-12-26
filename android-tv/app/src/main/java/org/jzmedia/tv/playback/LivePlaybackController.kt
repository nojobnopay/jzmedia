package org.jzmedia.tv.playback

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jzmedia.tv.BuildConfig
import org.jzmedia.tv.data.ApiException
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.LiveApi
import org.jzmedia.tv.data.LiveChannel
import org.jzmedia.tv.data.LiveQuality
import org.jzmedia.tv.data.LiveSession
import org.jzmedia.tv.data.liveErrorMessage

/** Each TV owns its own live session. No file timeline, progress writer or episode state. */
@UnstableApi
internal class LivePlaybackController(context: Context, private val api: JzApi) {
    private val live = LiveApi(api)
    private val http = onlineMediaHttpClient(api)
    private val sessions = OnlineSessionOwner(live::release)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val budget = LiveRetryBudget()
    private var disposed = false
    private var generation = 0
    private var working: Job? = null
    private var refresh: Job? = null
    private var active: LiveSession? = null
    private var listener: Player.Listener? = null
    private var monitor: VideoMonitor? = null
    private val qualityPreference = QualityPreference(context.applicationContext, api, live = true)
    private val initialQuality = qualityPreference.value
    var state by mutableStateOf(LivePlaybackState(quality = LiveQuality.entries.find { it.id == initialQuality } ?: LiveQuality.AUTO))
        private set

    val player = ExoPlayer.Builder(context.applicationContext,
        PlaybackRenderersFactory(context.applicationContext, strictDolbyFromMime = true)).build().apply {
        setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        setHandleAudioBecomingNoisy(true)
        if (BuildConfig.DEBUG) addAnalyticsListener(PlaybackDiagnostics())
    }

    init { reload() }

    fun reload() {
        if (disposed) return
        if (state.channel != null && state.error == null) {
            refreshCatalog(manual = true)
            return
        }
        retire()
        val ticket = generation
        state = LivePlaybackState(quality = state.quality)
        working = scope.launch {
            try {
                val catalog = awaitLiveCatalog(live::catalog, onChecking = { checking ->
                    val pending = checking.summary?.pending ?: 0
                    state = state.copy(checking = true, officialPages = checking.officialPages,
                        message = "服务器正在后台检测 $pending 条直播线路，首个频道可用后将自动播放。")
                })
                if (disposed || generation != ticket) return@launch
                val channel = initialLiveChannel(catalog.channels).takeIf { catalog.enabled }
                if (channel == null) {
                    state = state.copy(loading = false, checking = false, officialPages = catalog.officialPages,
                        error = catalog.emptyMessage())
                } else {
                    state = state.withCatalog(catalog)
                    tune(channel)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (ticket == generation) state = state.copy(loading = false, checking = false, officialPages = emptyList(),
                    error = liveErrorMessage(e, "频道读取失败，请刷新重试。"))
            }
        }
    }

    private fun refreshCatalog(manual: Boolean = false) {
        if (disposed || state.channel == null || state.error != null || state.refreshing || state.favoritePending) return
        if (!manual && (!state.pendingChecks || refresh?.isActive == true)) return
        val ticket = generation
        if (manual) {
            refresh?.cancel()
            state = state.copy(refreshing = true)
        }
        refresh = scope.launch {
            try {
                refreshLiveCatalog(manual, live::catalog, onUpdate = { catalog ->
                    if (catalog.enabled) state = state.withCatalog(catalog)
                    else {
                        retire()
                        state = LivePlaybackState(quality = state.quality, loading = false, error = catalog.emptyMessage())
                    }
                })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (isActive && ticket == generation) state = state.copy(refreshing = false, pendingChecks = false,
                    catalogNote = liveErrorMessage(e, "刷新失败，已保留原频道表，请重试。"))
            }
        }
    }

    fun toggleFavorite(channel: LiveChannel) {
        if (disposed || state.favoritePending || state.refreshing) return
        // A background read started before this write must never undo the user's favorite.
        refresh?.cancel()
        state = state.copy(favoritePending = true, notice = "")
        scope.launch {
            try {
                val favorite = live.favorite(channel.id, !channel.favorite)
                fun updated(row: LiveChannel) = if (row.id == channel.id) row.copy(favorite = favorite) else row
                state = state.copy(channels = state.channels.map(::updated), retained = state.retained?.let(::updated))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { state = state.copy(notice = "收藏更新失败，请重试。") }
            finally {
                state = state.copy(favoritePending = false)
                refreshCatalog()
            }
        }
    }

    fun tune(channel: LiveChannel, quality: LiveQuality = state.quality, line: String? = null) {
        if (disposed) return
        if (quality != state.quality) qualityPreference.value = quality.id
        budget.reset()
        begin(channel, quality, line)
    }

    private fun begin(channel: LiveChannel, quality: LiveQuality, line: String?, retry: LiveRetry? = null) {
        retire(failed = retry != null)
        val ticket = generation
        state = state.copy(selected = channel.id, retained = state.retained?.takeIf { it.id == channel.id },
            line = line, quality = quality, manual = if (retry == LiveRetry.RECONNECT) state.manual else line != null,
            width = 0, height = 0, video = VideoStats(), playing = false, loading = true, error = null, notice = "", refreshing = false,
            message = when (retry) {
                LiveRetry.RECONNECT -> "正在重新连接…"
                LiveRetry.SWITCH -> "正在切换备用线路…"
                else -> "正在连接…"
            })
        working = scope.launch {
            // Cancelling the tune also cancels backoff. Measure startup only after it.
            if (retry == LiveRetry.RECONNECT) delay(700)
            val start = SystemClock.elapsedRealtime()
            val timer = LiveWatchdog(start)
            launch {
                var tick = 0
                while (generation == ticket) {
                    delay(250)
                    if (generation != ticket) break
                    if (++tick % 4 == 0) monitor?.let { state = state.copy(video = it.snapshot(player)) }
                    when (timer.tick(SystemClock.elapsedRealtime(), player.playbackState == Player.STATE_BUFFERING, player.isPlaying)) {
                        LiveWatchdog.Action.PROBE -> {
                            state = state.copy(message = "起播较慢，正在检查线路…")
                            launch { runCatching { live.probe(channel.id) } }
                        }
                        LiveWatchdog.Action.STALL -> active?.let { feedback(it, "stall") }
                        LiveWatchdog.Action.FAIL -> fail("当前线路持续等待，换条线路试试。")
                        LiveWatchdog.Action.STABLE -> budget.reset()
                        null -> Unit
                    }
                }
            }
            val lease = PlaybackSessionLease({ !disposed && generation == ticket }, live::release)
            try {
                val session = lease.create({ live.create(channel.id, quality, line, budget.excluded.toSet()) }) { it.id }
                active = session
                sessions.own(session.id)
                state = state.copy(line = session.line)
                val source = DefaultMediaSourceFactory(liveMediaDataSourceFactory(api, http, session.id))
                    .createMediaSource(MediaItem.Builder().setMediaId(session.id).setUri(api.absoluteUrl(session.media))
                        .setMimeType(MimeTypes.APPLICATION_M3U8).build())
                val params = player.trackSelectionParameters.buildUpon().clearVideoSizeConstraints()
                // Media3's default selector may exceed this limit when no lower variant exists.
                quality.preferredMaxSize?.let { (width, height) -> params.setMaxVideoSize(width, height) }
                player.trackSelectionParameters = params.build()
                monitor = VideoMonitor(session.id).also(player::addAnalyticsListener)
                listener = events(ticket, session, timer, start).also(player::addListener)
                // Media3 chooses the live position from the current sliding playlist.
                player.setMediaSource(source)
                player.prepare()
                player.play()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (generation == ticket) fail(liveErrorMessage(e, "直播连接失败，请重试。"),
                    status = (e as? ApiException)?.status)
            } finally {
                lease.releaseUnlessAdopted(active?.id)
            }
        }
    }

    private fun events(ticket: Int, session: LiveSession, timer: LiveWatchdog, start: Long) = object : Player.Listener {
        private var caughtUp = false
        private fun current() = generation == ticket && !disposed && player.currentMediaItem?.mediaId == session.id

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (current()) state = state.copy(width = videoSize.width, height = videoSize.height)
        }

        override fun onRenderedFirstFrame() {
            if (!current() || timer.firstFrame) return
            val now = SystemClock.elapsedRealtime()
            timer.frame(now)
            val size = player.videoSize
            state = state.copy(loading = false, width = size.width, height = size.height,
                channels = state.channels.map { if (it.id == state.selected) it.copy(lastPlayed = System.currentTimeMillis() / 1000) else it })
            feedback(session, "playing", now - start)
            refreshCatalog()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (current()) state = state.copy(playing = isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!current()) return
            if (playbackState == Player.STATE_ENDED) fail("直播已中断，请重试。")
            else if (timer.firstFrame) state = state.copy(loading = playbackState == Player.STATE_BUFFERING, message = "正在缓冲…")
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!current()) return
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && !caughtUp) {
                caughtUp = true
                player.seekToDefaultPosition()
                player.prepare()
            } else {
                val status = generateSequence<Throwable>(error) { it.cause?.takeIf { cause -> cause !== it } }
                    .take(12).filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
                fail("当前线路播放失败，请重试或更换线路。", status)
            }
        }
    }

    private fun feedback(session: LiveSession, event: String, startup: Long? = null) {
        val height = state.height
        scope.launch { runCatching { live.feedback(session.id, event, height, startup) } }
    }

    private fun fail(message: String, status: Int? = null) {
        val channel = state.channel ?: return
        when (val retry = budget.fail(state.line, channel, status)) {
            LiveRetry.SWITCH -> begin(channel, state.quality, null, retry)
            LiveRetry.RECONNECT -> begin(channel, state.quality, state.line, retry)
            LiveRetry.STOP -> {
                retire(failed = !liveAccessBlocked(status))
                state = state.copy(loading = false, playing = false, error = message)
            }
        }
    }

    private fun retire(failed: Boolean = false) {
        generation++
        working?.cancel()
        working = null
        refresh?.cancel()
        refresh = null
        monitor?.let(player::removeAnalyticsListener)
        monitor = null
        listener?.let(player::removeListener)
        listener = null
        player.stop()
        player.clearMediaItems()
        http.dispatcher.cancelAll()
        val old = active ?: return
        active = null
        if (disposed) return // Final close drains all still-owned sessions.
        val height = state.height
        cleanup.launch {
            if (failed) withTimeoutOrNull(1500) { runCatching { live.feedback(old.id, "failed", height) } }
            sessions.release(old.id)
        }
    }

    fun close() {
        if (disposed) return
        disposed = true
        retire()
        player.release()
        scope.cancel()
        cleanup.launch {
            try { sessions.close() }
            finally { http.connectionPool.evictAll(); cleanup.cancel() }
        }
    }
}
