package com.example.mediacompressor.codec

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.util.zip.InflaterInputStream

/**
 * Format-neutral metadata result. Raw payloads are retained only when their container encoding
 * is understood; container-specific wrappers must never be copied into another codec unchanged.
 */
data class ContainerMetadata(
    val sourceFormat: SourceImageFormat,
    val exifTiff: ByteArray? = null,
    val iccProfile: ByteArray? = null,
    val xmp: ByteArray? = null,
    val orientation: Int? = null,
    val hdr: HdrSignalling = HdrSignalling(),
    val auxiliaryItems: List<AuxiliaryMetadata> = emptyList(),
    val warnings: List<String> = emptyList(),
)

enum class SourceImageFormat { JPEG, PNG, WEBP, HEIC, AVIF, UNKNOWN }

data class HdrSignalling(
    val cicpPrimaries: Int? = null,
    val cicpTransfer: Int? = null,
    val cicpMatrix: Int? = null,
    val fullRange: Boolean? = null,
    val hasGainMap: Boolean = false,
)

data class AuxiliaryMetadata(val type: String, val payload: ByteArray)

/**
 * Bounded, header-only metadata reader for common still-image containers.
 *
 * JPEG delegates to the existing APP-segment parser. PNG and WebP chunks are parsed directly.
 * HEIF/AVIF brands are identified, but item-property/iloc/iref traversal is deliberately not
 * guessed: callers receive an explicit warning until a complete ISO-BMFF item reader is present.
 */
object UniversalMetadataReader {
    private const val MAX_METADATA_BYTES = 32 * 1024 * 1024
    private const val MAX_CHUNKS = 100_000

    fun read(input: InputStream): ContainerMetadata {
        val prefix = input.markSupported().let {
            if (it) {
                input.mark(32)
                val p = ByteArray(32)
                val n = input.read(p)
                input.reset()
                if (n < 0) byteArrayOf() else p.copyOf(n)
            } else {
                // A pushback wrapper keeps the sniffed bytes in front of the original stream.
                val p = ByteArray(32)
                val n = input.read(p)
                if (n < 0) byteArrayOf() else p.copyOf(n)
            }
        }
        if (prefix.size >= 2 && prefix[0] == 0xFF.toByte() && prefix[1] == 0xD8.toByte()) {
            return ImageMetadata.fromJpeg(if (input.markSupported()) input else java.io.SequenceInputStream(ByteArrayInputStream(prefix), input))
                .let { ContainerMetadata(SourceImageFormat.JPEG, it.exifTiff, it.iccProfile, it.xmp,
                    hdr = HdrSignalling(hasGainMap = it.hasHdrGainMap)) }
        }
        if (prefix.size >= 8 && prefix.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) {
            val stream = if (input.markSupported()) input else java.io.SequenceInputStream(ByteArrayInputStream(prefix), input)
            return readPng(stream)
        }
        if (prefix.size >= 12 && prefix.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            prefix.copyOfRange(8, 12).contentEquals("WEBP".toByteArray())) {
            val stream = if (input.markSupported()) input else java.io.SequenceInputStream(ByteArrayInputStream(prefix), input)
            return readWebp(stream)
        }
        if (prefix.size >= 12 && prefix.copyOfRange(4, 8).contentEquals("ftyp".toByteArray())) {
            val brands = prefix.copyOfRange(8, minOf(prefix.size, 32)).toString(Charsets.US_ASCII)
            val avif = brands.contains("avif") || brands.contains("avis")
            val format = if (avif) SourceImageFormat.AVIF else SourceImageFormat.HEIC
            return ContainerMetadata(format, warnings = listOf(
                "ISO-BMFF container detected. EXIF/XMP/ICC and HDR item properties require complete meta/iloc/iref/iprp parsing; no container metadata was copied."
            ))
        }
        return ContainerMetadata(SourceImageFormat.UNKNOWN, warnings = listOf("Unrecognized image container."))
    }

    private fun readPng(input: InputStream): ContainerMetadata {
        val d = DataInputStream(input)
        d.skipBytes(8)
        var exif: ByteArray? = null
        var icc: ByteArray? = null
        var xmp: ByteArray? = null
        var hdr = HdrSignalling()
        var total = 0L
        var chunks = 0
        val warnings = mutableListOf<String>()
        while (chunks++ < MAX_CHUNKS) {
            val length = try { d.readInt().toLong() and 0xFFFF_FFFFL } catch (_: Exception) { break }
            val type = ByteArray(4)
            try { d.readFully(type) } catch (_: Exception) { break }
            if (length > MAX_METADATA_BYTES || total + length > MAX_METADATA_BYTES) {
                warnings += "PNG metadata scan stopped at the 32 MiB safety limit."
                break
            }
            total += length
            val data = ByteArray(length.toInt())
            try { d.readFully(data) } catch (_: Exception) { warnings += "Truncated PNG chunk."; break }
            try { d.readInt() } catch (_: Exception) { warnings += "Missing PNG CRC."; break }
            when (String(type, Charsets.US_ASCII)) {
                "eXIf" -> if (exif == null) exif = ExifUtil.withOrientationReset(data)
                "iCCP" -> if (icc == null) {
                    val zero = data.indexOf(0)
                    if (zero >= 0 && zero + 2 <= data.size && data[zero + 1].toInt() == 0) {
                        icc = inflate(data.copyOfRange(zero + 2, data.size), warnings)
                    } else warnings += "Malformed PNG iCCP chunk."
                }
                "iTXt" -> if (xmp == null && data.startsWith("XML:com.adobe.xmp\u0000".toByteArray())) {
                    xmp = parsePngInternationalText(data, warnings)
                }
                "cICP" -> if (data.size >= 4) hdr = HdrSignalling(
                    cicpPrimaries = data[0].toInt() and 255,
                    cicpTransfer = data[1].toInt() and 255,
                    cicpMatrix = data[2].toInt() and 255,
                    fullRange = (data[3].toInt() and 255) == 1
                )
                "IEND" -> break
            }
        }
        return ContainerMetadata(SourceImageFormat.PNG, exif, icc, xmp, hdr = hdr, warnings = warnings)
    }

    private fun parsePngInternationalText(data: ByteArray, warnings: MutableList<String>): ByteArray? {
        var p = "XML:com.adobe.xmp".length + 1
        if (p + 2 > data.size) return null
        val compressed = data[p++].toInt() != 0
        val method = data[p++].toInt() and 255
        while (p < data.size && data[p++] != 0.toByte()) { }
        while (p < data.size && data[p++] != 0.toByte()) { } // language tag
        while (p < data.size && data[p++] != 0.toByte()) { } // translated keyword
        if (p > data.size) return null
        val payload = data.copyOfRange(p, data.size)
        if (!compressed) return payload
        if (method != 0) { warnings += "Unsupported PNG iTXt compression method."; return null }
        return inflate(payload, warnings)
    }

    private fun readWebp(input: InputStream): ContainerMetadata {
        val d = DataInputStream(input)
        val header = ByteArray(12)
        try { d.readFully(header) } catch (_: Exception) { return ContainerMetadata(SourceImageFormat.WEBP, warnings = listOf("Truncated WebP header.")) }
        val riffSize = (header[4].toLong() and 255) or ((header[5].toLong() and 255) shl 8) or
            ((header[6].toLong() and 255) shl 16) or ((header[7].toLong() and 255) shl 24)
        var remaining = (riffSize - 4).coerceAtLeast(0)
        var exif: ByteArray? = null
        var icc: ByteArray? = null
        var xmp: ByteArray? = null
        var chunks = 0
        val warnings = mutableListOf<String>()
        while (remaining >= 8 && chunks++ < MAX_CHUNKS) {
            val type = ByteArray(4)
            try { d.readFully(type) } catch (_: Exception) { break }
            val sizeBytes = ByteArray(4)
            try { d.readFully(sizeBytes) } catch (_: Exception) { break }
            val size = (sizeBytes[0].toLong() and 255) or ((sizeBytes[1].toLong() and 255) shl 8) or
                ((sizeBytes[2].toLong() and 255) shl 16) or ((sizeBytes[3].toLong() and 255) shl 24)
            remaining -= 8
            if (size > MAX_METADATA_BYTES || size > remaining) { warnings += "Invalid or oversized WebP chunk."; break }
            val name = String(type, Charsets.US_ASCII)
            if (name == "EXIF" || name == "ICCP" || name == "XMP ") {
                val bytes = ByteArray(size.toInt())
                try { d.readFully(bytes) } catch (_: Exception) { warnings += "Truncated WebP metadata chunk."; break }
                when (name) {
                    "EXIF" -> if (exif == null) exif = if (bytes.startsWith(byteArrayOf(0x45,0x78,0x69,0x66,0,0))) ExifUtil.withOrientationReset(bytes.copyOfRange(6, bytes.size)) else ExifUtil.withOrientationReset(bytes)
                    "ICCP" -> if (icc == null) icc = bytes
                    "XMP " -> if (xmp == null) xmp = bytes
                }
            } else {
                var skip = size
                while (skip > 0) { val n = d.skipBytes(minOf(skip, 8192).toInt()); if (n <= 0) break; skip -= n }
            }
            if ((size and 1L) != 0L) { d.read(); remaining-- }
            remaining -= size
        }
        return ContainerMetadata(SourceImageFormat.WEBP, exif, icc, xmp,
            hdr = HdrSignalling(hasGainMap = xmp?.toString(Charsets.UTF_8)?.contains("hdrgm:", true) == true),
            warnings = warnings)
    }

    private fun inflate(bytes: ByteArray, warnings: MutableList<String>): ByteArray? = try {
        InflaterInputStream(ByteArrayInputStream(bytes)).use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                if (out.size().toLong() + n > MAX_METADATA_BYTES) throw IllegalArgumentException("inflated metadata too large")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        }
    } catch (_: Exception) {
        warnings += "Could not decompress embedded metadata."
        null
    }

    private fun ByteArray.startsWith(prefix: ByteArray): Boolean =
        size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
}
