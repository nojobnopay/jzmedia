package org.jzmedia.tv.playback

data class PlaybackRequest(val kind: String, val id: Long, val title: String, val resume: Boolean = true,
                           val continuation: ContinuationPreferences? = null,
                           val position: Double? = null, val audio: Int? = null, val subtitle: Int? = null,
                           val remoteSessionId: String? = null)

/** Source ordinals are valid only when every source subtitle is represented by the extractor. */
fun nativeSubtitleCandidateIndex(supported: List<Boolean>, selected: Int, sourceCount: Int): Int? =
    selected.takeIf { it in 0 until sourceCount && supported.size == sourceCount && supported[it] }

fun explicitPlaybackStart(request: PlaybackRequest, duration: Double): Double? = request.position?.let {
    require(it.isFinite() && it >= 0) { "手机起播位置无效" }
    if (duration > 0) it.coerceAtMost((duration - .1).coerceAtLeast(0.0)) else it
}

fun handoffTrackSelection(request: PlaybackRequest, audioCount: Int, subtitleCount: Int,
                          previous: ContinuationSelection): ContinuationSelection {
    val audio = request.audio ?: previous.audio
    require(audio in 0 until audioCount || audioCount == 0 && audio == 0) { "手机选择的音轨已不可用，请重新选择" }
    val subtitle = when (request.subtitle) { null -> previous.subtitle; -1 -> null; else -> request.subtitle }
    require(subtitle == null || subtitle in 0 until subtitleCount) { "手机选择的字幕已不可用，请重新选择" }
    return previous.copy(audio = audio, subtitle = subtitle)
}

internal val MediaTrack.isPgs: Boolean
    get() = when (codec.lowercase()) {
        "pgs", "hdmv_pgs_subtitle", "pgssub" -> true
        else -> false
    }

internal fun PlaybackRequest.localPgs(track: MediaTrack?): Boolean = remoteSessionId == null && track?.isPgs == true

fun serverSubtitleSelection(request: PlaybackRequest, subtitles: List<MediaTrack>, selected: Int?, burnPgs: Boolean = false): Int? {
    val track = subtitles.getOrNull(selected ?: -1) ?: return null
    // Existing servers burn any TV image index. A local SUP overlay needs no video filter.
    if (request.remoteSessionId != null && (track.image || track.isPgs)) return null
    if (track.isPgs && !burnPgs) return null
    return selected
}

data class MediaTrack(val index: Int, val label: String, val image: Boolean = false, val ffIndex: Int = -1,
                      val language: String = "", val title: String = "", val codec: String = "",
                      val channels: Int = 0, val forced: Boolean = false)

/** Extractor IDs are container-specific (Matroska TrackNumber is not ffprobe ff_index). */
data class AudioCandidate(val id: String?, val label: String?, val supported: Boolean)

fun audioCandidateIndex(candidates: List<AudioCandidate>, selected: Int, sourceCount: Int, direct: Boolean, singleAudio: Boolean): Int? {
    if (selected !in 0 until sourceCount) return null
    val index = when {
        singleAudio -> if (candidates.size == 1) 0 else -1
        direct -> if (candidates.size == sourceCount) selected else -1
        else -> candidates.indexOfFirst { it.label == "audio${selected + 1}" }.takeIf { it >= 0 }
            ?: if (candidates.size == sourceCount.coerceAtMost(8)) selected else -1
    }
    return index.takeIf { candidates.getOrNull(it)?.supported == true }
}

data class PlaybackState(
    val loading: Boolean = true,
    val playing: Boolean = false,
    val playWhenReady: Boolean = true,
    val ended: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val position: Double = 0.0,
    val duration: Double = 0.0,
    val buffered: Double = 0.0,
    val method: String = "",
    val output: String = "",
    val quality: String = "auto",
    val audio: Int = 0,
    val subtitle: Int? = null,
    val audios: List<MediaTrack> = emptyList(),
    val subtitles: List<MediaTrack> = emptyList(),
    val rate: Float = 1f,
    val subtitleText: String = "",
    val canBurnPgs: Boolean = false,
    val videoAspectRatio: Float = 0f,
    val subtitleDelay: Double = 0.0,
    val subtitleSize: Int = 1,
    val autoNext: Boolean = true,
    val next: PlaybackRequest? = null,
    val nextUnavailable: Boolean = false,
)

val PLAYBACK_RATES = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

fun playbackTime(seconds: Double): String {
    val total = if (seconds.isFinite()) seconds.toLong().coerceAtLeast(0) else 0
    return if (total >= 3600) "%d:%02d:%02d".format(total / 3600, total / 60 % 60, total % 60)
    else "%d:%02d".format(total / 60, total % 60)
}

/** Short presses are precise; holding a direction accelerates without seeking until confirmation. */
fun seekStep(repeats: Int, unitSeconds: Int = 10): Double {
    val unit = unitSeconds.coerceIn(10, 300).toDouble()
    return when {
        repeats >= 20 -> maxOf(120.0, unit * 4).coerceAtMost(600.0)
        repeats >= 8 -> maxOf(30.0, unit * 2).coerceAtMost(600.0)
        else -> unit
    }
}

fun seekPreviewPosition(position: Double, duration: Double, direction: Int, repeats: Int = 0,
                        unitSeconds: Int = 10): Double {
    if (!duration.isFinite() || duration <= 0) return 0.0
    val start = position.takeIf { it.isFinite() }?.coerceIn(0.0, duration) ?: 0.0
    return (start + direction.coerceIn(-1, 1) * seekStep(repeats, unitSeconds)).coerceIn(0.0, duration)
}

/** Server HLS zero is mediaStart; initialTime and player position are stream-relative. */
fun sourcePosition(playerMillis: Long, mediaStart: Double, duration: Double): Double {
    val value = mediaStart + playerMillis.coerceAtLeast(0) / 1000.0
    return if (duration > 0) value.coerceIn(0.0, duration) else value.coerceAtLeast(0.0)
}

fun resumePosition(position: Double, duration: Double): Double =
    if (position.isFinite() && position > 15 && !shouldMarkWatched(position, duration)) position else 0.0

fun shouldMarkWatched(position: Double, duration: Double): Boolean {
    if (!position.isFinite() || !duration.isFinite() || position < 0 || duration <= 0) return false
    val ratio = position / duration
    return ratio >= .95 || (ratio >= .80 && duration - position <= 300)
}
