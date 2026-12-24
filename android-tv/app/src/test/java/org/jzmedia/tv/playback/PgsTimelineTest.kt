package org.jzmedia.tv.playback

import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PgsTimelineTest {
    @get:Rule val files = TemporaryFolder()

    private fun sup(write: DataOutputStream.() -> Unit) = files.newFile().apply {
        DataOutputStream(outputStream()).use(write)
    }

    private fun File.timeline() = runBlocking { PgsTimeline.read(this@timeline) }

    private fun DataOutputStream.segment(type: Int, vararg bytes: Int, pts: Long = 0) {
        writeShort(0x5047)
        writeInt(pts.toInt())
        writeInt(0) // DTS must not determine display time.
        writeByte(type)
        writeShort(bytes.size)
        bytes.forEach { writeByte(it) }
    }

    private fun DataOutputStream.compose(pts: Long, vararg ids: Int) {
        val layers = ids.flatMap { listOf(0, it, 0, 0, 0, 16, 0, 32 * it) }
        segment(0x16, 2, 128, 1, 104, 0x20, 0, 0, 0, 0, 3, ids.size, *layers.toIntArray(), pts = pts)
    }

    private fun DataOutputStream.palette() {
        segment(0x14, 3, 0, 1, 255, 128, 128, 255, 2, 0, 128, 128, 128)
    }

    private fun DataOutputStream.picture(id: Int, w: Int, h: Int, vararg pixels: Int) {
        segment(0x15, 0, id, 0, 0xc0, 0, 0, pixels.size + 4, w shr 8, w, h shr 8, h, *pixels)
    }

    @Test fun seekUsesUnsignedPresentationTicksAndExplicitClears() {
        val timeline = sup {
            compose(90_001, 1)
            palette()
            picture(1, 1, 1, 1)
            segment(0x80)
            compose(270_000)
            segment(0x80)
            compose(2_700_000_000, 1)
            segment(0x80)
        }.timeline()
        assertNull(timeline.frameAt(-1))
        assertNull(timeline.frameAt(1000))
        assertEquals(90_001L, timeline.frameAt(1001)!!.pts)
        assertNull(timeline.frameAt(3000))
        assertNull(timeline.frameAt(29_999_999))
        assertEquals(2_700_000_000L, timeline.frameAt(30_000_000)!!.pts)
        assertEquals(90_001L, timeline.frameAt(2999)!!.pts)
    }

    @Test fun fragmentedRunsLayersAndPartialPaletteUpdatesSurviveBackwardSeek() {
        val file = sup {
            compose(0, 2, 1)
            palette()
            // Split a 65-pixel colored run between ODS segments, then a transparent row.
            segment(0x15, 0, 2, 0, 0x80, 0, 0, 15, 0, 65, 0, 2, 0, 0xc0)
            segment(0x15, 0, 2, 0, 0x40, 65, 1, 0, 0, 0, 0x40, 65, 0, 0)
            picture(1, 2, 1, 1, 2)
            segment(0x80)
            compose(90_000)
            segment(0x80)
            compose(90_000, 1) // Replace a clear at the same timestamp.
            segment(0x14, 3, 1, 1, 0, 128, 128, 255)
            segment(0x80)
        }
        val timeline = file.timeline()
        RandomAccessFile(file, "r").use { input ->
            fun PgsTimeline.Layer.decode() = picture.pixels(input, colors)
            val later = timeline.frameAt(1000)!!.layers.single()
            assertArrayEquals(intArrayOf(0xff000000.toInt(), 0x80000000.toInt()), later.decode())
            val first = timeline.frameAt(0)!!
            assertEquals(640 to 360, first.width to first.height)
            assertEquals(listOf(16 to 64, 16 to 32), first.layers.map { it.x to it.y })
            assertArrayEquals(IntArray(130) { if (it < 65) -1 else 0 }, first.layers[0].decode())
            assertArrayEquals(intArrayOf(-1, 0x80000000.toInt()), first.layers[1].decode())
        }
    }

    @Test fun malformedHeadersIncompleteObjectsAndOversizedLayersAreRejectedBeforeDecoding() {
        assertThrows(IllegalArgumentException::class.java) { sup { writeShort(0) }.timeline() }
        assertThrows(EOFException::class.java) { sup { writeShort(0x5047) }.timeline() }
        assertThrows(IllegalArgumentException::class.java) { sup { compose(0, 1) }.timeline() }
        assertThrows(IllegalArgumentException::class.java) {
            sup {
                compose(0, 1)
                palette()
                segment(0x15, 0, 1, 0, 0x80, 0, 0, 6, 0, 2, 0, 1, 1)
                segment(0x80)
            }.timeline()
        }
        for ((side, layers) in listOf(65535 to 1, 2048 to 2)) {
            assertThrows(IllegalArgumentException::class.java) {
                sup {
                    compose(0, *IntArray(layers) { 1 })
                    palette()
                    picture(1, side, side, 1)
                    segment(0x80)
                }.timeline()
            }
        }
    }

    @Test fun runCannotWritePastThePicture() {
        val file = sup {
            compose(0, 1)
            palette()
            picture(1, 2, 1, 0, 0x83, 1)
            segment(0x80)
        }
        val layer = file.timeline().frameAt(0)!!.layers.single()
        RandomAccessFile(file, "r").use { input ->
            assertThrows(IllegalArgumentException::class.java) { layer.picture.pixels(input, layer.colors) }
        }
    }

    @Test fun croppedLayerSurvivesPaletteOnlyFrameUntilCleared() {
        val timeline = sup {
            segment(0x16, 2, 128, 1, 104, 0x20, 0, 0, 0x80, 0, 3, 1,
                0, 1, 0, 0x80, 0, 16, 0, 32, 0, 1, 0, 0, 0, 2, 0, 1)
            palette()
            picture(1, 3, 1, 2, 1, 1)
            segment(0x80)
            segment(0x16, 2, 128, 1, 104, 0x20, 0, 1, 0, 0x80, 3, 0, pts = 90_000)
            segment(0x14, 3, 1, 1, 255, 128, 128, 128)
            segment(0x80)
            compose(180_000)
            segment(0x80)
        }.timeline()
        val initial = timeline.frameAt(0)!!.layers.single()
        val faded = timeline.frameAt(1000)!!.layers.single()
        assertSame(initial.picture, faded.picture)
        val crop = requireNotNull(faded.crop)
        assertEquals(1, crop.x)
        assertEquals(2, crop.width)
        assertEquals(255, initial.colors[1] ushr 24)
        assertEquals(128, faded.colors[1] ushr 24)
        assertNull(timeline.frameAt(2000))
    }
}
