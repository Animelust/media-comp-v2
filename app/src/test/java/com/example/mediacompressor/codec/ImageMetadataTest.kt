package com.example.mediacompressor.codec

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
    fun assemblesOutOfOrderExtendedXmpChunksReferencedByStandardPacket() {
        val extended = extendedXmpPacket("1.0")
        val guid = md5Guid(extended)
        val split = extended.size / 2
        val standard = standardXmpPacket(guid)
        val jpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000".toByteArray() + standard)
            segment(0xE1, extendedSegment(guid, extended.size, split, extended.copyOfRange(split, extended.size)))
            segment(0xE1, extendedSegment(guid, extended.size, 0, extended.copyOfRange(0, split)))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
        }.toByteArray()

        val metadata = ImageMetadata.fromJpeg(jpeg.inputStream())

        val merged = metadata.xmp?.toString(Charsets.UTF_8).orEmpty()
        assertTrue(merged.contains("dc:title"))
        assertTrue(merged.contains("hdrgm:Version"))
        assertTrue(!merged.contains("HasExtendedXMP"))
        assertTrue(metadata.hasHdrGainMap)
    }

    @Test
    fun fallsBackToStandardXmpWhenExtendedPacketIsIncomplete() {
        val extended = extendedXmpPacket("incomplete")
        val guid = md5Guid(extended)
        val standard = standardXmpPacket(guid)
        val jpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000".toByteArray() + standard)
            segment(0xE1, extendedSegment(guid, extended.size + 20, 0, extended))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
        }.toByteArray()

        val metadata = ImageMetadata.fromJpeg(jpeg.inputStream())
        assertArrayEquals(standard, metadata.xmp)
        assertTrue(metadata.hasHdrGainMap)
    }

    @Test
    fun rejectsCompleteExtendedXmpWithIncorrectGuidHash() {
        val expected = extendedXmpPacket("expected")
        val actual = extendedXmpPacket("imposter")
        assertEquals(expected.size, actual.size)
        val guid = md5Guid(expected)
        val standard = standardXmpPacket(guid)
        val jpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000".toByteArray() + standard)
            segment(0xE1, extendedSegment(guid, actual.size, 0, actual))
            write(byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
        }.toByteArray()

        val metadata = ImageMetadata.fromJpeg(jpeg.inputStream())
        assertArrayEquals(standard, metadata.xmp)
        assertTrue(metadata.hasHdrGainMap)
    }

    @Test
    fun rejectsJpegIccChunksWithInvalidSequenceOrInconsistentTotals() {
        val id = "ICC_PROFILE\u0000".toByteArray()
        fun parse(vararg chunks: ByteArray): ByteArray? {
            val jpeg = ByteArrayOutputStream().apply {
                write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
                chunks.forEach { segment(0xE2, it) }
                write(byteArrayOf(0xFF.toByte(), 0xDA.toByte()))
            }.toByteArray()
            return ImageMetadata.fromJpeg(jpeg.inputStream()).iccProfile
        }

        assertEquals(null, parse(id + byteArrayOf(0, 1) + byteArrayOf(1)))
        assertEquals(null, parse(
            id + byteArrayOf(1, 2) + byteArrayOf(1),
            id + byteArrayOf(2, 3) + byteArrayOf(2),
        ))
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
    fun rejectsDuplicateJpegIccChunkSequence() {
        val id = "ICC_PROFILE\u0000".toByteArray()
        val jpeg = ByteArrayOutputStream().apply {
            write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            segment(0xE2, id + byteArrayOf(1, 2) + byteArrayOf(1, 2))
            segment(0xE2, id + byteArrayOf(1, 2) + byteArrayOf(9, 9))
            segment(0xE2, id + byteArrayOf(2, 2) + byteArrayOf(3, 4))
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

    private fun standardXmpPacket(guid: String): ByteArray = """
        <?xpacket begin="" id="W5M0MpCehiHzreSzNTczkc9d"?>
        <x:xmpmeta xmlns:x="adobe:ns:meta/"
            xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
            xmlns:xmpNote="http://ns.adobe.com/xmp/note/"
            xmlns:dc="http://purl.org/dc/elements/1.1/">
          <rdf:RDF>
            <rdf:Description rdf:about="" xmpNote:HasExtendedXMP="$guid">
              <dc:title>Standard metadata</dc:title>
            </rdf:Description>
          </rdf:RDF>
        </x:xmpmeta>
        <?xpacket end="w"?>
    """.trimIndent().toByteArray()

    private fun extendedXmpPacket(version: String): ByteArray = """
        <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"
            xmlns:hdrgm="http://ns.adobe.com/hdr-gain-map/1.0/">
          <rdf:Description rdf:about="">
            <hdrgm:Version>$version</hdrgm:Version>
          </rdf:Description>
        </rdf:RDF>
    """.trimIndent().toByteArray()

    private fun md5Guid(data: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(data)
        val digits = "0123456789ABCDEF"
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                append(digits[value ushr 4])
                append(digits[value and 0x0F])
            }
        }
    }

    private fun extendedSegment(guid: String, totalLength: Int, offset: Int, bytes: ByteArray): ByteArray =
        "http://ns.adobe.com/xmp/extension/\u0000".toByteArray() +
            guid.toByteArray(Charsets.US_ASCII) + u32(totalLength) + u32(offset) + bytes

    private fun u32(value: Int): ByteArray = byteArrayOf(
        (value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte(),
    )

    private fun ByteArrayOutputStream.segment(marker: Int, payload: ByteArray) {
        write(0xFF)
        write(marker)
        val length = payload.size + 2
        write((length shr 8) and 0xFF)
        write(length and 0xFF)
        write(payload)
    }
}
