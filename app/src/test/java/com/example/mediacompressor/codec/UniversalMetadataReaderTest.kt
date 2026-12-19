package com.example.mediacompressor.codec

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.*
import org.junit.Test

class UniversalMetadataReaderTest {
    @Test fun readsPngExifIccXmpAndCicp() {
        val exif = byteArrayOf(0x49, 0x49, 0x2A, 0, 8, 0, 0, 0)
        val icc = "test-profile".toByteArray()
        val compressed = ByteArrayOutputStream().also { out -> DeflaterOutputStream(out).use { it.write(icc) } }.toByteArray()
        val xmp = "<x:xmpmeta><hdrgm:Version>1.0</hdrgm:Version></x:xmpmeta>".toByteArray()
        val itxt = "XML:com.adobe.xmp\u0000".toByteArray() + byteArrayOf(0, 0) +
            byteArrayOf(0) + byteArrayOf(0) + xmp
        val png = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            pngChunk("eXIf", exif)
            pngChunk("iCCP", "profile\u0000".toByteArray() + byteArrayOf(0) + compressed)
            pngChunk("iTXt", itxt)
            pngChunk("cICP", byteArrayOf(9, 16, 9, 1))
            pngChunk("IEND", byteArrayOf())
        }.toByteArray()

        val result = UniversalMetadataReader.read(png.inputStream())
        assertEquals(SourceImageFormat.PNG, result.sourceFormat)
        assertArrayEquals(exif, result.exifTiff)
        assertArrayEquals(icc, result.iccProfile)
        assertArrayEquals(xmp, result.xmp)
        assertEquals(16, result.hdr.cicpTransfer)
        assertEquals(true, result.hdr.fullRange)
        assertTrue(result.hdr.hasGainMap)
    }

    @Test fun ignoresPngMetadataChunkWithInvalidCrc() {
        val exif = byteArrayOf(0x49, 0x49, 0x2A, 0, 8, 0, 0, 0)
        val png = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            pngChunk("eXIf", exif)
            pngChunk("IEND", byteArrayOf())
        }.toByteArray()
        // Signature + chunk length + type + payload, then the 4-byte CRC.
        val crcOffset = 8 + 4 + 4 + exif.size
        png[crcOffset] = (png[crcOffset].toInt() xor 0x01).toByte()

        val result = UniversalMetadataReader.read(png.inputStream())

        assertNull(result.exifTiff)
        assertTrue(result.warnings.any { it.contains("invalid CRC") })
    }

    @Test fun rejectsMalformedPngXmpInternationalTextFields() {
        val keyword = "XML:com.adobe.xmp\\u0000".toByteArray()
        val xmp = "<x:xmpmeta/>".toByteArray()
        val missingLanguageTerminator = keyword + byteArrayOf(0, 0) + "en-US".toByteArray() + xmp
        val invalidCompressionFlag = keyword + byteArrayOf(2, 0, 0, 0, 0) + xmp

        fun readPacket(packet: ByteArray): ContainerMetadata {
            val png = ByteArrayOutputStream().apply {
                write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
                pngChunk("iTXt", packet)
                pngChunk("IEND", byteArrayOf())
            }.toByteArray()
            return UniversalMetadataReader.read(png.inputStream())
        }

        val missingTerminatorResult = readPacket(missingLanguageTerminator)
        assertNull(missingTerminatorResult.xmp)
        assertTrue(missingTerminatorResult.warnings.any { it.contains("iTXt language") })

        val invalidFlagResult = readPacket(invalidCompressionFlag)
        assertNull(invalidFlagResult.xmp)
        assertTrue(invalidFlagResult.warnings.any { it.contains("compression settings") })
    }

    @Test fun readsWebpExifIccAndXmp() {
        val exif = byteArrayOf(0x49, 0x49, 0x2A, 0, 8, 0, 0, 0)
        val icc = byteArrayOf(1, 2, 3)
        val xmp = "<x:xmpmeta><hdrgm:Version>1.0</hdrgm:Version></x:xmpmeta>".toByteArray()
        val chunks = ByteArrayOutputStream().apply {
            chunk("EXIF", exif)
            chunk("ICCP", icc)
            chunk("XMP ", xmp)
        }.toByteArray()
        val webp = ByteArrayOutputStream().apply {
            write("RIFF".toByteArray())
            write(le32(4 + chunks.size))
            write("WEBP".toByteArray())
            write(chunks)
        }.toByteArray()

        val result = UniversalMetadataReader.read(webp.inputStream())
        assertEquals(SourceImageFormat.WEBP, result.sourceFormat)
        assertArrayEquals(exif, result.exifTiff)
        assertArrayEquals(icc, result.iccProfile)
        assertArrayEquals(xmp, result.xmp)
        assertTrue(result.hdr.hasGainMap)
    }

    @Test fun identifiesIsoBmffWithoutPretendingMetadataWasExtracted() {
        val ftyp = byteArrayOf(0,0,0,20) + "ftyp".toByteArray() + "avif".toByteArray() + byteArrayOf(0,0,0,0)
        val result = UniversalMetadataReader.read(ftyp.inputStream())
        assertEquals(SourceImageFormat.AVIF, result.sourceFormat)
        assertNull(result.exifTiff)
        assertTrue(result.warnings.any { it.contains("ISO-BMFF") })
    }

    private fun ByteArrayOutputStream.pngChunk(type: String, data: ByteArray) {
        write(byteArrayOf((data.size ushr 24).toByte(), (data.size ushr 16).toByte(), (data.size ushr 8).toByte(), data.size.toByte()))
        write(type.toByteArray())
        write(data)
        val crc = CRC32().apply { update(type.toByteArray()); update(data) }.value.toInt()
        write(byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte()))
    }
    private fun ByteArrayOutputStream.chunk(type: String, data: ByteArray) {
        write(type.toByteArray()); write(le32(data.size)); write(data)
        if ((data.size and 1) != 0) write(0)
    }
    private fun ByteArrayOutputStream.chunk(type: String, data: ByteArray, unused: Unit = Unit) = chunk(type, data)
    private fun le32(v: Int) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())
}
