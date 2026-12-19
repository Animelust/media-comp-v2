package com.example.mediacompressor.codec

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IccProfileUtilTest {
    @Test
    fun acceptsWellFormedRgbProfileHeader() {
        assertTrue(IccProfileUtil.isPlausibleRgbProfile(profile()))
    }

    @Test
    fun rejectsCmykAndGrayscaleProfilesForRgbPixelBuffers() {
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(profile(dataSpace = "CMYK")))
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(profile(dataSpace = "GRAY")))
    }

    @Test
    fun rejectsBadSizeAndProfileSignature() {
        val badSize = profile().also { writeU32(it, 0, it.size + 4) }
        val badSignature = profile().also { copyAscii(it, 36, "xxxx") }
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(badSize))
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(badSignature))
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(ByteArray(127)))
    }

    @Test
    fun rejectsInvalidTagTableRanges() {
        val outOfRange = profile().also { writeU32(it, 136, it.size + 8) }
        val overlapping = profile().also { writeU32(it, 136, 132) }
        val unaligned = profile().also { writeU32(it, 136, 145) }
        val emptyTable = profile().also { writeU32(it, 128, 0) }
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(outOfRange))
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(overlapping))
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(unaligned))
        assertFalse(IccProfileUtil.isPlausibleRgbProfile(emptyTable))
    }

    private fun profile(dataSpace: String = "RGB ", pcs: String = "XYZ "): ByteArray {
        // 128-byte header + 4-byte tag count + one 12-byte entry + one 8-byte tag record.
        val bytes = ByteArray(152)
        writeU32(bytes, 0, bytes.size)
        copyAscii(bytes, 16, dataSpace)
        copyAscii(bytes, 20, pcs)
        copyAscii(bytes, 36, "acsp")
        writeU32(bytes, 128, 1)
        copyAscii(bytes, 132, "desc")
        writeU32(bytes, 136, 144)
        writeU32(bytes, 140, 8)
        copyAscii(bytes, 144, "text")
        return bytes
    }

    private fun copyAscii(bytes: ByteArray, offset: Int, value: String) {
        value.forEachIndexed { index, ch -> bytes[offset + index] = ch.code.toByte() }
    }

    private fun writeU32(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }
}
