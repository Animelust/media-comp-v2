package com.example.mediacompressor.codec

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class IsoBmffMetadataReaderTest {
    @Test fun readsPrimaryItemNclxAndIccAndDetectsGainMapAuxiliaryProperty() {
        val icc = byteArrayOf(1, 2, 3, 4)
        val colrNclx = box("colr", "nclx".toByteArray() + byteArrayOf(9, 16, 9, 0x80.toByte()))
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

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = payload.size + 8
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(),
            (size ushr 8).toByte(), size.toByte()) + type.toByteArray() + payload
    }
}
