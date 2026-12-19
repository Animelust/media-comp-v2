package com.example.mediacompressor.codec

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.junit.Assert.*
import org.junit.Test

class IsoBmffSeekableMetadataReaderTest {
    @Test fun extractsOnlyPrimaryAssociatedExifAndXmpItemsFromMdat() {
        val tiff = byteArrayOf(0x49, 0x49, 0x2a, 0, 8, 0, 0, 0, 0, 0)
        val xmp = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"></x:xmpmeta>".toByteArray()
        val exifItem = byteArrayOf(0, 0, 0, 0) + tiff
        val payload = exifItem + xmp

        fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
        fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun box(type: String, data: ByteArray): ByteArray = u32((data.size + 8).toLong()) + type.toByteArray() + data
        fun infe(id: Int, type: String, mime: String? = null): ByteArray =
            box("infe", byteArrayOf(2,0,0,0) + u16(id) + byteArrayOf(0,0) +
                type.toByteArray() + byteArrayOf(0) + (mime?.toByteArray()?.plus(byteArrayOf(0)) ?: byteArrayOf()))
        val pitm = box("pitm", byteArrayOf(0,0,0,0) + u16(1))
        val iinf = box("iinf", byteArrayOf(0,0,0,0) + u16(2) +
            infe(10, "Exif") + infe(11, "mime", "application/rdf+xml"))
        val iref = box("iref", byteArrayOf(0,0,0,0) +
            box("cdsc", u16(10) + u16(1) + u16(1)) +
            box("cdsc", u16(11) + u16(1) + u16(1)))

        fun iloc(exifOffset: Long, xmpOffset: Long): ByteArray {
            fun item(id: Int, offset: Long, length: Long) =
                u16(id) + u16(0) + u16(0) + u32(0) + u16(1) + u32(offset) + u32(length)
            return box("iloc", byteArrayOf(1,0,0,0, 0x44,0x40) + u16(2) +
                item(10, exifOffset, exifItem.size.toLong()) +
                item(11, xmpOffset, xmp.size.toLong()))
        }

        fun meta(exifOffset: Long, xmpOffset: Long) =
            box("meta", byteArrayOf(0,0,0,0) + pitm + iinf + iloc(exifOffset, xmpOffset) + iref)
        val ftyp = box("ftyp", "heic".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val firstMeta = meta(0, 0)
        val mdatPayloadStart = ftyp.size + firstMeta.size + 8L
        val finalMeta = meta(mdatPayloadStart, mdatPayloadStart + exifItem.size)
        assertEquals(firstMeta.size, finalMeta.size)
        val fileBytes = ftyp + finalMeta + box("mdat", payload)

        val file = Files.createTempFile("heif-metadata", ".heic")
        try {
            Files.write(file, fileBytes)
            FileChannel.open(file, StandardOpenOption.READ).use { channel ->
                val result = UniversalMetadataReader.readSeekable(SeekableImageSource(channel))
                assertEquals(SourceImageFormat.HEIC, result.sourceFormat)
                assertArrayEquals(tiff, result.exifTiff)
                assertArrayEquals(xmp, result.xmp)
                assertTrue(result.warnings.isEmpty())
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun doesNotCopyMetadataItemsWithoutCdscAssociation() {
        val xmp = "<xmp/>".toByteArray()
        fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
        fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun box(type: String, data: ByteArray) = u32((data.size + 8).toLong()) + type.toByteArray() + data
        val pitm = box("pitm", byteArrayOf(0,0,0,0) + u16(1))
        val infe = box("infe", byteArrayOf(2,0,0,0) + u16(2) + byteArrayOf(0,0) +
            "mime".toByteArray() + byteArrayOf(0) + "application/rdf+xml".toByteArray() + byteArrayOf(0))
        val iinf = box("iinf", byteArrayOf(0,0,0,0) + u16(1) + infe)
        val placeholderIloc = box("iloc", byteArrayOf(1,0,0,0,0x44,0x40) + u16(1) +
            u16(2) + u16(0) + u16(0) + u32(0) + u16(1) + u32(0) + u32(xmp.size.toLong()))
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val firstMeta = box("meta", byteArrayOf(0,0,0,0) + pitm + iinf + placeholderIloc)
        val dataOffset = ftyp.size + firstMeta.size + 8L
        val iloc = box("iloc", byteArrayOf(1,0,0,0,0x44,0x40) + u16(1) +
            u16(2) + u16(0) + u16(0) + u32(0) + u16(1) + u32(dataOffset) + u32(xmp.size.toLong()))
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + iinf + iloc)
        val bytes = ftyp + meta + box("mdat", xmp)
        val file = Files.createTempFile("heif-unlinked", ".avif")
        try {
            Files.write(file, bytes)
            FileChannel.open(file, StandardOpenOption.READ).use { channel ->
                val result = UniversalMetadataReader.readSeekable(SeekableImageSource(channel))
                assertNull(result.xmp)
                assertTrue(result.warnings.any { it.contains("not linked to the primary image") })
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }
    @Test fun readsPrimaryItemClliAndMasteringDisplayMetadata() {
        fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
        fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun box(type: String, data: ByteArray) = u32((data.size + 8).toLong()) + type.toByteArray() + data
        val pitm = box("pitm", byteArrayOf(0,0,0,0) + u16(1))
        val nclx = box("colr", "nclx".toByteArray() + byteArrayOf(0,9,0,16,0,9,0x80.toByte()))
        val clli = box("clli", byteArrayOf(0x03,0xE8.toByte(),0x01,0xF4.toByte()))
        val mdcvPayload = ByteArray(24).apply {
            repeat(8) { this[it * 2] = 0x20; this[it * 2 + 1] = 0 }
            putU32(16, 10_000_000)
            putU32(20, 500_000)
        }
        val mdcv = box("mdcv", mdcvPayload)
        val ipco = box("ipco", nclx + clli + mdcv)
        val ipma = box("ipma", byteArrayOf(0,0,0,0, 0,0,0,1, 0,1, 3,1,2,3))
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + ipco + ipma)
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val file = Files.createTempFile("avif-hdr-static", ".avif")
        try {
            Files.write(file, ftyp + meta)
            FileChannel.open(file, StandardOpenOption.READ).use { channel ->
                val result = UniversalMetadataReader.readSeekable(SeekableImageSource(channel))
                assertEquals(1000, result.hdr.maxContentLightLevel)
                assertEquals(500, result.hdr.maxFrameAverageLightLevel)
                assertArrayEquals(mdcvPayload, result.hdr.masteringDisplayMetadata)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    private fun ByteArray.putU32(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }

    @Test fun detectsIso21496TmapItemWithoutAuxiliaryAuxCProperty() {
        fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
        fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun box(type: String, data: ByteArray) = u32((data.size + 8).toLong()) + type.toByteArray() + data
        val pitm = box("pitm", byteArrayOf(0,0,0,0) + u16(1))
        val tmap = box("infe", byteArrayOf(2,0,0,0) + u16(2) + byteArrayOf(0,0) +
            "tmap".toByteArray() + byteArrayOf(0))
        val iinf = box("iinf", byteArrayOf(0,0,0,0) + u16(1) + tmap)
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + iinf)
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val fileBytes = ftyp + meta
        val file = Files.createTempFile("heif-tmap", ".avif")
        try {
            Files.write(file, fileBytes)
            FileChannel.open(file, StandardOpenOption.READ).use { channel ->
                val result = UniversalMetadataReader.readSeekable(SeekableImageSource(channel))
                assertTrue(result.hdr.hasGainMap)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun extractsXmpFromIdatUsingConstructionMethodOne() {
        val xmp = "<xmp>idat</xmp>".toByteArray()
        fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())
        fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun box(type: String, data: ByteArray) = u32((data.size + 8).toLong()) + type.toByteArray() + data
        val pitm = box("pitm", byteArrayOf(0,0,0,0) + u16(1))
        val infe = box("infe", byteArrayOf(2,0,0,0) + u16(2) + byteArrayOf(0,0) +
            "mime".toByteArray() + byteArrayOf(0) + "application/rdf+xml".toByteArray() + byteArrayOf(0))
        val iinf = box("iinf", byteArrayOf(0,0,0,0) + u16(1) + infe)
        val iloc = box("iloc", byteArrayOf(1,0,0,0,0x44,0x40) + u16(1) +
            u16(2) + u16(1) + u16(0) + u32(0) + u16(1) + u32(0) + u32(xmp.size.toLong()))
        val iref = box("iref", byteArrayOf(0,0,0,0) + box("cdsc", u16(2) + u16(1) + u16(1)))
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + iinf + iloc + iref + box("idat", xmp))
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val file = Files.createTempFile("avif-idat", ".avif")
        try {
            Files.write(file, ftyp + meta)
            FileChannel.open(file, StandardOpenOption.READ).use { channel ->
                val result = UniversalMetadataReader.readSeekable(SeekableImageSource(channel))
                assertArrayEquals(xmp, result.xmp)
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

}
