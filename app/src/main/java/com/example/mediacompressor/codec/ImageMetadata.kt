package com.example.mediacompressor.codec

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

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
        it.contains("hdrgm:", ignoreCase = true) ||
            it.contains("GainMap", ignoreCase = true) ||
            it.contains("HasExtendedXMP", ignoreCase = true)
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
            var iccInvalid = false
            val extendedXmp = mutableMapOf<String, ExtendedXmpSet>()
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
                    } else if (marker == 0xE1 && payload.startsWith(XMP_EXT_ID)) {
                        parseExtendedXmpSegment(payload)?.let { segment ->
                            val set = extendedXmp.getOrPut(segment.guid) { ExtendedXmpSet(segment.totalLength) }
                            set.add(segment.totalLength, segment.offset, segment.bytes)
                        }
                    } else if (marker == 0xE2 && payload.startsWith(ICC_ID)) {
                        if (payload.size < ICC_ID.size + 2) {
                            iccInvalid = true
                        } else {
                            val sequence = payload[ICC_ID.size].toInt() and 0xFF
                            val total = payload[ICC_ID.size + 1].toInt() and 0xFF
                            if (sequence !in 1..total || total == 0 ||
                                (iccTotal != 0 && iccTotal != total)) {
                                iccInvalid = true
                            } else {
                                iccTotal = total
                                if (iccParts.put(sequence, payload.copyOfRange(ICC_ID.size + 2, payload.size)) != null) {
                                    iccInvalid = true
                                }
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // A truncated header yields only metadata segments that were read completely.
            }

            val icc = if (!iccInvalid && iccTotal > 0 && iccParts.size == iccTotal) {
                ByteArrayOutputStream().apply { for (i in 1..iccTotal) write(iccParts.getValue(i)) }.toByteArray()
            } else null
            val extendedGuid = xmp?.toString(Charsets.UTF_8)
                ?.let { EXTENDED_XMP_GUID.find(it)?.groupValues?.get(1)?.uppercase() }
            val completeExtendedXmp = extendedGuid?.let { guid -> extendedXmp[guid]?.assemble(guid) }
            val mergedXmp = completeExtendedXmp?.let { XmpPacketMerger.merge(xmp, it) }
            return ImageMetadata(exif, icc, mergedXmp ?: xmp)
        }

        private const val MAX_EXTENDED_XMP_BYTES = 16 * 1024 * 1024
        private const val HEX = "0123456789ABCDEF"
        private val EXIF_ID = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0)
        private val XMP_ID = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        private val XMP_EXT_ID = "http://ns.adobe.com/xmp/extension/\u0000".toByteArray(Charsets.US_ASCII)
        private val EXTENDED_XMP_GUID = Regex("""HasExtendedXMP\s*=\s*["']([0-9A-Fa-f]{32})["']""")
        private val ICC_ID = "ICC_PROFILE\u0000".toByteArray(Charsets.US_ASCII)

        private data class ExtendedXmpSet(val totalLength: Int) {
            private val chunks = sortedMapOf<Int, ByteArray>()
            private var invalid = false

            fun add(declaredLength: Int, offset: Int, bytes: ByteArray) {
                if (declaredLength != totalLength || offset < 0 || bytes.isEmpty() ||
                    offset > totalLength || bytes.size > totalLength - offset) {
                    invalid = true
                    return
                }
                val previous = chunks[offset]
                if (previous != null && !previous.contentEquals(bytes)) invalid = true
                else chunks[offset] = bytes
            }

            fun assemble(expectedGuid: String): ByteArray? {
                if (invalid) return null
                val result = ByteArray(totalLength)
                var expectedOffset = 0
                for ((offset, bytes) in chunks) {
                    if (offset != expectedOffset || bytes.isEmpty() || bytes.size > totalLength - expectedOffset) return null
                    System.arraycopy(bytes, 0, result, offset, bytes.size)
                    expectedOffset += bytes.size
                }
                if (expectedOffset != totalLength) return null
                // Adobe's HasExtendedXMP GUID is the uppercase MD5 of the complete packet.
                val digest = MessageDigest.getInstance("MD5").digest(result)
                val hex = buildString(digest.size * 2) {
                    for (byte in digest) {
                        val value = byte.toInt() and 0xFF
                        append(HEX[value ushr 4])
                        append(HEX[value and 0x0F])
                    }
                }
                return result.takeIf { hex == expectedGuid }
            }
        }

        private fun parseExtendedXmpSegment(payload: ByteArray): ExtendedXmpSegment? {
            val headerEnd = XMP_EXT_ID.size
            if (payload.size < headerEnd + 40) return null
            val guid = String(payload, headerEnd, 32, Charsets.US_ASCII).uppercase()
            if (!guid.matches(Regex("[0-9A-F]{32}"))) return null
            val totalLength = readU32(payload, headerEnd + 32)
            val offset = readU32(payload, headerEnd + 36)
            if (totalLength <= 0L || totalLength > MAX_EXTENDED_XMP_BYTES.toLong() || offset > totalLength) return null
            val bytes = payload.copyOfRange(headerEnd + 40, payload.size)
            if (bytes.isEmpty() || bytes.size.toLong() > totalLength - offset) return null
            return ExtendedXmpSegment(guid, totalLength.toInt(), offset.toInt(), bytes)
        }

        private fun readU32(data: ByteArray, offset: Int): Long =
            ((data[offset].toLong() and 0xFF) shl 24) or
                ((data[offset + 1].toLong() and 0xFF) shl 16) or
                ((data[offset + 2].toLong() and 0xFF) shl 8) or
                (data[offset + 3].toLong() and 0xFF)

        private data class ExtendedXmpSegment(val guid: String, val totalLength: Int, val offset: Int, val bytes: ByteArray)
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
