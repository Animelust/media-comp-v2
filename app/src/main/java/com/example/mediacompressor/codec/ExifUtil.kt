package com.example.mediacompressor.codec

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/** Minimal EXIF plumbing so camera metadata survives conversion. */
object ExifUtil {

    /** Returns the Exif payload of a JPEG starting at the TIFF header ("II*\0" / "MM\0*"), or null. */
    fun extractFromJpeg(input: InputStream): ByteArray? {
        val ins = DataInputStream(BufferedInputStream(input))
        try {
            if (ins.readUnsignedShort() != 0xFFD8) return null
            while (true) {
                val b = ins.read()
                if (b < 0) return null
                if (b != 0xFF) continue
                var marker = ins.read()
                while (marker == 0xFF) marker = ins.read()
                if (marker < 0 || marker == 0xDA || marker == 0xD9) return null // SOS / EOI: no EXIF before pixels
                if (marker == 0x01 || marker in 0xD0..0xD8) continue            // markers without a length
                val len = ins.readUnsignedShort() - 2
                if (len < 0) return null
                val data = ByteArray(len)
                ins.readFully(data)
                if (marker == 0xE1 && isExifHeader(data)) return data.copyOfRange(6, len)
            }
        } catch (_: IOException) {
            return null
        }
    }

    private fun isExifHeader(d: ByteArray) =
        d.size > 8 && d[0] == 'E'.code.toByte() && d[1] == 'x'.code.toByte() &&
            d[2] == 'i'.code.toByte() && d[3] == 'f'.code.toByte() && d[4] == 0.toByte() && d[5] == 0.toByte()

    /**
     * The decoder has already rotated the pixels according to the Orientation tag, so the tag must be
     * reset to 1 or viewers would rotate the image a second time.
     */
    fun withOrientationReset(tiff: ByteArray): ByteArray {
        if (tiff.size < 8) return tiff
        val littleEndian = when {
            tiff[0] == 'I'.code.toByte() && tiff[1] == 'I'.code.toByte() -> true
            tiff[0] == 'M'.code.toByte() && tiff[1] == 'M'.code.toByte() -> false
            else -> return tiff
        }

        fun u16(o: Int): Int {
            val a = tiff[o].toInt() and 0xFF
            val b = tiff[o + 1].toInt() and 0xFF
            return if (littleEndian) a or (b shl 8) else (a shl 8) or b
        }

        fun u32(o: Int): Long {
            var v = 0L
            for (i in 0 until 4) {
                val byte = tiff[if (littleEndian) o + 3 - i else o + i].toLong() and 0xFF
                v = (v shl 8) or byte
            }
            return v
        }

        if (u16(2) != 42) return tiff // TIFF magic number.
        val ifd = u32(4)
        if (ifd < 8L || ifd > tiff.size.toLong() - 2L) return tiff
        val ifdOffset = ifd.toInt()
        val count = u16(ifdOffset)
        val out = tiff.copyOf()
        for (i in 0 until count) {
            val entryLong = ifd + 2L + i.toLong() * 12L
            if (entryLong > tiff.size.toLong() - 12L) break
            val entry = entryLong.toInt()
            if (u16(entry) == 0x0112) {
                // Only rewrite the standard inline Orientation SHORT with one value.
                // Other types/counts may use an offset or a different representation.
                if (u16(entry + 2) != 3 || u32(entry + 4) != 1L) return tiff
                if (littleEndian) {
                    out[entry + 8] = 1
                    out[entry + 9] = 0
                } else {
                    out[entry + 8] = 0
                    out[entry + 9] = 1
                }
                break
            }
        }
        return out
    }
}
