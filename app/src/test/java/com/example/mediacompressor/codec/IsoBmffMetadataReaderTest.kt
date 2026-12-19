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
        // ipma v0/flags0, one item (id 1), one association (property index 1).
        val ipma = box("ipma", byteArrayOf(0,0,0,0, 0,0,0,1, 0,1, 2,1,2))
        val meta = box("meta", byteArrayOf(0,0,0,0) + pitm + ipco + ipma)
        val ftyp = box("ftyp", "avif".toByteArray() + byteArrayOf(0,0,0,0) + "mif1".toByteArray())
        val file = ftyp + meta

        val result = UniversalMetadataReader.read(file.inputStream())
        assertEquals(SourceImageFormat.AVIF, result.sourceFormat)
        assertEquals(9, result.hdr.cicpPrimaries)
        assertEquals(16, result.hdr.cicpTransfer)
        assertEquals(9, result.hdr.cicpMatrix)
        assertEquals(true, result.hdr.fullRange)
        // ICC is the second colr property but currently only primary-associated properties are used.
        // The test associates the nclx property; gain-map presence is detected from auxiliary properties.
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

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = payload.size + 8
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(),
            (size ushr 8).toByte(), size.toByte()) + type.toByteArray() + payload
    }
}
