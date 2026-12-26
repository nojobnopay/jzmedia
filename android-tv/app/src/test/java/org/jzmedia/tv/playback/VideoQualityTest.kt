package org.jzmedia.tv.playback

import androidx.media3.common.C
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.jzmedia.tv.data.MediaQuality
import org.jzmedia.tv.data.parseLiveCatalog

@UnstableApi
class VideoQualityTest {
    @Test fun preferencesDoNotLeakAcrossServersModesOrPlaybackKinds() {
        val normal = qualityKey("https://example.com", "normal", live = true)
        assertFalse(normal.contains("example.com"))
        assertEquals(normal, qualityKey("https://example.com", "normal", live = true))
        assertNotEquals(normal, qualityKey("https://other.example.com", "normal", live = true))
        assertNotEquals(normal, qualityKey("https://example.com", "private", live = true))
        assertNotEquals(normal, qualityKey("https://example.com", "normal", live = false))
    }

    @Test fun changingQualityClearsPreviousLimitsAndKeepsSubtitlePreference() {
        val original = TrackSelectionParameters.Builder().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        val low = original.withOnlineQuality(OnlineQuality.SMOOTH)
        assertEquals(1280, low.maxVideoWidth)
        assertEquals(720, low.maxVideoHeight)
        val highest = low.withOnlineQuality(OnlineQuality.HIGHEST)
        assertTrue(highest.forceHighestSupportedBitrate)
        assertEquals(Int.MAX_VALUE, highest.maxVideoHeight)
        assertFalse(highest.isViewportSizeLimitedByPhysicalDisplaySize)
        val preferred = highest.withOnlineQuality(OnlineQuality.PREFER)
        assertFalse(preferred.forceHighestSupportedBitrate)
        assertFalse(preferred.isViewportSizeLimitedByPhysicalDisplaySize)
        val auto = preferred.withOnlineQuality(OnlineQuality.AUTO)
        assertTrue(auto.isViewportSizeLimitedByPhysicalDisplaySize)
        assertFalse(auto.forceHighestSupportedBitrate)
        assertTrue(auto.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT))
    }

    @Test fun missingFrameRateUsesMediaTimeAndResetsOnSeekOrDecoderReplacement() {
        val fps = FrameRateEstimate()
        assertNull(fps.sample(0, 3))
        assertNull(fps.sample(1500, 40))
        assertEquals(25.0, fps.sample(2000, 53)!!, 0.001)
        assertEquals(25.0, fps.sample(2000, 53)!!, 0.001)
        assertNull(fps.sample(2050, 0))
        fps.reset()
        assertNull(fps.sample(18000, 100))
        assertEquals(50.0, fps.sample(20200, 210)!!, 0.001)
        assertEquals("约 50 fps", MediaQuality(fps = 50.0, estimatedFps = true).summary)
    }

    @Test fun prefetchAndSeekingDoNotReplaceTheCurrentRateWithAFutureRendition() {
        val rates = SegmentRates()
        rates.record("sd", 0, 4000, 500000)
        rates.record("hd", 4000, 8000, 2000000)
        rates.record("hd", 8000, 12000, 1500000)
        assertEquals(1000.0, rates.at(3900, "sd", false)!!, 0.01)
        assertEquals(4000.0, rates.at(4000, "hd", false)!!, 0.01)
        assertNull(rates.at(4300, "sd", false))
        rates.record("sd", 4000, 8000, 250000)
        assertEquals(4000.0, rates.at(4100, "hd", false)!!, 0.01)
        assertEquals(500.0, rates.at(4100, "sd", false)!!, 0.01)
        rates.record(null, 4000, 8000, 100000)
        assertNull(rates.at(4100, null, false))
        assertNull(rates.at(12000, "hd", false))
        assertEquals(3000.0, rates.at(11000, null, true)!!, 0.01)
    }

    @Test fun onlyMediaTimeAndByteLengthDetermineASegmentEstimate() {
        assertNull(segmentKbps(1, 100, 100))
        assertNull(segmentKbps(0, 0, 1000))
        assertNull(segmentKbps(10, C.TIME_UNSET, 3000))
        assertNull(segmentKbps(10, 3000, C.TIME_UNSET))
        val segment = segmentKbps(1_000_000, 3_000, 7_000)
        assertEquals(2000.0, segment!!, 0.001)
        val guessed = currentMediaQuality(1920, 1080, "video/avc", 29.97f, -1, segment)
        assertEquals("1920 × 1080 · H.264 · 29.97 fps · 分片估算 2.00 Mbps", guessed.summary)
        val measured = currentMediaQuality(1280, 720, "video/hevc", 25f, 1_500_000, segment)
        assertEquals("1280 × 720 · HEVC · 25 fps · 分片估算 2.00 Mbps", measured.summary)
        val known = currentMediaQuality(1280, 720, "video/hevc", 25f, 1_500_000, null)
        assertEquals("1280 × 720 · HEVC · 25 fps · 标称 1.50 Mbps", known.summary)
        assertEquals("1280 × 720 · HEVC · 25 fps · 标称 1.50 Mbps · 仅 1 档可播 · 丢帧 7", VideoStats(known, 1, 7).summary)
        assertEquals("", currentMediaQuality(0, -1, null, -1f, -1, null).summary)
        val file = currentMediaQuality(640, 360, "video/avc", 30f, 3_100_000, null, segmentKbps(8_000_000, 0, 16000))
        assertEquals("640 × 360 · H.264 · 30 fps · 文件估算 4.00 Mbps", file.summary)
    }

    @Test fun liveLineMetricsAreOptionalAndCannotAccidentallyReportTransferSpeed() {
        val result = parseLiveCatalog(JSONObject("""{"enabled":true,"channels":[
            {"id":"sport","number":1,"name":"演示台","group":"体育","favorite":false,"lines":[
                {"id":"a","name":"主线","available":true,"width":1920,"height":1080,"codec":"H.264","fps":50,
                 "media_kbps":3512.56,"throughput_kbps":30000},
                {"id":"b","name":"旧线","available":true,"height":720,"throughput_kbps":30000}]}]}"""))
        val lines = result.channels.single().lines
        assertEquals("1920 × 1080 · H.264 · 50 fps · 分片估算 3.51 Mbps", lines.first().quality.summary)
        assertEquals("720p", lines.last().quality.summary)
        assertEquals("", MediaQuality.parse(JSONObject("""{"fps":0,"media_kbps":-20,"height":-1,"codec":false}""")).summary)
        assertEquals("文件估算 768 kbps", MediaQuality.parse(JSONObject("""{"media_kbps":768,"quality_basis":"file"}""")).summary)
    }
}
