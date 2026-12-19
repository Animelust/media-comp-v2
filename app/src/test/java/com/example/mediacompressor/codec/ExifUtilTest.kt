package com.example.mediacompressor.codec

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ExifUtilTest {
    @Test
    fun orientationIsResetInLittleEndianTiff() {
        val tiff = tiff(littleEndian = true, orientation = 6)

        val reset = ExifUtil.withOrientationReset(tiff)

        assertEquals(1, reset[18].toInt() and 0xFF)
        assertEquals(0, reset[19].toInt() and 0xFF)
    }

    @Test
    fun orientationIsResetInBigEndianTiff() {
        val tiff = tiff(littleEndian = false, orientation = 8)

        val reset = ExifUtil.withOrientationReset(tiff)

        assertEquals(0, reset[18].toInt() and 0xFF)
        assertEquals(1, reset[19].toInt() and 0xFF)
    }

    @Test
    fun invalidIfdOffsetLeavesMetadataUnchanged() {
        val malformed = byteArrayOf(
            0x49, 0x49, 0x2A, 0x00, 0x7F, 0x7F, 0x7F, 0x7F,
        )

        assertArrayEquals(malformed, ExifUtil.withOrientationReset(malformed))
    }

    @Test
    fun malformedOrientationTypeIsLeftUntouched() {
        val malformed = tiff(littleEndian = true, orientation = 6).also {
            it[12] = 4 // LONG rather than SHORT.
            it[13] = 0
        }

        assertArrayEquals(malformed, ExifUtil.withOrientationReset(malformed))
    }

    @Test
    fun multipleOrientationValuesAreLeftUntouched() {
        val malformed = tiff(littleEndian = true, orientation = 6).also {
            it[14] = 2 // Count = 2, so the value is not a single inline SHORT.
            it[15] = 0
            it[16] = 0
            it[17] = 0
        }

        assertArrayEquals(malformed, ExifUtil.withOrientationReset(malformed))
    }

    @Test
    fun invalidTiffMagicIsLeftUntouched() {
        val malformed = tiff(littleEndian = true, orientation = 6).also {
            it[2] = 0x2B
        }

        assertArrayEquals(malformed, ExifUtil.withOrientationReset(malformed))
    }

    @Test
    fun extractsTiffPayloadFromJpegApp1Segment() {
        val tiff = tiff(littleEndian = true, orientation = 1)
        val payload = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0x00, 0x00) + tiff
        val jpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            write(0xFF)
            write(0xE1)
            val segmentLength = payload.size + 2
            write((segmentLength shr 8) and 0xFF)
            write(segmentLength and 0xFF)
            write(payload)
            write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        }.toByteArray()

        val extracted = ExifUtil.extractFromJpeg(jpeg.inputStream())

        assertArrayEquals(tiff, requireNotNull(extracted))
    }

    private fun tiff(littleEndian: Boolean, orientation: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        if (littleEndian) {
            data.write(byteArrayOf(0x49, 0x49, 0x2A, 0x00, 0x08, 0x00, 0x00, 0x00))
            data.write(byteArrayOf(0x01, 0x00)) // one IFD entry
            data.write(byteArrayOf(0x12, 0x01)) // Orientation tag
            data.write(byteArrayOf(0x03, 0x00)) // SHORT
            data.write(byteArrayOf(0x01, 0x00, 0x00, 0x00)) // count = 1
            data.writeByte(orientation)
            data.writeByte(0)
            data.write(byteArrayOf(0x00, 0x00)) // inline padding
            data.write(byteArrayOf(0x00, 0x00, 0x00, 0x00)) // no next IFD
        } else {
            data.write(byteArrayOf(0x4D, 0x4D, 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08))
            data.write(byteArrayOf(0x00, 0x01)) // one IFD entry
            data.write(byteArrayOf(0x01, 0x12)) // Orientation tag
            data.write(byteArrayOf(0x00, 0x03)) // SHORT
            data.write(byteArrayOf(0x00, 0x00, 0x00, 0x01)) // count = 1
            data.writeByte(0)
            data.writeByte(orientation)
            data.write(byteArrayOf(0x00, 0x00)) // inline padding
            data.write(byteArrayOf(0x00, 0x00, 0x00, 0x00)) // no next IFD
        }
        return out.toByteArray()
    }
}
