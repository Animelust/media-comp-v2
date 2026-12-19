package com.example.mediacompressor.codec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoBitratePolicyTest {
    @Test
    fun unknownSourceBitrateUsesRequestedQualityTarget() {
        val info = VideoInfo(width = 1280, height = 720, fps = 30f, bitrate = 0L, durationMs = 10_000L)

        val target = VideoBitratePolicy.targetBitrate(info, Quality.ARCHIVE)

        assertEquals((1280L * 720L * 30L * 0.20).toInt(), target)
    }

    @Test
    fun knownSourceBitrateIsNeverExceeded() {
        val info = VideoInfo(width = 3840, height = 2160, fps = 60f, bitrate = 2_500_000L, durationMs = 10_000L)

        val target = VideoBitratePolicy.targetBitrate(info, Quality.ARCHIVE)

        assertEquals(2_500_000, target)
    }

    @Test
    fun veryLowSourceBitrateIsNotRaisedToTheMinimumFloor() {
        val info = VideoInfo(width = 1920, height = 1080, fps = 30f, bitrate = 64_000L, durationMs = 10_000L)

        val target = VideoBitratePolicy.targetBitrate(info, Quality.NEAR_LOSSLESS)

        assertEquals(64_000, target)
    }

    @Test
    fun highQualityPresetRequestsLessThanArchive() {
        val info = VideoInfo(width = 1920, height = 1080, fps = 30f, bitrate = 0L, durationMs = 10_000L)

        val archive = VideoBitratePolicy.targetBitrate(info, Quality.ARCHIVE)
        val high = VideoBitratePolicy.targetBitrate(info, Quality.HIGH)

        assertTrue(high < archive)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidDimensionsAreRejected() {
        VideoBitratePolicy.targetBitrate(
            VideoInfo(width = 0, height = 1080, fps = 30f, bitrate = 0L, durationMs = 1_000L),
            Quality.NEAR_LOSSLESS,
        )
    }
    @Test
    fun hdrVideoSignalsAreRecognizedAndSdrIsAllowed() {
        assertTrue(VideoHdrPolicy.isHdr(6, false)) // SMPTE ST 2084 / PQ
        assertTrue(VideoHdrPolicy.isHdr(7, false)) // HLG
        assertTrue(VideoHdrPolicy.isHdr(null, true)) // Static HDR metadata alone
        assertTrue(VideoHdrPolicy.isHdr(null, false, "video/dolby-vision"))
        assertTrue(!VideoHdrPolicy.isHdr(3, false)) // SDR video transfer
        assertTrue(!VideoHdrPolicy.isHdr(null, false))
    }

    @Test
    fun ambiguousOrMalformedVideoColourSignallingIsNotTreatedAsSdr() {
        assertTrue(!VideoHdrPolicy.isColorMetadataReadable(true, null, false, null))
        assertTrue(!VideoHdrPolicy.isColorMetadataReadable(false, null, true, null))
        assertTrue(!VideoHdrPolicy.isColorMetadataReadable(false, null, true, 6)) // BT.2020 without transfer.
        assertTrue(VideoHdrPolicy.isColorMetadataReadable(true, 3, true, 1)) // SDR BT.709.
        assertTrue(VideoHdrPolicy.isColorMetadataReadable(false, null, false, null)) // No optional keys.
    }

}
