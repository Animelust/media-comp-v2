package com.example.mediacompressor.codec

import java.io.DataInputStream
import java.io.InputStream

/**
 * Reads ISO-BMFF top-level boxes and the primary item's property associations.
 *
 * This first bounded pass extracts nclx CICP and ICC profiles from the primary item's colr
 * property and detects gain-map auxiliary item properties. It intentionally does not claim
 * extraction of Exif/XMP item payloads: those require resolving iloc extents (often in mdat),
 * construction methods, item references and potentially multiple extents.
 */
internal object IsoBmffMetadataReader {
    private const val MAX_META_BOX_BYTES = 32 * 1024 * 1024
    private const val MAX_TOP_LEVEL_BOXES = 100_000

    fun read(input: InputStream, format: SourceImageFormat): ContainerMetadata {
        val d = DataInputStream(input)
        val warnings = mutableListOf<String>()
        var count = 0
        while (count++ < MAX_TOP_LEVEL_BOXES) {
            val size32 = try { d.readInt().toLong() and 0xFFFF_FFFFL } catch (_: Exception) { break }
            val typeBytes = ByteArray(4)
            try { d.readFully(typeBytes) } catch (_: Exception) { break }
            val type = String(typeBytes, Charsets.US_ASCII)
            var headerSize = 8L
            val size = when (size32) {
                0L -> -1L // extends to EOF; no later top-level box
                1L -> {
                    headerSize = 16L
                    try { d.readLong() } catch (_: Exception) { -1L }
                }
                else -> size32
            }
            val payloadSize = if (size < 0) -1L else size - headerSize
            if (payloadSize < 0 && size != -1L) {
                warnings += "Invalid ISO-BMFF box size."
                break
            }
            if (type == "meta") {
                if (payloadSize < 4 || payloadSize > MAX_META_BOX_BYTES) {
                    warnings += "ISO-BMFF meta box is invalid or exceeds the 32 MiB metadata safety limit."
                    break
                }
                val bytes = ByteArray(payloadSize.toInt())
                try { d.readFully(bytes) } catch (_: Exception) {
                    warnings += "Truncated ISO-BMFF meta box."
                    break
                }
                return parseMeta(bytes, format, warnings)
            }
            if (payloadSize == -1L) break
            if (!skipFully(d, payloadSize)) {
                warnings += "Truncated ISO-BMFF top-level box."
                break
            }
        }
        warnings += "No readable ISO-BMFF meta box was found."
        return ContainerMetadata(format, warnings = warnings)
    }

    private fun parseMeta(bytes: ByteArray, format: SourceImageFormat, warnings: MutableList<String>): ContainerMetadata {
        val meta = BoxCursor(bytes)
        if (meta.remaining < 4) return ContainerMetadata(format, warnings = listOf("Truncated meta full-box header."))
        meta.skip(4) // version + flags
        var primaryId: Long? = null
        val propertyBoxes = mutableListOf<Pair<String, ByteArray>>()
        val associations = mutableMapOf<Long, MutableList<Int>>()
        val primaryAuxiliaryItems = linkedSetOf<Long>()
        val itemReferencePayloads = mutableListOf<ByteArray>()
        while (meta.remaining >= 8) {
            val box = meta.nextBox() ?: break
            when (box.type) {
                "pitm" -> primaryId = parsePrimaryItem(box.payload)
                "ipco" -> parsePropertyContainer(box.payload, propertyBoxes, warnings)
                "ipma" -> parseAssociations(box.payload, associations, warnings)
                "iref" -> itemReferencePayloads += box.payload
                // iloc/infe are intentionally deferred until bounded item-extent resolution exists.
            }
        }

        // Resolve after scanning all children; pitm and iref ordering is not significant.
        for (referencePayload in itemReferencePayloads) {
            parseItemReferences(referencePayload, primaryId, primaryAuxiliaryItems, warnings)
        }

        var icc: ByteArray? = null
        var hdr = HdrSignalling()
        var gainMap = false
        val selected = primaryId?.let { associations[it] }.orEmpty()
        for (index in selected) {
            if (index <= 0 || index > propertyBoxes.size) continue
            val (type, payload) = propertyBoxes[index - 1]
            when (type) {
                "colr" -> {
                    val parsed = parseColourProperty(payload)
                    if (parsed.first != null) icc = parsed.first
                    if (parsed.second != null) hdr = parsed.second!!
                }
                "auxC" -> {
                    val text = payload.toString(Charsets.US_ASCII)
                    if (text.contains("gainmap", true) || text.contains("gain-map", true) ||
                        text.contains("hdrgain", true)) gainMap = true
                }
            }
        }

        // auxl references point from an auxiliary item to its master image.
        for (auxiliaryId in primaryAuxiliaryItems) {
            for (index in associations[auxiliaryId].orEmpty()) {
                if (index <= 0 || index > propertyBoxes.size) continue
                val (type, payload) = propertyBoxes[index - 1]
                if (type != "auxC") continue
                val text = payload.toString(Charsets.US_ASCII)
                if (text.contains("gainmap", true) || text.contains("gain-map", true) ||
                    text.contains("hdrgain", true)) gainMap = true
            }
        }
        if (primaryId == null) warnings += "Primary item id (pitm) was not found; colour properties could not be associated reliably."
        warnings += "HEIF/AVIF Exif and XMP item payload extraction is not implemented; iloc extents and iref relationships are not copied."
        return ContainerMetadata(format, iccProfile = icc, hdr = hdr.copy(hasGainMap = gainMap), warnings = warnings)
    }

    /**
     * Parse iref auxiliary-to-master links. For auxl, from_item_ID is the
     * auxiliary image and each to_item_ID is its master image.
     */
    private fun parseItemReferences(
        payload: ByteArray,
        primaryItemId: Long?,
        primaryAuxiliaryItems: MutableSet<Long>,
        warnings: MutableList<String>
    ) {
        try {
            val c = BoxCursor(payload)
            val version = c.u8()
            c.skip(3)
            if (version !in 0..1) {
                warnings += "Unsupported iref version."
                return
            }
            while (c.remaining >= 8) {
                val reference = c.nextBox() ?: break
                if (reference.type != "auxl") continue
                val r = BoxCursor(reference.payload)
                val fromId = if (version == 0) r.u16().toLong() else r.u32()
                val count = r.u16()
                require(count <= 1024)
                repeat(count) {
                    val toId = if (version == 0) r.u16().toLong() else r.u32()
                    if (primaryItemId != null && toId == primaryItemId) primaryAuxiliaryItems += fromId
                }
            }
        } catch (_: Exception) {
            warnings += "Malformed or truncated iref auxiliary references."
        }
    }

    private fun parsePrimaryItem(payload: ByteArray): Long? = try {
        val c = BoxCursor(payload)
        val version = c.u8()
        c.skip(3)
        when (version) {
            0 -> c.u16().toLong()
            1, 2 -> c.u32()
            else -> null
        }
    } catch (_: Exception) { null }

    private fun parsePropertyContainer(payload: ByteArray, out: MutableList<Pair<String, ByteArray>>, warnings: MutableList<String>) {
        val c = BoxCursor(payload)
        while (c.remaining >= 8) {
            val box = c.nextBox() ?: break
            out += box.type to box.payload
            if (out.size > 4096) {
                warnings += "ISO-BMFF property count exceeded safety limit."
                return
            }
        }
    }

    private fun parseAssociations(payload: ByteArray, out: MutableMap<Long, MutableList<Int>>, warnings: MutableList<String>) {
        try {
            val c = BoxCursor(payload)
            val version = c.u8()
            val flags = c.u24()
            val wide = (flags and 1) != 0
            val count = c.u32().toInt()
            if (count !in 0..100_000) {
                warnings += "Invalid ipma entry count."
                return
            }
            repeat(count) {
                val itemId = if (version < 1) c.u16().toLong() else c.u32()
                val n = c.u8()
                repeat(n) {
                    val raw = if (wide) c.u16() else c.u8()
                    val index = if (wide) raw and 0x7FFF else raw and 0x7F
                    if (index != 0) out.getOrPut(itemId) { mutableListOf() }.add(index)
                }
            }
        } catch (_: Exception) {
            warnings += "Malformed or truncated ipma property associations."
        }
    }

    private fun parseColourProperty(payload: ByteArray): Pair<ByteArray?, HdrSignalling?> {
        if (payload.size < 4) return null to null
        val kind = payload.copyOfRange(0, 4).toString(Charsets.US_ASCII)
        return when (kind) {
            "prof", "rICC" -> null to null // caller handles profile below
            "nclx" -> if (payload.size >= 11) {
                val primaries = be16(payload, 4)
                val transfer = be16(payload, 6)
                val matrix = be16(payload, 8)
                val full = (payload[10].toInt() and 0x80) != 0
                null to HdrSignalling(primaries, transfer, matrix, full)
            } else null to null
            else -> null to null
        }.let { parsed ->
            if ((kind == "prof" || kind == "rICC") && payload.size > 4) payload.copyOfRange(4, payload.size) to null
            else parsed
        }
    }

    private fun be16(b: ByteArray, p: Int) = ((b[p].toInt() and 255) shl 8) or (b[p + 1].toInt() and 255)
    private fun skipFully(d: DataInputStream, amount: Long): Boolean {
        var left = amount
        while (left > 0) {
            val n = d.skip(left)
            if (n > 0) left -= n
            else if (d.read() < 0) return false else left--
        }
        return true
    }

    private data class ChildBox(val type: String, val payload: ByteArray)
    private class BoxCursor(private val bytes: ByteArray) {
        private var p = 0
        val remaining get() = bytes.size - p
        fun u8(): Int { require(remaining >= 1); return bytes[p++].toInt() and 255 }
        fun u16(): Int = (u8() shl 8) or u8()
        fun u24(): Int = (u8() shl 16) or (u8() shl 8) or u8()
        fun u32(): Long = (u8().toLong() shl 24) or (u8().toLong() shl 16) or (u8().toLong() shl 8) or u8().toLong()
        fun skip(n: Int) { require(n >= 0 && n <= remaining); p += n }
        fun nextBox(): ChildBox? {
            if (remaining < 8) return null
            val size32 = u32()
            val type = String(bytes.copyOfRange(p, p + 4), Charsets.US_ASCII)
            p += 4
            val header = if (size32 == 1L) 16 else 8
            val size = if (size32 == 1L) {
                require(remaining >= 8)
                var v = 0L
                repeat(8) { v = (v shl 8) or u8().toLong() }
                v
            } else size32
            val payloadLength = if (size32 == 0L) remaining else size - header
            require(payloadLength >= 0 && payloadLength <= remaining && payloadLength <= MAX_META_BOX_BYTES)
            val result = bytes.copyOfRange(p, p + payloadLength.toInt())
            p += payloadLength.toInt()
            return ChildBox(type, result)
        }
    }
}
