package org.jzmedia.tv.playback

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jzmedia.tv.data.JzApi

internal class PgsOverlay(val frame: PgsTimeline.Frame, val images: List<ImageBitmap>)

private fun PgsTimeline.Frame.decode(input: RandomAccessFile) = PgsOverlay(this, layers.map { layer ->
    val picture = layer.picture
    val crop = layer.crop
    val offset = crop?.let { it.y * picture.width + it.x } ?: 0
    Bitmap.createBitmap(picture.pixels(input, layer.colors), offset, picture.width,
        crop?.width ?: picture.width, crop?.height ?: picture.height, Bitmap.Config.ARGB_8888).asImageBitmap()
})

/** The subtitle job owns the scratch file for its entire lifetime, including cancellation. */
internal suspend fun showPgsSubtitles(
    api: JzApi, path: String, cache: File, sourceMillis: () -> Long,
    loaded: () -> Unit, display: (PgsOverlay?) -> Unit,
) = withContext(Dispatchers.IO) {
    val file = File.createTempFile("pgs-", ".sup", cache)
    try {
        api.downloadPgs(path, file)
        val timeline = PgsTimeline.read(file)
        RandomAccessFile(file, "r").use { input ->
            withContext(Dispatchers.Main.immediate) {
                loaded()
                var shown: PgsTimeline.Frame? = null
                while (true) {
                    val frame = timeline.frameAt(sourceMillis())
                    if (frame !== shown) {
                        val overlay = frame?.let { withContext(Dispatchers.IO) { it.decode(input) } }
                        // A seek or delay adjustment may have overtaken the decode.
                        if (timeline.frameAt(sourceMillis()) !== frame) continue
                        shown = frame
                        display(overlay)
                    }
                    delay(40)
                }
            }
        }
    } finally {
        file.delete()
    }
}

@Composable
internal fun PgsSubtitles(overlay: PgsOverlay, videoAspectRatio: Float, modifier: Modifier) {
    val frame = overlay.frame
    val aspect = videoAspectRatio.takeIf { it > 0f && it.isFinite() } ?: (frame.width.toFloat() / frame.height)
    Canvas(modifier.aspectRatio(aspect).clipToBounds()) {
        val sx = size.width / frame.width
        val sy = size.height / frame.height
        frame.layers.forEachIndexed { index, layer ->
            val image = overlay.images[index]
            drawImage(image,
                dstOffset = IntOffset((layer.x * sx).roundToInt(), (layer.y * sy).roundToInt()),
                dstSize = IntSize((image.width * sx).roundToInt(), (image.height * sy).roundToInt()))
        }
    }
}
