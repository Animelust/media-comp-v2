package com.example.mediacompressor.codec

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.InputStream
import java.util.zip.InflaterInputStream
import java.util.zip.CRC32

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
    val maxContentLightLevel: Int? = null,
    val maxFrameAverageLightLevel: Int? = null,
    val masteringDisplayMetadata: ByteArray? = null,
    val hasGainMap: Boolean = false,
)

data class AuxiliaryMetadata(val type: String, val payload: ByteArray)

/**
 * Bounded, header-only metadata reader for common still-image containers.
 *
 * JPEG delegates to the existing APP-segment parser. PNG and WebP chunks are parsed directly.
 * HEIF/AVIF parsing reads the bounded meta box, primary-item property associations, ICC/nclx
 * colour properties, and gain-map auxiliary type markers. Exif/XMP item extents are not yet read.
 */
object UniversalMetadataReader {
    private const val MAX_METADATA_BYTES = 32 * 1024 * 1024
    private const val MAX_CHUNKS = 100_000

    /** Reads HEIF/AVIF from a seekable descriptor so iloc extents can address mdat/idat safely. */
    internal fun readSeekable(source: SeekableImageSource): ContainerMetadata {
        require(source.size >= 12) { "Source is too short for an ISO-BMFF ftyp box." }
        val prefix = source.readAt(0, minOf(32L, source.size).toInt())
        require(String(prefix, 4, 4, Charsets.US_ASCII) == "ftyp") {
            "Seekable metadata path currently accepts ISO-BMFF HEIF/AVIF only."
        }
        val brands = String(prefix, 8, prefix.size - 8, Charsets.US_ASCII)
        val format = if (brands.contains("avif") || brands.contains("avis")) SourceImageFormat.AVIF else SourceImageFormat.HEIC
        return IsoBmffSeekableMetadataReader.read(source, format)
    }

    fun read(input: InputStream): ContainerMetadata {
        val markable = input.markSupported()
        if (markable) input.mark(32)
        val prefixBuffer = ByteArray(32)
        var prefixLength = 0
        while (prefixLength < prefixBuffer.size) {
            val count = input.read(prefixBuffer, prefixLength, prefixBuffer.size - prefixLength)
            if (count < 0) break
            if (count == 0) continue
            prefixLength += count
        }
        val prefix = prefixBuffer.copyOf(prefixLength)
        if (markable) input.reset()
        if (prefix.size >= 2 && prefix[0] == 0xFF.toByte() && prefix[1] == 0xD8.toByte()) {
            return ImageMetadata.fromJpeg(if (markable) input else java.io.SequenceInputStream(ByteArrayInputStream(prefix), input))
                .let { ContainerMetadata(SourceImageFormat.JPEG, it.exifTiff, it.iccProfile, it.xmp,
                    hdr = HdrSignalling(hasGainMap = it.hasHdrGainMap)) }
        }
        if (prefix.size >= 8 && prefix.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) {
            val stream = if (markable) input else java.io.SequenceInputStream(ByteArrayInputStream(prefix), input)
            return readPng(stream)
        }
        if (prefix.size >= 12 && prefix.copyOfRange(0, 4).contentEquals("RIFF".toByteArray()) &&
            prefix.copyOfRange(8, 12).contentEquals("WEBP".toByteArray())) {
            val stream = if (markable) input else java.io.SequenceInputStream(ByteArrayInputStream(prefix), input)
            return readWebp(stream)
        }
        if (prefix.size >= 12 && prefix.copyOfRange(4, 8).contentEquals("ftyp".toByteArray())) {
            val brands = prefix.copyOfRange(8, minOf(prefix.size, 32)).toString(Charsets.US_ASCII)
            val avif = brands.contains("avif") || brands.contains("avis")
            val format = if (avif) SourceImageFormat.AVIF else SourceImageFormat.HEIC
            val stream = if (markable) input else java.io.SequenceInputStream(ByteArrayInputStream(prefix), input)
            return IsoBmffMetadataReader.read(stream, format)
        }
        return ContainerMetadata(SourceImageFormat.UNKNOWN, warnings = listOf("Unrecognized image container."))
    }

    private fun readPng(input: InputStream): ContainerMetadata {
        val d = DataInputStream(input)
        val signature = ByteArray(8)
        try { d.readFully(signature) } catch (_: Exception) {
            return ContainerMetadata(SourceImageFormat.PNG, warnings = listOf("Truncated PNG signature."))
        }
        var exif: ByteArray? = null
        var icc: ByteArray? = null
        var xmp: ByteArray? = null
        var hdr = HdrSignalling()
        var totalMetadata = 0L
        var chunks = 0
        val warnings = mutableListOf<String>()
        while (chunks++ < MAX_CHUNKS) {
            val length = try { d.readInt().toLong() and 0xFFFF_FFFFL } catch (_: Exception) { break }
            val type = ByteArray(4)
            try { d.readFully(type) } catch (_: Exception) { warnings += "Truncated PNG chunk header."; break }
            val name = String(type, Charsets.US_ASCII)
            // Metadata chunks are expected before IDAT. Never allocate or buffer compressed image pixels.
            if (name == "IDAT" || name == "IEND") break
            val isMetadata = name == "eXIf" || name == "iCCP" || name == "iTXt" || name == "cICP"
            if (!isMetadata) {
                if (!skipFully(d, length)) { warnings += "Truncated PNG chunk payload."; break }
                try { d.readInt() } catch (_: Exception) { warnings += "Missing PNG CRC."; break }
                continue
            }
            if (length > MAX_METADATA_BYTES || totalMetadata + length > MAX_METADATA_BYTES) {
                warnings += "PNG metadata scan stopped at the 32 MiB safety limit."
                break
            }
            totalMetadata += length
            val data = ByteArray(length.toInt())
            try { d.readFully(data) } catch (_: Exception) { warnings += "Truncated PNG metadata chunk."; break }
            val storedCrc = try {
                d.readInt()
            } catch (_: Exception) {
                warnings += "Missing PNG CRC."
                break
            }
            val actualCrc = CRC32().apply {
                update(type)
                update(data)
            }.value.toInt()
            if (storedCrc != actualCrc) {
                warnings += "PNG metadata chunk $name has an invalid CRC and was ignored."
                continue
            }
            when (name) {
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
            }
        }
        if (chunks > MAX_CHUNKS) warnings += "PNG chunk count exceeded the safety limit."
        return ContainerMetadata(SourceImageFormat.PNG, exif, icc, xmp, hdr = hdr.copy(hasGainMap = hasGainMapXmp(xmp)), warnings = warnings)
    }

    private fun parsePngInternationalText(data: ByteArray, warnings: MutableList<String>): ByteArray? {
        var p = "XML:com.adobe.xmp".length + 1
        if (p + 2 > data.size) {
            warnings += "Malformed PNG XMP iTXt chunk."
            return null
        }
        val compressionFlag = data[p++].toInt() and 255
        val method = data[p++].toInt() and 255
        if (compressionFlag !in 0..1 || method != 0) {
            warnings += "Unsupported PNG XMP iTXt compression settings."
            return null
        }

        fun skipNullTerminatedField(): Boolean {
            while (p < data.size) {
                if (data[p++].toInt() == 0) return true
            }
            return false
        }
        if (!skipNullTerminatedField() || !skipNullTerminatedField()) {
            warnings += "Malformed PNG XMP iTXt language or translated-keyword field."
            return null
        }

        val payload = data.copyOfRange(p, data.size)
        if (compressionFlag == 0) return payload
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
        var totalMetadata = 0L
        val warnings = mutableListOf<String>()
        while (remaining >= 8 && chunks++ < MAX_CHUNKS) {
            val type = ByteArray(4)
            try { d.readFully(type) } catch (_: Exception) { break }
            val sizeBytes = ByteArray(4)
            try { d.readFully(sizeBytes) } catch (_: Exception) { break }
            val size = (sizeBytes[0].toLong() and 255) or ((sizeBytes[1].toLong() and 255) shl 8) or
                ((sizeBytes[2].toLong() and 255) shl 16) or ((sizeBytes[3].toLong() and 255) shl 24)
            remaining -= 8
            if (size > remaining) { warnings += "Invalid WebP chunk length."; break }
            val name = String(type, Charsets.US_ASCII)
            val isMetadata = name == "EXIF" || name == "ICCP" || name == "XMP "
            if (isMetadata && size > MAX_METADATA_BYTES) {
                warnings += "WebP metadata chunk exceeds the 32 MiB safety limit."
                break
            }
            if (isMetadata) {
                if (totalMetadata + size > MAX_METADATA_BYTES) {
                    warnings += "WebP metadata scan stopped at the 32 MiB safety limit."
                    break
                }
                totalMetadata += size
                val bytes = ByteArray(size.toInt())
                try { d.readFully(bytes) } catch (_: Exception) { warnings += "Truncated WebP metadata chunk."; break }
                when (name) {
                    "EXIF" -> if (exif == null) exif = if (bytes.startsWith(byteArrayOf(0x45,0x78,0x69,0x66,0,0))) ExifUtil.withOrientationReset(bytes.copyOfRange(6, bytes.size)) else ExifUtil.withOrientationReset(bytes)
                    "ICCP" -> if (icc == null) icc = bytes
                    "XMP " -> if (xmp == null) xmp = bytes
                }
            } else if (!skipFully(d, size)) {
                warnings += "Truncated WebP chunk payload."
                break
            }
            remaining -= size
            if ((size and 1L) != 0L) {
                if (d.read() < 0) { warnings += "Missing WebP chunk padding byte."; break }
                remaining--
            }
        }
        return ContainerMetadata(SourceImageFormat.WEBP, exif, icc, xmp,
            hdr = HdrSignalling(hasGainMap = hasGainMapXmp(xmp)),
            warnings = warnings)
    }

    private fun hasGainMapXmp(xmp: ByteArray?): Boolean {
        val packet = xmp?.toString(Charsets.UTF_8) ?: return false
        return packet.contains("hdrgm:", ignoreCase = true) ||
            packet.contains("GainMap", ignoreCase = true) ||
            packet.contains("HasExtendedXMP", ignoreCase = true)
    }

    private fun skipFully(input: InputStream, length: Long): Boolean {
        var remaining = length
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped > 0L) remaining -= skipped
            else {
                if (input.read() < 0) return false
                remaining--
            }
        }
        return true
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
