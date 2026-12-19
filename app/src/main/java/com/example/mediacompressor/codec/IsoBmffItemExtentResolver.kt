package com.example.mediacompressor.codec

/**
 * Resolves an item's iloc extents without loading the image file into memory.
 *
 * The caller supplies the valid mdat payload ranges and the idat payload range.
 * Metadata is concatenated in extent order, as required by ISO-BMFF item construction.
 */
internal object IsoBmffItemExtentResolver {
    const val MAX_ITEM_BYTES = 16L * 1024 * 1024

    data class Extent(val index: Long?, val offset: Long, val length: Long)
    data class Location(
        val constructionMethod: Int,
        val dataReferenceIndex: Int,
        val baseOffset: Long,
        val extents: List<Extent>,
    )
    data class Range(val offset: Long, val length: Long) {
        fun contains(start: Long, size: Long): Boolean {
            if (start < 0 || size <= 0) return false
            return try {
                val end = Math.addExact(start, size)
                val rangeEnd = Math.addExact(offset, length)
                start >= offset && end <= rangeEnd
            } catch (_: ArithmeticException) {
                false
            }
        }
    }

    /**
     * Method 0 offsets are absolute file offsets and must lie inside an mdat payload.
     * Method 1 offsets are relative to the idat payload inside meta.
     *
     * A zero length is accepted only for a single extent and is resolved to the end of its declared container; non-zero extent indexes are rejected.
     */
    fun extract(
        source: SeekableImageSource,
        location: Location,
        mdatPayloads: List<Range>,
        idatPayload: Range?,
    ): ByteArray {
        require(location.dataReferenceIndex == 0) { "External item data references are unsupported." }
        require(location.constructionMethod == 0 || location.constructionMethod == 1) {
            "Unsupported item construction method."
        }
        require(location.extents.isNotEmpty()) { "Item has no extents." }

        var total = 0L
        val resolved = ArrayList<Range>(location.extents.size)
        for (extent in location.extents) {
            require(extent.index == null || extent.index == 0L) { "Non-zero extent indexes are unsupported." }
            require(extent.offset >= 0 && extent.length >= 0) { "Negative item extent." }
            require(extent.length > 0 || location.extents.size == 1) {
                "An implied full-container extent is only accepted for a single-extent item."
            }
            val relativeStart = Math.addExact(location.baseOffset, extent.offset)
            val absoluteStart = when (location.constructionMethod) {
                0 -> relativeStart
                1 -> {
                    val idat = requireNotNull(idatPayload) { "Item references idat, but no idat box exists." }
                    Math.addExact(idat.offset, relativeStart)
                }
                else -> error("Unsupported item construction method.")
            }
            val length = if (extent.length > 0) extent.length else {
                when (location.constructionMethod) {
                    0 -> {
                        val mdat = requireNotNull(mdatPayloads.firstOrNull { it.contains(absoluteStart, 1) }) {
                            "Implied extent does not start inside an mdat payload."
                        }
                        Math.subtractExact(Math.addExact(mdat.offset, mdat.length), absoluteStart)
                    }
                    1 -> {
                        val idatRange = requireNotNull(idatPayload)
                        Math.subtractExact(Math.addExact(idatRange.offset, idatRange.length), absoluteStart)
                    }
                    else -> error("Unsupported item construction method.")
                }
            }
            require(length > 0) { "Implied item extent is empty." }
            val end = Math.addExact(absoluteStart, length)
            require(end <= source.size) { "Item extent exceeds source file bounds." }
            val allowed = if (location.constructionMethod == 0) {
                mdatPayloads.any { it.contains(absoluteStart, length) }
            } else {
                requireNotNull(idatPayload).contains(absoluteStart, length)
            }
            require(allowed) { "Item extent is outside its declared media-data region." }
            total = Math.addExact(total, length)
            require(total <= MAX_ITEM_BYTES) { "Metadata item exceeds the 16 MiB extraction limit." }
            resolved += Range(absoluteStart, length)
        }

        val output = ByteArray(total.toInt())
        var destination = 0
        for (range in resolved) {
            val bytes = source.readAt(range.offset, range.length.toInt())
            bytes.copyInto(output, destination)
            destination += bytes.size
        }
        return output
    }
}
