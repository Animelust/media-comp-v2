package com.example.mediacompressor.codec

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Metadata carried by JPEG APP segments. Payloads are retained byte-for-byte; EXIF orientation
 * is reset because ImageDecoder applies it to the decoded pixels before encoding.
 */
data class ImageMetadata(
    val exifTiff: ByteArray? = null,
    val iccProfile: ByteArray? = null,
    val xmp: ByteArray? = null,
) {
    val hasHdrGainMap: Boolean get() = xmp?.toString(Charsets.UTF_8)?.let {
        it.contains("hdrgm:", ignoreCase = true) || it.contains("GainMap", ignoreCase = true)
    } == true

    companion object {
        /** Reads only JPEG header segments; the compressed pixel stream is never buffered. */
        private const val MAX_HEADER_BYTES = 32L * 1024 * 1024
        private const val MAX_SEGMENTS = 4096

        fun fromJpeg(input: InputStream): ImageMetadata {
            var exif: ByteArray? = null
            var xmp: ByteArray? = null
            val iccParts = sortedMapOf<Int, ByteArray>()
            var iccTotal = 0
            val stream = DataInputStream(BufferedInputStream(input))
            try {
                if (stream.readUnsignedShort() != 0xFFD8) return ImageMetadata()
                var headerBytes = 2L
                var segments = 0
                while (segments++ < MAX_SEGMENTS && headerBytes < MAX_HEADER_BYTES) {
                    var prefix = stream.read()
                    if (prefix >= 0) headerBytes++
                    while (prefix >= 0 && prefix != 0xFF && headerBytes < MAX_HEADER_BYTES) {
                        prefix = stream.read()
                        if (prefix >= 0) headerBytes++
                    }
                    if (prefix < 0 || headerBytes >= MAX_HEADER_BYTES) break
                    var marker = stream.read()
                    if (marker >= 0) headerBytes++
                    while (marker == 0xFF && headerBytes < MAX_HEADER_BYTES) {
                        marker = stream.read()
                        if (marker >= 0) headerBytes++
                    }
                    if (marker < 0 || marker == 0xDA || marker == 0xD9) break
                    if (marker == 0x01 || marker in 0xD0..0xD7) continue
                    if (headerBytes + 2 > MAX_HEADER_BYTES) break
                    val length = stream.readUnsignedShort() - 2
                    headerBytes += 2
                    if (length < 0 || headerBytes + length > MAX_HEADER_BYTES) break
                    val payload = ByteArray(length)
                    stream.readFully(payload)
                    headerBytes += length

                    if (marker == 0xE1 && payload.startsWith(EXIF_ID) && exif == null) {
                        exif = ExifUtil.withOrientationReset(payload.copyOfRange(EXIF_ID.size, payload.size))
                    } else if (marker == 0xE1 && payload.startsWith(XMP_ID) && xmp == null) {
                        xmp = payload.copyOfRange(XMP_ID.size, payload.size)
                    } else if (marker == 0xE2 && payload.startsWith(ICC_ID) && payload.size >= ICC_ID.size + 2) {
                        val sequence = payload[ICC_ID.size].toInt() and 0xFF
                        val total = payload[ICC_ID.size + 1].toInt() and 0xFF
                        if (sequence in 1..total && total > 0 && (iccTotal == 0 || iccTotal == total)) {
                            iccTotal = total
                            iccParts[sequence] = payload.copyOfRange(ICC_ID.size + 2, payload.size)
                        }
                    }
                }
            } catch (_: IOException) {
                // A truncated header yields only metadata segments that were read completely.
            }

            val icc = if (iccTotal > 0 && iccParts.size == iccTotal) {
                ByteArrayOutputStream().apply { for (i in 1..iccTotal) write(iccParts.getValue(i)) }.toByteArray()
            } else null
            return ImageMetadata(exif, icc, xmp)
        }

        private val EXIF_ID = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0)
        private val XMP_ID = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        private val ICC_ID = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)
        private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
            size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
    }
}

/** Conservative thread policy: leave capacity for Android's UI and system work. */
object EncoderThreadPolicy {
    fun recommended(availableProcessors: Int, thermalStatus: Int = 0): Int {
        val cores = availableProcessors.coerceAtLeast(1)
        val thermalLimit = when (thermalStatus) {
            4, 5 -> 1 // severe / critical
            3 -> 2    // moderate
            else -> Int.MAX_VALUE
        }
        return minOf((cores - 1).coerceAtLeast(1), 8, thermalLimit).coerceAtLeast(1)
    }
}
