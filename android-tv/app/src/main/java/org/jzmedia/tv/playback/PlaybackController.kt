package org.jzmedia.tv.playback

import android.content.Context
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.Timeline
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.jzmedia.tv.BuildConfig
import org.jzmedia.tv.data.JzApi
import java.io.IOException
import java.util.concurrent.TimeUnit

@UnstableApi
class PlaybackController(context: Context, private val api: JzApi, val request: PlaybackRequest) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val writes = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val progress = LocalPlaybackProgress()
    private val preferences = appContext.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private val intent = PlaybackIntent()
    private var selectionNotice: String? = null
    private var playbackNotice: String? = null
    private var subtitleNotice: String? = null
    private val delayKey = "delay.${api.baseUrl}.${request.kind}.${request.id}"
    var state by mutableStateOf(PlaybackState(
        subtitleDelay = preferences.getFloat(delayKey, 0f).toDouble(),
        subtitleSize = preferences.getInt("subtitleSize", 1).coerceIn(0, 2),
        autoNext = request.remoteSessionId == null && preferences.getBoolean("autoNext", true),
        rate = request.continuation?.rate?.takeIf { it in PLAYBACK_RATES } ?: 1f,
    ))
        private set
    private var media = JSONObject()
    private var capabilities = JSONObject()
    private var sessionId: String? = null
    private var mediaStart = 0.0
    private var complete = false
    private var generation = 0
    private var subtitleGeneration = 0
    private var disposed = false
    private var ready = false
    private var reload: Job? = null
    private var subtitleJob: Job? = null
    private var timeline = SubtitleTimeline(emptyList())
    private var subtitleMode = "none"
    private var burnPgs = false
    internal var pgsOverlay by mutableStateOf<PgsOverlay?>(null)
        private set
    var assRenderer by mutableStateOf<AssSubtitleRenderer?>(null)
        private set
    private var segmentType = "fmp4"
    private var validPosition: Double? = null
    private var markedWatched = false
    private var initialized = false
    private var initialization: Job? = null
    private var watchedJob: Job? = null
    private var initialHlsSeek: Pair<String, Long>? = null

    private val http = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(35, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val url = chain.request().url.toString()
            val headers = api.authHeadersFor(url)
            // absoluteUrl validates the origin; no server playlist can send credentials elsewhere.
            try { api.absoluteUrl(url) }
            catch (error: IllegalArgumentException) { throw IOException("播放地址不属于当前服务器", error) }
            val builder = chain.request().newBuilder()
            headers.forEach { (name, value) -> builder.header(name, value) }
            val response = chain.proceed(builder.build())
            if (response.isRedirect) {
                response.close()
                throw IOException("播放地址发生重定向，请检查服务器地址")
            }
            response
        }.build()

    private val diagnostics = if (BuildConfig.DEBUG) PlaybackDiagnostics() else null

    val player: ExoPlayer = ExoPlayer.Builder(appContext, PlaybackRenderersFactory(appContext) {
        DolbyVisionCapabilities.isP5Source(media)
    })
        .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(http)))
        .setSeekBackIncrementMs(30_000)
        .setSeekForwardIncrementMs(30_000)
        .build().apply {
            diagnostics?.let(::addAnalyticsListener)
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            setHandleAudioBecomingNoisy(true)
            trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (!disposed && videoSize.width > 0 && videoSize.height > 0) {
                        state = state.copy(videoAspectRatio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height)
                    }
                }

                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    val pending = initialHlsSeek ?: return
                    if (disposed || timeline.isEmpty || player.currentMediaItem?.mediaId != pending.first) return
                    val window = timeline.getWindow(player.currentMediaItemIndex, Timeline.Window())
                    if (window.isPlaceholder) return
                    // Media3's MaskingMediaSource treats an initial zero as the live default.
                    // Growing server HLS is a movie: seek only after the real timeline exists,
                    // and keep playback paused until this explicit source-relative seek.
                    initialHlsSeek = null
                    player.seekTo(pending.second)
                    intent.prepared()
                    player.playWhenReady = intent.playerShouldPlay
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (disposed || state.error != null) return
                    if (playbackState == Player.STATE_READY) ready = true
                    val ended = playbackState == Player.STATE_ENDED
                    state = state.copy(loading = playbackState == Player.STATE_BUFFERING || (!ready && playbackState != Player.STATE_ENDED), ended = ended)
                    if (playbackState == Player.STATE_READY && subtitleMode == "native_image" && !applyNativeSubtitleTrack()) unavailableNativeSubtitle()
                    if (ended) {
                        updatePosition()
                        queueSave()
                        markWatched()
                    }
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (!disposed) state = state.copy(playing = isPlaying)
                }

                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!disposed && state.error == null) {
                        intent.observePlayer(playWhenReady)
                        state = state.copy(playWhenReady = intent.wantsPlay)
                    }
                }

                override fun onTracksChanged(tracks: Tracks) {
                    if (!disposed && subtitleMode == "native_image" && tracks.groups.any { it.type == C.TRACK_TYPE_TEXT }) {
                        if (!applyNativeSubtitleTrack() && ready) unavailableNativeSubtitle()
                    }
                    if (!disposed && !tracks.isEmpty && state.error == null && DolbyVisionCapabilities.isP5Source(media)) {
                        val videoGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
                        val hasSelectedVideo = videoGroups.any { group ->
                            (0 until group.length).any { group.isTrackSelected(it) }
                        }
                        val invalidDolbyTrack = videoGroups.any { group ->
                            (0 until group.length).any { index ->
                                val format = group.getTrackFormat(index)
                                group.isTrackSelected(index) && (!group.isTrackSupported(index) ||
                                    !isDolbyVisionP5Format(format.sampleMimeType, format.codecs))
                            }
                        }
                        if (!hasSelectedVideo || invalidDolbyTrack) {
                            // An extractor that only identifies HEVC would display P5 with wrong colours.
                            stopDolbyVisionPlayback("播放器无法原生处理该片源的杜比格式，请选择兼容版本。")
                            return
                        }
                    }
                    if (!disposed && state.error == null && !tracks.isEmpty && state.audios.isNotEmpty() && !applyAudioTrack()) {
                        val current = generation
                        scope.launch {
                            if (!disposed && state.error == null && current == generation) recoverAudioMapping()
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (!disposed) {
                        if (DolbyVisionCapabilities.isP5Source(media)) {
                            stopDolbyVisionPlayback("该片源的杜比原生播放失败，请重试或选择兼容版本（${error.errorCodeName}）")
                        } else state = state.copy(loading = false, playing = false,
                            error = "播放失败（${error.errorCodeName}），可重试或选择兼容播放")
                    }
                    Log.w("JzPlayback", "Playback error code=${error.errorCode}")
                }
            })
        }
    private val mediaSession = MediaSession.Builder(appContext, player).build()
    private val exit = PlaybackExit(scope, writes,
        releaseLocal = {
            clearSubtitle()
            initialHlsSeek = null
            generation++
            subtitleGeneration++
            sessionId = null
            player.pause()
            mediaSession.release()
            player.release()
        },
        save = ::save,
        releaseSession = { deleteSession(it) },
        awaitPendingWrites = { watchedJob?.join() },
        releaseNetwork = { http.dispatcher.cancelAll(); http.connectionPool.evictAll() },
        onFailure = { Log.w("JzPlayback", "Playback exit cleanup failed") },
    )

    init {
        initialize()
        scope.launch {
            var tick = 0
            while (true) {
                delay(200)
                if (!disposed) {
                    updatePosition()
                    if (++tick % 50 == 0) {
                        queueSave()
                        if (ready && shouldMarkWatched(state.position, state.duration)) markWatched()
                    }
                    if (tick % 25 == 0) diagnostics?.snapshot(player)
                    if (tick % 100 == 0) {
                        val sid = sessionId
                        if (sid != null) launch {
                            try { api.post("/api/stream/sessions/$sid/ping", JSONObject()) }
                            catch (error: CancellationException) { throw error }
                            catch (error: Exception) {
                                if (sessionId == sid && !disposed) state = state.copy(notice = "播放会话保活失败，可重试播放")
                                Log.w("JzPlayback", "Session heartbeat failed")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun initialize(compatible: Boolean = false) {
        initialization?.cancel()
        state = state.copy(loading = true, error = null)
        initialization = scope.launch {
            try {
                media = api.getPlayback("/api/stream/${request.id}/media?kind=${request.kind}")
                ensureActive()
                capabilities = withContext(Dispatchers.Default) { NativeCapabilities.detect(appContext, media) }
                val audios = media.optJSONArray("audio") ?: JSONArray()
                val subs = media.optJSONArray("subs") ?: JSONArray()
                val audio = (0 until audios.length()).firstOrNull { audios.optJSONObject(it)?.optInt("default") == 1 } ?: 0
                val audioTracks = trackList(audios)
                val subtitleTracks = trackList(subs)
                val sub = subtitleTracks.indices.firstOrNull {
                    val track = subtitleTracks[it]
                    subs.optJSONObject(it)?.optInt("default") == 1 && (!track.image || request.localPgs(track))
                }
                val selection = handoffTrackSelection(request, audioTracks.size, subtitleTracks.size,
                    continuationSelection(audioTracks, subtitleTracks, audio, sub, request.continuation))
                selectionNotice = selection.notice
                state = state.copy(duration = media.optDouble("duration", 0.0).finiteOrZero(), audio = selection.audio,
                    subtitle = selection.subtitle, audios = audioTracks, subtitles = subtitleTracks,
                    videoAspectRatio = if (media.optInt("height") > 0) media.optInt("width").toFloat() / media.optInt("height") else 0f)
                val explicitStart = explicitPlaybackStart(request, state.duration)
                val saved = if (explicitStart != null) JSONObject() else if (request.resume) api.get(progressPath()) else {
                    api.delete(progressPath())
                    JSONObject()
                }
                ensureActive()
                val position = saved.optDouble("position", 0.0).finiteOrZero().coerceAtLeast(0.0)
                val start = explicitStart ?: resumePosition(position, state.duration)
                initialized = true
                if (compatible) useCompatibleCapabilities()
                open(start)
                if (request.kind == "episode" && request.remoteSessionId == null) fetchNext()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!disposed) state = state.copy(loading = false, error = error.message ?: "无法获取播放信息")
            }
        }
    }

    private fun progressPath() = "/api/stream/progress?version_id=${request.id}&kind=${request.kind}"

    private fun stopDolbyVisionPlayback(message: String) {
        generation++
        reload?.cancel()
        initialHlsSeek = null
        ready = false
        state = state.copy(loading = false, playing = false, error = message)
        val sid = sessionId
        sessionId = null
        closeSession(sid)
        clearSubtitle()
        player.stop()
    }

    private fun trackList(items: JSONArray): List<MediaTrack> = (0 until items.length()).map { i ->
        val item = items.optJSONObject(i) ?: JSONObject()
        val title = listOf(item.optString("lang"), item.optString("title"), item.optString("codec"))
            .filter { it.isNotBlank() && it != "null" && it != "und" }.distinct().joinToString(" · ")
        MediaTrack(i, "${i + 1}. ${title.ifEmpty { "未标注" }}", item.optInt("image") == 1, item.optInt("ff_index", -1),
            language = item.optString("lang").takeUnless { it == "null" }.orEmpty(),
            title = item.optString("title").takeUnless { it == "null" }.orEmpty(),
            codec = item.optString("codec").takeUnless { it == "null" }.orEmpty(),
            channels = item.optInt("channels"), forced = item.optInt("forced") == 1)
    }

    private fun remoteImageSubtitle(): Boolean = request.remoteSessionId != null &&
        state.subtitles.getOrNull(state.subtitle ?: -1)?.image == true

    private fun body(start: Double) = JSONObject().put("client", "android_tv").put("kind", request.kind)
        .put("caps", capabilities).put("quality", state.quality).put("audio", state.audio)
        .put("sub", serverSubtitleSelection(request, state.subtitles, state.subtitle, burnPgs) ?: JSONObject.NULL).put("start", start)

    private fun open(start: Double) {
        if (disposed) return
        val current = ++generation
        reload?.cancel()
        clearSubtitle()
        initialHlsSeek = null
        intent.beginPreparation()
        player.pause()
        player.stop()
        ready = false
        state = state.copy(loading = true, error = null, ended = false, playing = false, position = start, subtitleText = "")
        val oldSession = sessionId
        sessionId = null
        closeSession(oldSession)
        reload = scope.launch {
            val lease = PlaybackSessionLease({ !disposed && current == generation }, ::deleteSession)
            try {
                val decision = api.postPlayback("/api/stream/${request.id}/decide", body(start))
                ensureActive()
                if (disposed || current != generation) return@launch
                dolbyVisionPlaybackError(media, capabilities, decision)?.let { throw IOException(it) }
                val method = decision.optString("method")
                if (method == "blocked") throw IOException("这台电视暂不支持该片源，请选择兼容播放或其他版本")
                val plan = decision.optJSONObject("plan") ?: JSONObject()
                segmentType = plan.optString("seg", "fmp4")
                subtitleMode = decision.optString("subtitle_mode", "none")
                if (request.remoteSessionId != null && subtitleMode == "burn") throw IOException("电视投屏不启用字幕烧录，请关闭字幕或选择其他字幕")
                val unsupportedImageSubtitle = remoteImageSubtitle() && method != "direct"
                if (remoteImageSubtitle()) {
                    if (method == "direct") subtitleMode = "native_image"
                    else { subtitleMode = "none"; state = state.copy(subtitle = null) }
                }
                val url: String
                val initial: Double
                if (method == "direct") {
                    url = api.absoluteUrl(decision.getString("direct_url"))
                    mediaStart = 0.0
                    initial = start
                    complete = true
                } else {
                    val session = lease.create(
                        { api.postPlayback("/api/stream/${request.id}/sessions", body(start)) },
                        { it.getString("session_id") },
                    )
                    url = api.absoluteUrl(session.getString("playlist_url"))
                    mediaStart = session.optDouble("media_start", 0.0).finiteOrZero()
                    initial = session.optDouble("initial_time", 0.0).finiteOrZero()
                    complete = session.optBoolean("complete")
                    sessionId = lease.sessionId
                }
                val itemId = "${request.kind}:${request.id}:$current"
                val item = MediaItem.Builder().setUri(url).setMediaId(itemId)
                if (method != "direct") item.setMimeType(MimeTypes.APPLICATION_M3U8)
                val size = if (plan.optInt("height") > 0) "${plan.optInt("height")}p" else "${media.optInt("height")}p"
                playbackNotice = listOfNotNull(selectionNotice, reasons(decision.optJSONArray("reasons"))).joinToString("；").ifEmpty { null }
                state = state.copy(method = method, output = "$size · ${if (method == "direct" || plan.optBoolean("vcopy")) "原视频" else "视频转码"}",
                    notice = playbackNotice)
                val initialMs = (initial * 1000).toLong()
                if (validPosition == null) progress.startAt(sourcePosition(initialMs, mediaStart, state.duration))
                initialHlsSeek = if (method == "direct") null else itemId to initialMs
                if (method == "direct") intent.prepared()
                player.playWhenReady = intent.playerShouldPlay
                player.setMediaItem(item.build(), initialMs)
                player.setPlaybackSpeed(state.rate)
                player.prepare()
                loadSubtitle(subtitleMode)
                if (unsupportedImageSubtitle) unavailableNativeSubtitle()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (!disposed && current == generation) state = state.copy(loading = false, error = error.message ?: "无法开始播放")
            } finally {
                lease.releaseUnlessAdopted(sessionId)
            }
        }
    }

    private fun reasons(values: JSONArray?): String? {
        val reasons = (0 until (values?.length() ?: 0)).map { values!!.optString(it) }
        return when {
            "hdr_no_tonemap" in reasons || "dovi_no_base_tonemap" in reasons -> "此片需要 HDR 色彩转换，当前服务器可能无法准确还原色彩。可返回选择 SDR 版本。"
            subtitleMode == "burn" -> "图片字幕由服务器烧录，切换字幕会重新准备播放"
            else -> null
        }
    }

    private fun updatePosition() {
        if (!ready || disposed) return
        val position = sourcePosition(player.currentPosition, mediaStart, state.duration)
        validPosition = position
        val duration = state.duration.takeIf { it > 0 } ?: player.duration.takeIf { it > 0 }?.let { mediaStart + it / 1000.0 } ?: 0.0
        state = state.copy(position = position, duration = duration,
            buffered = sourcePosition(player.bufferedPosition, mediaStart, duration),
            subtitleText = timeline.textAt(position + state.subtitleDelay))
    }

    fun toggle() {
        if (state.ended) { setPlaying(true); seek(0.0); return }
        setPlaying(!intent.wantsPlay)
    }

    fun setPlaying(play: Boolean) {
        if (disposed) return
        intent.request(play)
        state = state.copy(playWhenReady = play)
        player.playWhenReady = intent.playerShouldPlay
        if (!play) { updatePosition(); queueSave() }
    }

    fun seek(target: Double) {
        if (disposed || !target.isFinite()) return
        val value = if (state.duration > 0) target.coerceIn(0.0, (state.duration - 0.1).coerceAtLeast(0.0)) else target.coerceAtLeast(0.0)
        validPosition = value
        val relative = value - mediaStart
        state = state.copy(position = value, ended = false)
        if (ready && relative >= 0 && player.isCurrentMediaItemSeekable &&
            ((complete && player.duration > 0 && relative * 1000 < player.duration) || relative * 1000 <= player.bufferedPosition)) {
            player.seekTo((relative * 1000).toLong())
            player.playWhenReady = intent.playerShouldPlay
        } else open(value)
    }

    fun skip(seconds: Double) { seek(state.position + seconds) }

    fun retry(compatible: Boolean = false) {
        if (!initialized) { initialize(compatible); return }
        if (compatible) useCompatibleCapabilities()
        open(validPosition ?: state.position)
    }

    private fun useCompatibleCapabilities() {
        capabilities = compatibleCapabilities(capabilities, media)
        state = state.copy(quality = "720p")
    }

    fun setQuality(value: String) {
        if (value == state.quality) return
        state = state.copy(quality = value)
        open(state.position)
    }

    fun setRate(value: Float) {
        if (value !in PLAYBACK_RATES) return
        state = state.copy(rate = value)
        player.setPlaybackSpeed(value)
    }

    fun setAudio(index: Int) {
        if (index !in state.audios.indices || index == state.audio) return
        state = state.copy(audio = index)
        if (!ready || (state.method != "direct" && segmentType == "ts")) open(state.position)
        else if (!applyAudioTrack()) recoverAudioMapping()
    }

    private fun applyAudioTrack(): Boolean {
        val groups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        val candidates = groups.flatMap { group -> (0 until group.length).map { group to it } }
        val selected = audioCandidateIndex(candidates.map { (group, i) ->
            val format = group.getTrackFormat(i)
            AudioCandidate(format.id, format.label, group.isTrackSupported(i))
        }, state.audio, state.audios.size, direct = state.method == "direct", singleAudio = state.method != "direct" && segmentType == "ts") ?: return false
        val (group, index) = candidates[selected]
        if (!group.isTrackSelected(index)) player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
        return true
    }

    private fun recoverAudioMapping() {
        if (state.method == "direct") {
            // A missing/unsupported native track must not silently select another language.
            capabilities.put("containers", JSONObject()).put("audio_track_selection", false)
            val track = media.optJSONArray("audio")?.optJSONObject(state.audio)
            val probes = capabilities.optJSONObject("probes") ?: JSONObject()
            val formats = track?.optJSONArray("caps") ?: JSONArray()
            for (i in 0 until formats.length()) probes.put(formats.getString(i), false)
            capabilities.put("probes", probes)
            open(state.position)
        } else {
            state = state.copy(loading = false, error = "无法选择该音轨，请返回选择其他版本或重试")
            player.pause()
        }
    }

    fun setSubtitle(index: Int?, burn: Boolean = false) {
        if (index != null && index !in state.subtitles.indices) return
        val track = index?.let { state.subtitles[it] }
        if (burn && (!state.canBurnPgs || index != state.subtitle || !request.localPgs(track))) return
        val wasBurn = subtitleMode == "burn"
        burnPgs = burn
        state = state.copy(subtitle = index, subtitleText = "")
        if (!ready || wasBurn || burn || (track?.image == true && !request.localPgs(track))) open(state.position)
        else loadSubtitle()
    }

    private fun clearSubtitle() {
        subtitleMode = "none"
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
        subtitleGeneration++
        subtitleJob?.cancel()
        subtitleJob = null
        timeline = SubtitleTimeline(emptyList())
        pgsOverlay = null
        val oldRenderer = assRenderer
        assRenderer = null
        oldRenderer?.close()
        subtitleNotice = null
        state = state.copy(subtitleText = "", canBurnPgs = false, notice = playbackNotice)
    }

    private fun applyNativeSubtitleTrack(): Boolean {
        val selected = state.subtitle ?: return true
        val groups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val candidates = groups.flatMap { group -> (0 until group.length).map { group to it } }
        val ordinal = nativeSubtitleCandidateIndex(candidates.map { (group, index) -> group.isTrackSupported(index) },
            selected, state.subtitles.size) ?: return false
        val (group, index) = candidates[ordinal]
        val parameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index)).build()
        if (parameters != player.trackSelectionParameters) player.trackSelectionParameters = parameters
        setSubtitleNotice("图片字幕使用电视本机解码")
        return true
    }

    private fun unavailableNativeSubtitle() {
        subtitleMode = "none"
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
        state = state.copy(subtitle = null, subtitleText = "")
        setSubtitleNotice("所选图片字幕暂不能在本机显示，已关闭；未启用服务器烧录")
    }

    private fun setSubtitleNotice(value: String?) {
        subtitleNotice = value
        state = state.copy(notice = listOfNotNull(playbackNotice, subtitleNotice).distinct().joinToString("；").ifEmpty { null })
    }

    private fun selectedAssSubtitle() = state.subtitles.getOrNull(state.subtitle ?: -1)?.codec in listOf("ass", "ssa")

    /** Both overlay renderers use the source clock, sampled on Media3's application thread. */
    fun subtitleSourceMillis(): Long = if (ready && !disposed) {
        ((sourcePosition(player.currentPosition, mediaStart, state.duration) + state.subtitleDelay) * 1000).toLong()
    } else -1L

    fun subtitleStorageWidth() = media.optInt("width")
    fun subtitleStorageHeight() = media.optInt("height")

    private fun loadSubtitle(decidedMode: String? = null) {
        clearSubtitle()
        val current = ++subtitleGeneration
        val index = state.subtitle ?: run { subtitleMode = "none"; return }
        subtitleJob = scope.launch {
            try {
                if (!burnPgs && request.localPgs(state.subtitles[index])) {
                    subtitleMode = "pgs_client"
                    setSubtitleNotice("正在加载 PGS 字幕…")
                    showPgsSubtitles(api, "/api/stream/${request.id}/sub/$index.sup?kind=${request.kind}",
                        appContext.cacheDir, ::subtitleSourceMillis,
                        loaded = { setSubtitleNotice("PGS 字幕由电视显示") },
                        display = { pgsOverlay = it })
                    return@launch
                }
                // Ask the connected server on track changes as old servers only return WebVTT.
                val mode = decidedMode ?: api.postPlayback("/api/stream/${request.id}/decide", body(state.position))
                    .optString("subtitle_mode", "none")
                ensureActive()
                if (disposed || current != subtitleGeneration) return@launch
                subtitleMode = mode
                if (mode == "ass_client") {
                    setSubtitleNotice("正在加载 ASS 字幕和字体…")
                    var failure: Throwable? = null
                    val renderer = try {
                        loadAssSubtitle(api, request.id, request.kind, index, ::AssSubtitleRenderer)
                    } catch (error: CancellationException) { throw error }
                    catch (error: Exception) { failure = error; null }
                    catch (error: LinkageError) { failure = error; null }
                    if (renderer != null) {
                        if (disposed || current != subtitleGeneration) renderer.close()
                        else {
                            assRenderer = renderer
                            setSubtitleNotice("ASS 字幕使用原始样式渲染")
                        }
                        return@launch
                    }
                    ensureActive()
                    if (disposed || current != subtitleGeneration) return@launch
                    subtitleMode = "webvtt"
                    val detail = (failure as? AssSubtitleLoadException)?.message ?: "渲染组件初始化失败"
                    setSubtitleNotice("ASS 字幕加载失败（$detail），已改用兼容文本")
                    Log.w("JzPlayback", "ASS subtitle load failed kind=${request.kind} id=${request.id} sub=$index; $detail", failure)
                } else if (mode == "webvtt") {
                    setSubtitleNotice(if (selectedAssSubtitle()) "ASS 字幕使用兼容文本，部分样式会简化" else null)
                }
                if (subtitleMode == "webvtt") loadVttSubtitle(index, current)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (disposed || current != subtitleGeneration) return@launch
                if (subtitleMode == "pgs_client") {
                    pgsOverlay = null
                    val canBurn = !DolbyVisionCapabilities.isP5Source(media)
                    state = state.copy(canBurnPgs = canBurn)
                    setSubtitleNotice(if (canBurn) "PGS 字幕加载失败，可在字幕菜单重试或选择服务器烧录"
                        else "PGS 字幕加载失败，可重试或选择其他字幕")
                } else setSubtitleNotice("字幕加载失败，可重新选择字幕重试")
                Log.w("JzPlayback", "Subtitle load failed mode=$subtitleMode type=${error.javaClass.simpleName}")
            }
        }
    }

    private suspend fun loadVttSubtitle(index: Int, current: Int) {
        val text = api.getText("/api/stream/${request.id}/sub/$index.vtt?kind=${request.kind}")
        val parsed = withContext(Dispatchers.Default) { SubtitleTimeline(parseWebVtt(text)) }
        if (!disposed && current == subtitleGeneration) {
            timeline = parsed
            updatePosition()
        }
    }

    fun assRenderFailed(renderer: AssSubtitleRenderer) {
        if (disposed || assRenderer !== renderer) return
        val index = state.subtitle ?: return
        clearSubtitle()
        val current = subtitleGeneration
        subtitleMode = "webvtt"
        setSubtitleNotice("ASS 字幕渲染失败，已改用兼容文本")
        subtitleJob = scope.launch {
            try { loadVttSubtitle(index, current) }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (!disposed && current == subtitleGeneration) setSubtitleNotice("字幕加载失败，可重新选择字幕重试")
            }
        }
    }

    fun adjustSubtitleDelay(delta: Double) {
        val value = ((state.subtitleDelay + delta) * 10).toInt().coerceIn(-100, 100) / 10.0
        state = state.copy(subtitleDelay = value)
        preferences.edit().putFloat(delayKey, value.toFloat()).apply()
    }

    fun setSubtitleSize(value: Int) {
        state = state.copy(subtitleSize = value.coerceIn(0, 2))
        preferences.edit().putInt("subtitleSize", state.subtitleSize).apply()
    }

    fun toggleAutoNext() {
        if (request.remoteSessionId != null) return
        state = state.copy(autoNext = !state.autoNext)
        preferences.edit().putBoolean("autoNext", state.autoNext).apply()
    }

    private suspend fun fetchNext() {
        try {
            val next = api.get("/api/tv/episodes/${request.id}/next").optJSONObject("next")
            if (!disposed) state = state.copy(next = nextPlaybackRequest(next),
                nextUnavailable = next != null && (!next.optBoolean("exists", true) || next.optInt("missing") != 0))
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) { if (!disposed) state = state.copy(notice = "下一集信息暂不可用，可返回选集") }
    }

    fun nextRequest(): PlaybackRequest? = nextRequestWithPreferences(state)

    /** Called on the player's main thread before a remote heartbeat or Stop acknowledgement. */
    fun remoteState(): PlaybackState { updatePosition(); return state }

    private fun markWatched() {
        if (markedWatched || request.kind == "extra") return
        markedWatched = true
        watchedJob = writes.launch {
            try {
                withTimeoutOrNull(10_000) {
                    if (request.kind == "episode") api.post("/api/tv/episodes/${request.id}/watched", JSONObject().put("watched", true))
                    else api.post("/api/movies/batch", JSONObject().put("ids", JSONArray().put(request.id)).put("ops", JSONObject().put("watched", true)))
                } ?: throw IOException("Watched update timeout")
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    markedWatched = false
                    if (!disposed) state = state.copy(notice = "已看状态保存失败，稍后自动重试")
                }
                Log.w("JzPlayback", "Unable to save watched state")
            }
        }
    }

    private fun queueSave() {
        val position = validPosition ?: return
        val duration = state.duration
        val sequence = progress.nextSequence()
        writes.launch { save(position, duration, sequence) }
    }

    private suspend fun save(position: Double, duration: Double, sequence: Long) {
        try {
            progress.save(position, sequence) {
                withTimeoutOrNull(10_000) { api.post(progressPath(), JSONObject().put("position", position).put("duration", duration)) }
                    ?: throw IOException("Progress update timeout")
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            withContext(Dispatchers.Main) { if (!disposed) state = state.copy(notice = "观看进度保存失败，稍后自动重试") }
            Log.w("JzPlayback", "Unable to save progress")
        }
    }

    private fun closeSession(sid: String?) { if (sid != null) writes.launch { deleteSession(sid) } }
    private suspend fun deleteSession(sid: String?) {
        if (sid == null) return
        try { withTimeoutOrNull(15_000) { api.delete("/api/stream/sessions/$sid") } }
        catch (error: Exception) { Log.w("JzPlayback", "Unable to release session; server TTL will reclaim it") }
    }

    fun close() {
        if (disposed) return
        updatePosition()
        disposed = true
        val sid = sessionId
        val position = validPosition
        val duration = state.duration
        val sequence = progress.nextSequence()
        exit.close(position, duration, sequence, sid)
    }
}

private fun Double.finiteOrZero(): Double = takeIf { it.isFinite() } ?: 0.0
