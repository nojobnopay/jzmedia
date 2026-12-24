package org.jzmedia.tv.playback

import java.io.DataInputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** SUP uses a 90 kHz presentation clock. Keep only object locations and palette snapshots
 * in the index so seeking never needs to decode the preceding bitmaps. */
internal class PgsTimeline private constructor(private val frames: List<Frame>) {
    class Frame(val pts: Long, val width: Int, val height: Int, val layers: List<Layer>)
    class Crop(val x: Int, val y: Int, val width: Int, val height: Int)
    class Layer(val x: Int, val y: Int, val picture: Picture, val colors: IntArray, val crop: Crop?)
    class Picture(val width: Int, val height: Int, val length: Int) {
        private val parts = mutableListOf<Pair<Long, Int>>()
        private var remaining = length
        var complete = false
            private set

        fun add(offset: Long, size: Int, last: Boolean) {
            require(!complete && size in 1..remaining)
            parts.add(offset to size)
            remaining -= size
            if (last) {
                require(remaining == 0)
                complete = true
            }
        }

        fun pixels(input: RandomAccessFile, colors: IntArray): IntArray {
            val encoded = ByteBuffer.allocate(length)
            for ((offset, size) in parts) {
                input.seek(offset)
                input.readFully(encoded.array(), encoded.position(), size)
                encoded.position(encoded.position() + size)
            }
            encoded.flip()
            val pixels = IntArray(width * height)
            var at = 0
            while (at < pixels.size) {
                val index = encoded.u8()
                if (index != 0) {
                    pixels[at++] = colors[index]
                    continue
                }
                val flags = encoded.u8()
                if (flags == 0) continue // End of line
                val count = if (flags and 0x40 == 0) flags and 63 else ((flags and 63) shl 8) + encoded.u8()
                val color = if (flags and 0x80 == 0) 0 else encoded.u8()
                require(count in 1..(pixels.size - at))
                pixels.fill(colors[color], at, at + count)
                at += count
            }
            return pixels
        }
    }

    fun frameAt(millis: Long): Frame? {
        if (millis < 0) return null
        val ticks = millis * 90
        val result = frames.binarySearchBy(ticks) { it.pts }
        return frames.getOrNull(if (result < 0) -result - 2 else result)?.takeIf { it.layers.isNotEmpty() }
    }

    private class Placement(val id: Int, val x: Int, val y: Int, val crop: Crop?)
    private class Composition(val pts: Long, val width: Int, val height: Int, val palette: Int, val items: List<Placement>)

    private class Index {
        private val frames = mutableListOf<Frame>()
        private val palettes = mutableMapOf<Int, IntArray>()
        private val pictures = mutableMapOf<Int, Picture>()
        private var composition: Composition? = null
        private var previousItems = emptyList<Placement>()

        fun segment(type: Int, pts: Long, offset: Long, buffer: ByteBuffer) {
            when (type) {
                0x16 -> presentation(pts, buffer)
                0x14 -> { // A palette version can update just a subset of the entries.
                    val id = buffer.u8()
                    buffer.u8()
                    val colors = palettes[id]?.copyOf() ?: IntArray(256)
                    while (buffer.hasRemaining()) colors[buffer.u8()] = buffer.argb()
                    palettes[id] = colors
                }
                0x15 -> picture(offset, buffer)
                0x80 -> finishFrame(requireNotNull(composition))
            }
        }

        private fun presentation(pts: Long, buffer: ByteBuffer) {
            val width = buffer.u16()
            val height = buffer.u16()
            require(width > 0 && height > 0)
            buffer.u8() // frame rate
            buffer.u16() // composition number
            if (buffer.u8() and 0x80 != 0) { // Epoch start resets all object and palette references.
                palettes.clear()
                pictures.clear()
                previousItems = emptyList()
            }
            val paletteUpdate = buffer.u8() and 0x80 != 0
            val palette = buffer.u8()
            val count = buffer.u8()
            require(count <= 8)
            val items = if (paletteUpdate && count == 0) previousItems else List(count) {
                val id = buffer.u16()
                buffer.u8() // window
                val cropped = buffer.u8() and 0x80 != 0
                val x = buffer.u16()
                val y = buffer.u16()
                val crop = if (cropped) Crop(buffer.u16(), buffer.u16(), buffer.u16(), buffer.u16()) else null
                Placement(id, x, y, crop)
            }
            composition = Composition(pts, width, height, palette, items)
        }

        private fun picture(offset: Long, buffer: ByteBuffer) {
            val id = buffer.u16()
            buffer.u8() // object version
            val sequence = buffer.u8()
            if (sequence and 0x80 != 0) {
                val bytes = (buffer.u8() shl 16) + buffer.u16() - 4
                val width = buffer.u16()
                val height = buffer.u16()
                require(bytes in 1..(8 * 1024 * 1024) && width.toLong() * height in 1..MAX_PIXELS.toLong())
                pictures[id] = Picture(width, height, bytes)
            }
            pictures.getValue(id).add(offset + buffer.position(), buffer.remaining(), sequence and 0x40 != 0)
        }

        private fun finishFrame(display: Composition) {
            var pixels = 0
            val layers = display.items.map { item ->
                val picture = pictures.getValue(item.id)
                pixels += picture.width * picture.height
                require(picture.complete && pixels <= MAX_PIXELS)
                item.crop?.let {
                    require(it.width in 1..(picture.width - it.x) && it.height in 1..(picture.height - it.y))
                }
                Layer(item.x, item.y, picture, palettes.getValue(display.palette), item.crop)
            }
            val last = frames.lastOrNull()
            if (last != null) {
                require(display.pts >= last.pts)
                if (display.pts == last.pts) frames.removeAt(frames.lastIndex)
            }
            require(frames.size < MAX_FRAMES)
            frames.add(Frame(display.pts, display.width, display.height, layers))
            previousItems = display.items
            composition = null
        }

        fun build(): PgsTimeline {
            require(composition == null && frames.any { it.layers.isNotEmpty() })
            return PgsTimeline(frames)
        }
    }

    companion object {
        private const val MAX_PIXELS = 4_194_304
        private const val MAX_FRAMES = 32_768

        suspend fun read(file: File): PgsTimeline {
            val index = Index()
            val buffer = ByteBuffer.allocate(65536)
            val length = file.length()
            var offset = 0L
            var segments = 0
            DataInputStream(file.inputStream().buffered()).use { input ->
                while (offset < length) {
                    currentCoroutineContext().ensureActive()
                    require(++segments <= MAX_FRAMES * 12)
                    require(input.readUnsignedShort() == 0x5047) // PG
                    val pts = input.readInt().toLong() and 0xffffffffL
                    input.readInt() // DTS can precede presentation.
                    val type = input.readUnsignedByte()
                    val size = input.readUnsignedShort()
                    offset += 13
                    input.readFully(buffer.array(), 0, size)
                    buffer.clear()
                    buffer.limit(size)
                    index.segment(type, pts, offset, buffer)
                    offset += size
                }
            }
            return index.build()
        }
    }
}

private fun ByteBuffer.u8(): Int = get().toInt() and 255
private fun ByteBuffer.u16(): Int = short.toInt() and 65535

private fun ByteBuffer.argb(): Int {
    val y = u8()
    val cr = u8() - 128
    val cb = u8() - 128
    val alpha = u8()
    val red = (y + 1.402 * cr).toInt().coerceIn(0, 255)
    val green = (y - 0.34414 * cb - 0.71414 * cr).toInt().coerceIn(0, 255)
    val blue = (y + 1.772 * cb).toInt().coerceIn(0, 255)
    return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
}
