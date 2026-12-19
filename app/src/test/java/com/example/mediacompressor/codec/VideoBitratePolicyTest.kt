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
}
