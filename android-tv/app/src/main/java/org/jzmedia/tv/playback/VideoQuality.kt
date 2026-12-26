package org.jzmedia.tv.playback

import android.content.Context
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import org.jzmedia.tv.data.JzApi
import org.jzmedia.tv.data.MediaQuality
import java.security.MessageDigest
import kotlin.math.round

enum class OnlineQuality(val id: String, val label: String, val hint: String) {
    AUTO("auto", "自动", "根据屏幕和网络自动选择。"),
    PREFER("hd", "画质优先", "允许选择高于屏幕分辨率的画质，网络变慢时可自动降档。"),
    HIGHEST("highest", "最高画质", "固定使用电视支持的最高码率，网络较慢时可能卡顿。"),
    SMOOTH("smooth", "流畅优先", "优先选择 720p 及以下画质。"),
}

internal fun qualityKey(server: String, mode: String, live: Boolean): String {
    val origin = MessageDigest.getInstance("SHA-256").digest(server.toByteArray()).joinToString("") { "%02x".format(it) }
    return (if (live) "live" else "online") + ".quality.$origin.$mode"
}

internal class QualityPreference(context: Context, api: JzApi, live: Boolean) {
    private val prefs = context.getSharedPreferences("online_preferences", Context.MODE_PRIVATE)
    private val key = qualityKey(api.baseUrl, api.viewing?.mode ?: "normal", live)
    var value: String?
        get() = prefs.getString(key, null)
        set(value) { prefs.edit { putString(key, value) } }
}

@UnstableApi
internal fun TrackSelectionParameters.withOnlineQuality(quality: OnlineQuality): TrackSelectionParameters =
    buildUpon().clearVideoSizeConstraints()
        .setForceHighestSupportedBitrate(quality == OnlineQuality.HIGHEST)
        .apply {
            when (quality) {
                OnlineQuality.PREFER, OnlineQuality.HIGHEST -> clearViewportSizeConstraints()
                OnlineQuality.AUTO, OnlineQuality.SMOOTH -> setViewportSizeToPhysicalDisplaySize(true)
            }
            if (quality == OnlineQuality.SMOOTH) setMaxVideoSize(1280, 720)
        }.build()

data class VideoStats(val current: MediaQuality = MediaQuality(), val variants: Int = 0, val dropped: Int = 0) {
    val summary: String get() = listOfNotNull(current.summary.ifEmpty { null },
        when (variants) {
            0 -> null
            1 -> "仅 1 档可播"
            else -> "$variants 档可播"
        },
        if (variants > 0 || current.height != null) "丢帧 $dropped" else null).joinToString(" · ")
}

/** Use the programme's timeline, never the duration of the HTTP request. */
internal fun segmentKbps(bytes: Long, startMs: Long, endMs: Long): Double? {
    if (bytes <= 0 || startMs == C.TIME_UNSET || endMs == C.TIME_UNSET || endMs <= startMs) return null
    return bytes * 8.0 / (endMs - startMs)
}

internal fun currentMediaQuality(width: Int, height: Int, mime: String?, fps: Float,
                                 bitrate: Int, estimateKbps: Double?, fileKbps: Double? = null): MediaQuality {
    val codec = when (mime) {
        "video/avc" -> "H.264"
        "video/hevc" -> "HEVC"
        "video/av01" -> "AV1"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/dolby-vision" -> "Dolby Vision"
        else -> mime?.removePrefix("video/")
    }
    val kbps = fileKbps ?: estimateKbps ?: bitrate.takeIf { it > 0 }?.div(1000.0)
    val basis = when {
        fileKbps != null -> "file"
        estimateKbps != null -> "segment"
        bitrate > 0 -> "declared"
        else -> null
    }
    return MediaQuality(width.takeIf { it > 0 }, height.takeIf { it > 0 }, codec,
        fps.takeIf { it.isFinite() && it > 0 }?.toDouble(), kbps, basis)
}

/** Loaded HLS chunks may be many seconds ahead of the decoder. Match by media time, then by rendition. */
internal class SegmentRates {
    private data class Sample(val id: String?, val startMs: Long, val endMs: Long, val kbps: Double)
    private val samples = ArrayDeque<Sample>()

    fun record(id: String?, startMs: Long, endMs: Long, bytes: Long) {
        val kbps = segmentKbps(bytes, startMs, endMs) ?: return
        if (samples.size == 128) samples.removeFirst()
        samples.addLast(Sample(id, startMs, endMs, kbps))
    }

    fun at(positionMs: Long, id: String?, single: Boolean): Double? = samples.lastOrNull {
        positionMs >= it.startMs && positionMs < it.endMs && (single || !id.isNullOrBlank() && id == it.id)
    }?.kbps
}

/** Unlabelled transport streams often have no frame rate. Measure frames per media second, including dropped frames. */
internal class FrameRateEstimate {
    private var startMs: Long? = null
    private var startFrames = 0
    private var estimate: Double? = null

    fun reset() {
        startMs = null
        estimate = null
    }

    fun sample(positionMs: Long, frames: Int): Double? {
        val elapsed = positionMs - (startMs ?: positionMs)
        if (startMs == null || elapsed < 0 || frames < startFrames) {
            estimate = null
        } else if (elapsed < 2000) {
            return estimate
        } else {
            estimate = round((frames - startFrames) * 1000.0 / elapsed).takeIf { it in 1.0..1000.0 }
        }
        startFrames = frames
        startMs = positionMs
        return estimate
    }
}

/** One listener per media session. Ignore late events belonging to the previous channel/episode. */
@UnstableApi
internal class VideoMonitor(private val mediaId: String, private val fileSize: (() -> Long?)? = null) : AnalyticsListener {
    private val window = Timeline.Window()
    private val rates = SegmentRates()
    private val frameRate = FrameRateEstimate()
    private var lastFormat: Format? = null
    private var reportedDrops = 0

    private fun current(event: EventTime) = event.windowIndex in 0 until event.timeline.windowCount &&
        event.timeline.getWindow(event.windowIndex, window).mediaItem.mediaId == mediaId

    override fun onLoadCompleted(eventTime: EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
        // A successful progressive MP4 range need not span the whole file.
        if (fileSize != null || mediaLoadData.dataType != C.DATA_TYPE_MEDIA ||
            mediaLoadData.trackType != C.TRACK_TYPE_VIDEO && mediaLoadData.trackType != C.TRACK_TYPE_DEFAULT ||
            !current(eventTime)) return
        rates.record(mediaLoadData.trackFormat?.id, mediaLoadData.mediaStartTimeMs, mediaLoadData.mediaEndTimeMs, loadEventInfo.bytesLoaded)
    }

    override fun onPositionDiscontinuity(eventTime: EventTime, oldPosition: Player.PositionInfo,
                                         newPosition: Player.PositionInfo, reason: Int) {
        frameRate.reset()
    }

    override fun onDroppedVideoFrames(eventTime: EventTime, droppedFrames: Int, elapsedMs: Long) {
        if (current(eventTime)) reportedDrops += droppedFrames
    }

    fun snapshot(player: ExoPlayer): VideoStats {
        if (player.currentMediaItem?.mediaId != mediaId) return VideoStats()
        val format = player.videoFormat
        val size = player.videoSize
        val video = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        val variants = video.sumOf { group -> (0 until group.length).count { group.isTrackSupported(it) } }
        val timeline = player.currentTimeline
        // HLS chunk timestamps are relative to the period, while the live window keeps sliding.
        val offset = if (timeline.isEmpty) 0L else timeline.getWindow(player.currentMediaItemIndex, window).positionInFirstPeriodMs
        val position = player.currentPosition + offset
        // Count all variants here. One supported track in a multi-variant master is still not a single stream.
        val single = video.sumOf { it.length } == 1
        val id = format?.id?.takeIf { id ->
            video.sumOf { group -> (0 until group.length).count { group.getTrackFormat(it).id == id } } == 1
        }
        val estimate = rates.at(position, id, single)
        var quality = currentMediaQuality(size.width.takeIf { it > 0 } ?: format?.width ?: 0,
            size.height.takeIf { it > 0 } ?: format?.height ?: 0, format?.sampleMimeType,
            format?.frameRate ?: 0f, format?.bitrate ?: Format.NO_VALUE, estimate,
            fileSize?.invoke()?.let { segmentKbps(it, 0L, player.duration) })
        val counters = player.videoDecoderCounters
        counters?.ensureUpdated()
        if (format != lastFormat) {
            lastFormat = format
            frameRate.reset()
        }
        if (quality.fps == null && counters != null) {
            frameRate.sample(position, counters.renderedOutputBufferCount + counters.droppedBufferCount)?.let {
                quality = quality.copy(fps = it, estimatedFps = true)
            }
        }
        return VideoStats(quality, variants, maxOf(reportedDrops, counters?.droppedBufferCount ?: 0))
    }
}
