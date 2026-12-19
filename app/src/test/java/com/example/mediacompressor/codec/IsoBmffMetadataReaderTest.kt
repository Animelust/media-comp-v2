package com.example.mediacompressor.codec

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class IsoBmffMetadataReaderTest {
    @Test fun readsPrimaryItemNclxAndIccAndDetectsGainMapAuxiliaryProperty() {
        val icc = byteArrayOf(1, 2, 3, 4)
        val colrNclx = box("colr", "nclx".toByteArray() + byteArrayOf(0, 9, 0, 16, 0, 9, 0x80.toByte()))
        val colrIcc = box("colr", "prof".toByteArray() + icc)
        val auxc = box("auxC", byteArrayOf(0, 0, 0, 0) + "urn:com:apple:photo:2020:aux:hdrgainmap\u0000".toByteArray())
        val ipco = box("ipco", colrNclx + colrIcc + auxc)
        val pitm = box("pitm", byteArrayOf(0, 0, 0, 0, 0, 1))
        // Primary item 1 references nclx + ICC; auxiliary item 2 references auxC.
        val ipma = box("ipma", byteArrayOf(
            0,0,0,0, 0,0,0,2,
            0,1, 2,1,2,
            0,2, 1,3
        ))
        // auxl: auxiliary item 2 points to primary/master item 1.
        val auxl = box("auxl", byteArrayOf(0,2, 0,1, 0,1))
        val iref = box("iref", byteArrayOf(0,0,0,0) + auxl)
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + ipco + ipma + iref)
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val file = ftyp + meta

        val result = UniversalMetadataReader.read(file.inputStream())
        assertEquals(SourceImageFormat.AVIF, result.sourceFormat)
        assertEquals(9, result.hdr.cicpPrimaries)
        assertEquals(16, result.hdr.cicpTransfer)
        assertEquals(9, result.hdr.cicpMatrix)
        assertEquals(true, result.hdr.fullRange)
        assertArrayEquals(icc, result.iccProfile)
        assertTrue(result.hdr.hasGainMap)
    }

    @Test fun readsPrimaryItemClliAndMasteringDisplayMetadata() {
        val nclx = box("colr", "nclx".toByteArray() + byteArrayOf(0, 9, 0, 16, 0, 9, 0x80.toByte()))
        val clli = box("clli", byteArrayOf(0x03, 0xE8.toByte(), 0x01, 0xF4.toByte()))
        val mdcvPayload = ByteArray(24).apply {
            repeat(8) { this[it * 2] = 0x20; this[it * 2 + 1] = 0 }
            putU32(16, 10_000_000)
            putU32(20, 500_000)
        }
        val mdcv = box("mdcv", mdcvPayload)
        val ipco = box("ipco", nclx + clli + mdcv)
        val pitm = box("pitm", byteArrayOf(0,0,0,0,0,1))
        val ipma = box("ipma", byteArrayOf(
            0,0,0,0, 0,0,0,1,
            0,1, 3,1,2,3,
        ))
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + ipco + ipma)
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())

        val result = UniversalMetadataReader.read((ftyp + meta).inputStream())

        assertEquals(1000, result.hdr.maxContentLightLevel)
        assertEquals(500, result.hdr.maxFrameAverageLightLevel)
        assertArrayEquals(mdcvPayload, result.hdr.masteringDisplayMetadata)
    }

    @Test fun detectsIso21496TmapItemWithoutAuxiliaryAuxCProperty() {
        val tmapInfe = box(
            "infe",
            byteArrayOf(2,0,0,0, 0,2, 0,0) + "tmap".toByteArray() + byteArrayOf(0),
        )
        val iinf = box("iinf", byteArrayOf(0,0,0,0, 0,1) + tmapInfe)
        val pitm = box("pitm", byteArrayOf(0,0,0,0,0,1))
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + iinf)
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())

        val result = UniversalMetadataReader.read((ftyp + meta).inputStream())

        assertTrue(result.hdr.hasGainMap)
    }

    @Test fun readsIccWhenPrimaryItemReferencesProfProperty() {
        val profile = byteArrayOf(10, 20, 30)
        val ipco = box("ipco", box("colr", "prof".toByteArray() + profile))
        val pitm = box("pitm", byteArrayOf(0,0,0,0,0,1))
        val ipma = box("ipma", byteArrayOf(0,0,0,0, 0,0,0,1, 0,1, 1,1))
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + ipco + ipma)
        val ftyp = box("ftyp", "heic".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val result = UniversalMetadataReader.read((ftyp + meta).inputStream())
        assertEquals(SourceImageFormat.HEIC, result.sourceFormat)
        assertArrayEquals(profile, result.iccProfile)
    }


    @Test fun ignoresUnrelatedGainMapAuxiliaryPropertyWithoutAuxlLinkToPrimary() {
        val auxc = box("auxC", byteArrayOf(0,0,0,0) + "urn:example:hdrgainmap".toByteArray())
        val ipco = box("ipco", auxc)
        val pitm = box("pitm", byteArrayOf(0,0,0,0,0,1))
        val ipma = box("ipma", byteArrayOf(0,0,0,0, 0,0,0,1, 0,1, 0))
        // Auxiliary item 2 points to item 3, not primary item 1.
        val auxl = box("auxl", byteArrayOf(0,2, 0,1, 0,3))
        val iref = box("iref", byteArrayOf(0,0,0,0) + auxl)
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + ipco + ipma + iref)
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val result = UniversalMetadataReader.read((ftyp + meta).inputStream())
        assertFalse(result.hdr.hasGainMap)
    }


    @Test fun identifiesExifAndXmpItemsAndParsesTheirIlocExtents() {
        fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
        fun infe(id: Int, type: String, contentType: String? = null): ByteArray =
            box("infe", byteArrayOf(2,0,0,0, (id ushr 8).toByte(), id.toByte(), 0,0) +
                type.toByteArray() + byteArrayOf(0) +
                (contentType?.toByteArray()?.plus(byteArrayOf(0)) ?: byteArrayOf()))
        val iinf = box("iinf", byteArrayOf(0,0,0,0, 0,2) + infe(10, "Exif") + infe(11, "mime", "application/rdf+xml"))
        fun location(id: Int, offset: Long, length: Long): ByteArray =
            byteArrayOf((id ushr 8).toByte(), id.toByte(), 0,0, 0,0,0,0, 0,1) +
                u32(offset) + u32(length)
        val iloc = box("iloc", byteArrayOf(0,0,0,0, 0x44,0x40, 0,2) +
            location(10, 100, 32) + location(11, 200, 48))
        val meta = box("meta", byteArrayOf(0,0,0,0) + iinf + iloc)
        val ftyp = box("ftyp", "heic".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val result = UniversalMetadataReader.read((ftyp + meta).inputStream())
        assertTrue(result.warnings.any { it.contains("item 10 identified (Exif) with 1 extent") })
        assertTrue(result.warnings.any { it.contains("item 11 identified (mime) with 1 extent") })
        assertFalse(result.warnings.any { it.contains("No HEIF/AVIF Exif or XMP") })
    }

    @Test fun rejectsUnsupportedIlocFieldWidthsWithoutCrashing() {
        val iloc = box("iloc", byteArrayOf(0,1,0,0, 0x24,0x40, 0,0))
        val meta = box("meta", byteArrayOf(0,0,0,0) + iloc)
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val result = UniversalMetadataReader.read((ftyp + meta).inputStream())
        assertTrue(result.warnings.any { it.contains("iloc item locations") })
    }

    private fun ByteArray.putU32(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = payload.size + 8
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(),
            (size ushr 8).toByte(), size.toByte()) + type.toByteArray() + payload
    }
}
