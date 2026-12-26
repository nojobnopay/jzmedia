package org.jzmedia.tv.playback

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import org.json.JSONArray
import org.json.JSONObject

/** Decode capability only; never advertises Dolby/DTS passthrough based on a brand name. */
@UnstableApi
object NativeCapabilities {
    private val videoMimes = mapOf(
        "h264" to "video/avc", "h264_hi10p" to "video/avc", "hevc" to "video/hevc",
        "hevc10" to "video/hevc", "av1" to "video/av01", "vp9" to "video/x-vnd.on2.vp9",
        "mpeg2" to "video/mpeg2", "vc1" to "video/wvc1",
    )
    private val audioMimes = mapOf(
        "aac" to "audio/mp4a-latm", "mp3" to "audio/mpeg", "ac3" to "audio/ac3",
        "eac3" to "audio/eac3", "dts" to "audio/vnd.dts", "truehd" to "audio/true-hd",
        "flac" to "audio/flac", "opus" to "audio/opus", "vorbis" to "audio/vorbis", "pcm" to "audio/raw",
    )

    private fun supported(context: Context, mime: String, codecs: String? = null,
                          audio: JSONObject? = null, media: JSONObject? = null): Boolean = runCatching {
        val builder = Format.Builder().setSampleMimeType(mime).setCodecs(codecs)
        if (mime.startsWith("video/")) {
            builder.setWidth(media?.optInt("width", 1920)?.takeIf { it > 0 } ?: 1920)
                .setHeight(media?.optInt("height", 1080)?.takeIf { it > 0 } ?: 1080)
            val fps = media?.optDouble("fps", 0.0) ?: 30.0
            if (fps.isFinite() && fps > 0) builder.setFrameRate(fps.toFloat())
        } else if (audio != null) {
            val channels = audio.optInt("channels", 0)
            val rate = audio.optInt("sample_rate", 0)
            if (channels > 0) builder.setChannelCount(channels)
            if (rate > 0) builder.setSampleRate(rate)
        }
        MediaCodecUtil.getDecoderInfos(mime, false, false).any { it.isFormatSupported(context, builder.build()) }
    }.getOrDefault(false)

    internal class Decoders(val video: JSONObject, val audio: JSONObject)

    /** Fresh for this playback. Only the generic codec queries are independent of the source. */
    internal fun detectDecoders(context: Context): Decoders {
        val video = JSONObject()
        videoMimes.forEach { (key, mime) ->
            val codec = when (key) {
                "h264_hi10p" -> "avc1.6E0028"
                "hevc10" -> "hvc1.2.4.L150.B0"
                "hevc" -> "hvc1.1.6.L120.B0"
                else -> null
            }
            video.put(key, supported(context, mime, codec))
        }
        val audio = JSONObject()
        audioMimes.forEach { (key, mime) -> audio.put(key, supported(context, mime)) }
        return Decoders(video, audio)
    }

    internal fun detect(context: Context, media: JSONObject, decoders: Decoders): JSONObject {
        val video = decoders.video
        val audio = decoders.audio
        val probes = JSONObject()
        fun probeStrings(strings: JSONArray?, mime: String, track: JSONObject? = null) {
            if (strings == null) return
            for (i in 0 until strings.length().coerceAtMost(32)) {
                val value = strings.optString(i)
                val codec = Regex("codecs=[\"']([^\"']+)").find(value)?.groupValues?.get(1)
                if (value.isNotBlank()) probes.put(value, probes.optBoolean(value, true) && supported(context, mime, codec, track, media))
            }
        }
        val videoMime = videoMimes[media.optString("vcodec")]
        if (videoMime != null && !DolbyVisionCapabilities.isP5Source(media)) {
            probeStrings(media.optJSONArray("vcaps"), videoMime)
        }
        val tracks = media.optJSONArray("audio") ?: JSONArray()
        for (i in 0 until tracks.length()) {
            val track = tracks.optJSONObject(i) ?: continue
            val mime = audioMimes[track.optString("codec")] ?: continue
            probeStrings(track.optJSONArray("caps"), mime, track)
            // Source-channel limits belong to probes. Keep the generic AAC capability
            // for stereo server output even when a multichannel source is unsupported.
        }
        val hdr = JSONArray()
        val display = runCatching {
            val displays = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            displays?.getDisplay(Display.DEFAULT_DISPLAY)
        }.getOrNull()
        val displayHdrTypes = if (Build.VERSION.SDK_INT >= 24) runCatching {
            display?.hdrCapabilities?.supportedHdrTypes ?: intArrayOf()
        }.getOrDefault(intArrayOf()) else intArrayOf()
        if (Build.VERSION.SDK_INT >= 24 && video.optBoolean("hevc10")) {
            val supported = displayHdrTypes
            if (Display.HdrCapabilities.HDR_TYPE_HDR10 in supported) hdr.put("hdr10")
            if (Display.HdrCapabilities.HDR_TYPE_HLG in supported) hdr.put("hlg")
        }
        val displaySupportsDolbyVision = Build.VERSION.SDK_INT >= 24 && runCatching {
            display != null && (Build.VERSION.SDK_INT < 26 || display.isHdr) &&
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in displayHdrTypes
        }.getOrDefault(false)
        val p5Supported = DolbyVisionCapabilities.supportsP5(
            media,
            displaySupportsDolbyVision,
        ) { source ->
            val format = Format.Builder()
                .setSampleMimeType(DolbyVisionCapabilities.MIME_TYPE)
                .setCodecs(source.codecs)
                .setWidth(source.width).setHeight(source.height)
                .setFrameRate(source.frameRate.toFloat())
                .build()
            // Do not soft-match HEVC: Profile 5 has no HDR10-compatible base
            // layer. Media3 supplies the vendor aliases and pre-API-29 hardware
            // classification. A level inferred for an older server is only a
            // capability preflight; Media3 validates the extracted track's real
            // profile/level and geometry again before actual playback.
            MediaCodecUtil.getDecoderInfos(DolbyVisionCapabilities.MIME_TYPE, false, false).any { decoder ->
                decoder.mimeType == DolbyVisionCapabilities.MIME_TYPE && decoder.hardwareAccelerated && !decoder.softwareOnly &&
                    runCatching { decoder.isFormatSupported(context, format) }.getOrDefault(false)
            }
        }
        if (p5Supported) hdr.put("dolby_vision")
        // A separate DV decoder can support a source rejected by generic HEVC.
        DolbyVisionCapabilities.applySourceVideoSupport(media, video, probes, p5Supported)
        return JSONObject()
            .put("video", video).put("audio", audio).put("probes", probes)
            .put("containers", JSONObject().apply {
                listOf("mp4", "mov", "m4v", "mkv", "webm", "mpegts").forEach { put(it, true) }
            })
            .put("hls", true).put("audio_track_selection", true)
            .put("hls_audio", JSONObject().put("aac", true).put("mp3", true))
            .put("hdr_formats", hdr).put("subtitles", JSONObject().put("webvtt", true)
                .put("ass", hasAssTrack(media) && AssSubtitleRenderer.isAvailable()))
    }
}

/** Lower the source video requirement without forgetting negative source audio probes. */
fun compatibleCapabilities(original: JSONObject, media: JSONObject): JSONObject {
    val result = JSONObject(original.toString())
    val videos = result.optJSONObject("video") ?: JSONObject()
    videos.keys().asSequence().toList().filter { it != "h264" }.forEach { videos.put(it, false) }
    val probes = result.optJSONObject("probes") ?: JSONObject()
    val sourceProbes = media.optJSONArray("vcaps") ?: JSONArray()
    for (i in 0 until sourceProbes.length()) probes.put(sourceProbes.getString(i), false)
    return result.put("video", videos).put("probes", probes).put("hdr_formats", JSONArray())
}

/** Loading libass can initialize native code. Include non-default tracks for later switches. */
internal fun hasAssTrack(media: JSONObject): Boolean {
    val tracks = media.optJSONArray("subs") ?: return false
    return (0 until tracks.length()).any { index ->
        when (tracks.optJSONObject(index)?.optString("codec")) {
            "ass", "ssa" -> true
            else -> false
        }
    }
}
