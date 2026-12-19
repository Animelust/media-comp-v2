package com.example.mediacompressor.codec

/**
 * Seekable ISO-BMFF reader used when Android exposes a real file descriptor.
 * It resolves only metadata items explicitly associated with the primary item by cdsc.
 */
internal object IsoBmffSeekableMetadataReader {
    private const val MAX_META_BYTES = 32 * 1024 * 1024
    private const val MAX_TOP_LEVEL_BOXES = 100_000

    fun read(source: SeekableImageSource, format: SourceImageFormat): ContainerMetadata {
        val warnings = mutableListOf<String>()
        val media = mutableListOf<IsoBmffItemExtentResolver.Range>()
        var metaBytes: ByteArray? = null
        var metaOffset = -1L
        var pos = 0L
        var count = 0
        try {
            while (pos < source.size && count++ < MAX_TOP_LEVEL_BOXES) {
                require(source.size - pos >= 8) { "Truncated top-level ISO-BMFF box header." }
                val head = source.readAt(pos, 8)
                val size32 = u32(head, 0)
                val type = String(head, 4, 4, Charsets.US_ASCII)
                var header = 8L
                val size = when (size32) {
                    0L -> source.size - pos
                    1L -> {
                        require(source.size - pos >= 16)
                        header = 16
                        source.readAt(pos + 8, 8).let { u64(it, 0) }
                    }
                    else -> size32
                }
                require(size >= header)
                val end = Math.addExact(pos, size)
                require(end <= source.size)
                val payloadOffset = Math.addExact(pos, header)
                val payloadLength = size - header
                when (type) {
                    "meta" -> {
                        require(payloadLength in 4..MAX_META_BYTES.toLong())
                        metaBytes = source.readAt(payloadOffset, payloadLength.toInt())
                        metaOffset = payloadOffset
                    }
                    "mdat" -> if (payloadLength > 0) media += IsoBmffItemExtentResolver.Range(payloadOffset, payloadLength)
                }
                pos = end
                if (size32 == 0L) break
            }
        } catch (e: Exception) {
            warnings += "Could not safely scan ISO-BMFF top-level boxes: ${e.message ?: "invalid box"}"
            return ContainerMetadata(format, warnings = warnings)
        }
        if (count > MAX_TOP_LEVEL_BOXES) warnings += "ISO-BMFF top-level box count exceeded the safety limit."
        val bytes = metaBytes ?: return ContainerMetadata(format, warnings = warnings + "No readable ISO-BMFF meta box was found.")
        return parseMeta(source, bytes, metaOffset, media, format, warnings)
    }

    private fun parseMeta(
        source: SeekableImageSource,
        bytes: ByteArray,
        absolutePayloadOffset: Long,
        mdatRanges: List<IsoBmffItemExtentResolver.Range>,
        format: SourceImageFormat,
        warnings: MutableList<String>,
    ): ContainerMetadata {
        val c = Cursor(bytes)
        c.skip(4) // meta FullBox
        var primary: Long? = null
        val infos = linkedMapOf<Long, Info>()
        val locations = linkedMapOf<Long, IsoBmffItemExtentResolver.Location>()
        val references = mutableListOf<Ref>()
        val properties = mutableListOf<Pair<String, ByteArray>>()
        val associations = mutableMapOf<Long, MutableList<Int>>()
        var idat: IsoBmffItemExtentResolver.Range? = null

        while (c.remaining >= 8) {
            val start = c.position
            val box = c.box() ?: break
            when (box.type) {
                "pitm" -> primary = parsePitm(box.data)
                "iinf" -> parseIinf(box.data, infos, warnings)
                "iloc" -> parseIloc(box.data, locations, warnings)
                "iref" -> references += parseIref(box.data, warnings)
                "ipco" -> parseIpco(box.data, properties, warnings)
                "ipma" -> parseIpma(box.data, associations, warnings)
                "idat" -> {
                    val absolute = Math.addExact(absolutePayloadOffset, start.toLong() + box.headerBytes)
                    idat = IsoBmffItemExtentResolver.Range(absolute, box.data.size.toLong())
                }
            }
        }

        var icc: ByteArray? = null
        var hdr = HdrSignalling()
        var gainMap = infos.values.any { it.type == "tmap" }
        for (index in primary?.let { associations[it] }.orEmpty()) {
            if (index !in 1..properties.size) continue
            val (kind, data) = properties[index - 1]
            if (kind == "colr" && data.size >= 4) {
                when (String(data, 0, 4, Charsets.US_ASCII)) {
                    "prof", "rICC" -> if (data.size > 4) icc = data.copyOfRange(4, data.size)
                    "nclx" -> if (data.size >= 11) hdr = hdr.copy(
                        cicpPrimaries = be16(data, 4),
                        cicpTransfer = be16(data, 6),
                        cicpMatrix = be16(data, 8),
                        fullRange = (data[10].toInt() and 0x80) != 0,
                    )
                }
            }
        }

        for (index in primary?.let { associations[it] }.orEmpty()) {
            val property = properties.getOrNull(index - 1) ?: continue
            when (property.first) {
                "clli" -> if (property.second.size == 4) {
                    hdr = hdr.copy(
                        maxContentLightLevel = be16(property.second, 0),
                        maxFrameAverageLightLevel = be16(property.second, 2),
                    )
                } else if (property.second.isNotEmpty()) {
                    warnings += "Ignoring malformed CLLI property with " + property.second.size + " bytes."
                }
                "mdcv" -> if (property.second.size == 24) {
                    hdr = hdr.copy(masteringDisplayMetadata = property.second.copyOf())
                } else if (property.second.isNotEmpty()) {
                    warnings += "Ignoring malformed mastering-display property with " + property.second.size + " bytes."
                }
            }
        }

        fun isGainMapAuxC(data: ByteArray): Boolean {
            val value = data.toString(Charsets.US_ASCII)
            return value.contains("gainmap", true) || value.contains("gain-map", true) ||
                value.contains("hdrgain", true) || value.contains("21496", true)
        }
        for (index in primary?.let { associations[it] }.orEmpty()) {
            val prop = properties.getOrNull(index - 1) ?: continue
            if (prop.first == "auxC" && isGainMapAuxC(prop.second)) gainMap = true
        }
        val linkedAux = references.filter { it.type == "auxl" && it.to == primary }.map { it.from }.toSet()
        for (aux in linkedAux) {
            for (index in associations[aux].orEmpty()) {
                val prop = properties.getOrNull(index - 1) ?: continue
                if (prop.first == "auxC" && isGainMapAuxC(prop.second)) gainMap = true
            }
        }

        val metadataItems = infos.values.filter {
            it.type == "Exif" || (it.type == "mime" && it.contentType == "application/rdf+xml")
        }
        val associated = metadataItems.filter { item ->
            references.any { it.type == "cdsc" && it.from == item.id && it.to == primary }
        }
        if (metadataItems.isNotEmpty() && associated.isEmpty()) {
            warnings += "Exif/XMP items exist, but they are not linked to the primary image by cdsc; they were not copied."
        }
        var exif: ByteArray? = null
        var xmp: ByteArray? = null
        for (item in associated) {
            val loc = locations[item.id]
            if (loc == null) {
                warnings += "Associated metadata item ${item.id} has no iloc entry."
                continue
            }
            try {
                val payload = IsoBmffItemExtentResolver.extract(source, loc, mdatRanges, idat)
                if (item.type == "Exif" && exif == null) {
                    require(payload.size >= 6) { "HEIF Exif item is too short." }
                    val offset = u32(payload, 0)
                    val tiffStart = Math.addExact(4L, offset)
                    require(tiffStart <= payload.size - 2L) { "HEIF Exif TIFF offset is outside the item." }
                    val tiff = payload.copyOfRange(tiffStart.toInt(), payload.size)
                    require((tiff[0] == 'I'.code.toByte() && tiff[1] == 'I'.code.toByte()) ||
                        (tiff[0] == 'M'.code.toByte() && tiff[1] == 'M'.code.toByte())) {
                        "HEIF Exif item does not point to a TIFF header."
                    }
                    exif = ExifUtil.withOrientationReset(tiff)
                } else if (item.type == "mime") {
                    require(payload.isNotEmpty()) { "XMP item is empty." }
                    if (xmp == null) xmp = payload
                    val xmpText = payload.toString(Charsets.UTF_8)
                    if (xmpText.contains("hdrgm:", true) || xmpText.contains("GainMap", true) ||
                        xmpText.contains("HasExtendedXMP", true)) gainMap = true
                }
            } catch (e: Exception) {
                warnings += "Could not extract associated metadata item ${item.id}: ${e.message ?: "invalid extent"}"
            }
        }
        if (metadataItems.isEmpty()) warnings += "No HEIF/AVIF Exif or XMP metadata item was identified in iinf."
        return ContainerMetadata(format, exifTiff = exif, iccProfile = icc, xmp = xmp,
            hdr = hdr.copy(hasGainMap = gainMap), warnings = warnings)
    }

    private data class Info(val id: Long, val type: String, val contentType: String?)
    private data class Ref(val type: String, val from: Long, val to: Long)
    private data class Box(val type: String, val data: ByteArray, val headerBytes: Int)

    private fun parsePitm(bytes: ByteArray): Long? = try {
        val c = Cursor(bytes); val v = c.u8(); c.skip(3)
        when (v) { 0 -> c.u16().toLong(); 1, 2 -> c.u32(); else -> null }
    } catch (_: Exception) { null }

    private fun parseIinf(bytes: ByteArray, out: MutableMap<Long, Info>, warnings: MutableList<String>) {
        try {
            val c = Cursor(bytes); val v = c.u8(); c.skip(3)
            val count = if (v == 0) c.u16() else c.u32().also { require(it <= 10_000) }.toInt()
            require(count <= 10_000)
            var parsed = 0
            while (c.remaining >= 8 && parsed < count) {
                val b = c.box() ?: break
                if (b.type != "infe") continue
                parsed++
                val i = Cursor(b.data); val iv = i.u8(); i.skip(3)
                if (iv !in 2..3) continue
                val id = if (iv == 2) i.u16().toLong() else i.u32()
                i.u16()
                val type = i.ascii4()
                i.cstring() // item name
                val content = if (type == "mime") i.cstring() else null
                out[id] = Info(id, type, content)
            }
            if (parsed != count) warnings += "iinf entry count did not match readable infe boxes."
        } catch (_: Exception) { warnings += "Malformed HEIF/AVIF iinf." }
    }

    private fun parseIloc(bytes: ByteArray, out: MutableMap<Long, IsoBmffItemExtentResolver.Location>, warnings: MutableList<String>) {
        try {
            val c = Cursor(bytes); val version = c.u8(); c.skip(3); require(version in 0..2)
            val a = c.u8(); val offsetSize = a ushr 4; val lengthSize = a and 15
            val b = c.u8(); val baseSize = b ushr 4; val indexSize = if (version == 1 || version == 2) b and 15 else 0
            require(listOf(offsetSize, lengthSize, baseSize, indexSize).all { it in listOf(0,4,8) })
            val count = if (version < 2) c.u16() else c.u32().also { require(it <= 10_000) }.toInt()
            require(count <= 10_000)
            repeat(count) {
                val id = if (version < 2) c.u16().toLong() else c.u32()
                val method = if (version == 1 || version == 2) c.u16() and 15 else 0
                val dataRef = c.u16(); val base = c.uintN(baseSize); val extentCount = c.u16()
                require(extentCount in 1..1024)
                val extents = ArrayList<IsoBmffItemExtentResolver.Extent>(extentCount)
                repeat(extentCount) {
                    val index = if (indexSize > 0) c.uintN(indexSize) else null
                    val offset = c.uintN(offsetSize); val length = c.uintN(lengthSize)
                    extents += IsoBmffItemExtentResolver.Extent(index, offset, length)
                }
                out[id] = IsoBmffItemExtentResolver.Location(method, dataRef, base, extents)
            }
        } catch (_: Exception) { warnings += "Malformed, unsupported, or oversized HEIF/AVIF iloc." }
    }

    private fun parseIref(bytes: ByteArray, warnings: MutableList<String>): List<Ref> {
        val out = mutableListOf<Ref>()
        try {
            val c = Cursor(bytes); val version = c.u8(); c.skip(3); require(version in 0..1)
            while (c.remaining >= 8) {
                val b = c.box() ?: break
                val r = Cursor(b.data)
                val from = if (version == 0) r.u16().toLong() else r.u32()
                val count = r.u16(); require(count <= 1024)
                repeat(count) {
                    val to = if (version == 0) r.u16().toLong() else r.u32()
                    out += Ref(b.type, from, to)
                }
            }
        } catch (_: Exception) { warnings += "Malformed HEIF/AVIF iref." }
        return out
    }

    private fun parseIpco(bytes: ByteArray, out: MutableList<Pair<String, ByteArray>>, warnings: MutableList<String>) {
        try {
            val c = Cursor(bytes)
            while (c.remaining >= 8) {
                val b = c.box() ?: break
                out += b.type to b.data
                require(out.size <= 4096)
            }
        } catch (_: Exception) { warnings += "Malformed or excessive ipco properties." }
    }

    private fun parseIpma(bytes: ByteArray, out: MutableMap<Long, MutableList<Int>>, warnings: MutableList<String>) {
        try {
            val c = Cursor(bytes); val version = c.u8(); val flags = c.u24()
            val wide = flags and 1 != 0; val count = c.u32(); require(count <= 100_000)
            repeat(count.toInt()) {
                val id = if (version < 1) c.u16().toLong() else c.u32()
                val n = c.u8()
                repeat(n) {
                    val raw = if (wide) c.u16() else c.u8()
                    val idx = if (wide) raw and 0x7fff else raw and 0x7f
                    if (idx != 0) out.getOrPut(id) { mutableListOf() } += idx
                }
            }
        } catch (_: Exception) { warnings += "Malformed ipma associations." }
    }

    private fun be16(b: ByteArray, p: Int) = ((b[p].toInt() and 255) shl 8) or (b[p + 1].toInt() and 255)
    private fun u32(b: ByteArray, p: Int): Long =
        (b[p].toLong() and 255) shl 24 or ((b[p+1].toLong() and 255) shl 16) or
            ((b[p+2].toLong() and 255) shl 8) or (b[p+3].toLong() and 255)
    private fun u64(b: ByteArray, p: Int): Long {
        var v = 0L
        repeat(8) { val n = b[p+it].toLong() and 255; require(v <= (Long.MAX_VALUE - n) / 256); v = v * 256 + n }
        return v
    }

    private class Cursor(private val bytes: ByteArray) {
        var position = 0
            private set
        val remaining get() = bytes.size - position
        fun u8(): Int { require(remaining >= 1); return bytes[position++].toInt() and 255 }
        fun u16() = (u8() shl 8) or u8()
        fun u24() = (u8() shl 16) or (u8() shl 8) or u8()
        fun u32(): Long = (u8().toLong() shl 24) or (u8().toLong() shl 16) or (u8().toLong() shl 8) or u8().toLong()
        fun skip(n: Int) { require(n >= 0 && n <= remaining); position += n }
        fun uintN(n: Int): Long { require(n in listOf(0,4,8)); var v = 0L; repeat(n) { val x=u8().toLong(); require(v <= (Long.MAX_VALUE-x)/256); v=v*256+x }; return v }
        fun ascii4() = String(ByteArray(4) { u8().toByte() }, Charsets.US_ASCII)
        fun cstring(): String { val start=position; while(position<bytes.size && bytes[position]!=0.toByte()) position++; require(position<bytes.size); val s=String(bytes,start,position-start,Charsets.UTF_8); position++; return s }
        fun box(): Box? {
            if (remaining < 8) return null
            val start=position; val s=u32(); val type=ascii4(); var header=8
            val size=if(s==1L) { header=16; u64(bytes, position).also { skip(8) } } else s
            val length: Long = if(s==0L) remaining.toLong() else size-header.toLong()
            require(length>=0 && length<=remaining.toLong() && length<=MAX_META_BYTES.toLong())
            val data=bytes.copyOfRange(position, position+length.toInt()); position+=length.toInt()
            return Box(type,data,header)
        }
    }
}
