package org.jzmedia.tv.data

import org.json.JSONObject
import java.util.Locale

/** Media rate is expressed in decimal kb/s. Network throughput is deliberately not part of this type. */
data class MediaQuality(
    val width: Int? = null,
    val height: Int? = null,
    val codec: String? = null,
    val fps: Double? = null,
    val mediaKbps: Double? = null,
    val basis: String? = null,
    val estimatedFps: Boolean = false,
) {
    val summary: String get() = listOfNotNull(
        height?.let { if (width != null) "$width × $it" else "${it}p" },
        codec,
        fps?.let {
            val value = String.format(Locale.ROOT, "%.2f", it).trimEnd('0').trimEnd('.')
            if (estimatedFps) "约 $value fps" else "$value fps"
        },
        mediaKbps?.let {
            val label = when (basis) {
                "segment" -> "分片估算"
                "file" -> "文件估算"
                "declared" -> "标称"
                else -> "媒体码率"
            }
            "$label " + if (it < 1000) String.format(Locale.ROOT, "%.0f kbps", it)
                else String.format(Locale.ROOT, "%.2f Mbps", it / 1000)
        }
    ).joinToString(" · ")

    companion object {
        /** Supplemental probe fields must not make an otherwise playable line unusable. */
        internal fun parse(value: JSONObject, live: Boolean = false): MediaQuality {
            fun number(key: String, max: Double) = (value.opt(key) as? Number)?.toDouble()?.takeIf { it > 0 && it <= max }
            fun dimension(key: String) = number(key, 65536.0)?.takeIf { it % 1 == 0.0 }?.toInt()
            val basis = if (live) "segment" else (value.opt("quality_basis") as? String)
                ?.takeIf { it == "declared" || it == "segment" || it == "file" }
            return MediaQuality(dimension("width"), dimension("height"),
                (value.opt("codec") as? String)?.trim()?.takeIf { codec ->
                    codec.length in 1..40 && codec.none { it.isISOControl() || it.category == CharCategory.FORMAT }
                }, number("fps", 1000.0), number("media_kbps", 10000000.0), basis)
        }
    }
}
