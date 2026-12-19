package com.example.mediacompressor.codec

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ImageMetadataTest {
    @Test
    fun collectsExifXmpAndOutOfOrderIccChunks() {
        val exif = byteArrayOf(0x49, 0x49, 0x2A, 0, 8, 0, 0, 0)
        val icc1 = byteArrayOf(1, 2, 3)
        val icc2 = byteArrayOf(4, 5)
        val xmp = "<x:xmpmeta/>".toByteArray()
        val jpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            segment(0xE2, "ICC_PROFILE\u0000".toByteArray() + byteArrayOf(2, 2) + icc2)
            segment(0xE1, byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0) + exif)
            segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000".toByteArray() + xmp)
            segment(0xE2, "ICC_PROFILE\u0000".toByteArray() + byteArrayOf(1, 2) + icc1)
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
        }.toByteArray()

        val metadata = ImageMetadata.fromJpeg(jpeg.inputStream())

        assertArrayEquals(exif, metadata.exifTiff)
        assertArrayEquals(icc1 + icc2, metadata.iccProfile)
        assertArrayEquals(xmp, metadata.xmp)
    }

    @Test
    fun ignoresIncompleteIccProfile() {
        val jpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            segment(0xE2, "ICC_PROFILE\u0000".toByteArray() + byteArrayOf(1, 2, 9))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
        }.toByteArray()

        assertEquals(null, ImageMetadata.fromJpeg(jpeg.inputStream()).iccProfile)
    }

    @Test
    fun threadPolicyLeavesHeadroomAndBacksOffWhenHot() {
        assertEquals(7, EncoderThreadPolicy.recommended(8, 0))
        assertEquals(2, EncoderThreadPolicy.recommended(8, 3))
        assertEquals(1, EncoderThreadPolicy.recommended(8, 4))
        assertEquals(1, EncoderThreadPolicy.recommended(1, 0))
    }

    private fun ByteArrayOutputStream.segment(marker: Int, payload: ByteArray) {
        write(0xFF)
        write(marker)
        val length = payload.size + 2
        write((length shr 8) and 0xFF)
        write(length and 0xFF)
        write(payload)
    }
}
