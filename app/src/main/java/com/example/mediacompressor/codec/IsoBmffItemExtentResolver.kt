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
     * Zero-length extents and non-zero extent indexes are rejected rather than guessed.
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
            require(extent.offset >= 0 && extent.length > 0) { "Invalid zero-length or negative item extent." }
            val relativeStart = Math.addExact(location.baseOffset, extent.offset)
            val absoluteStart = when (location.constructionMethod) {
                0 -> relativeStart
                1 -> {
                    val idat = requireNotNull(idatPayload) { "Item references idat, but no idat box exists." }
                    Math.addExact(idat.offset, relativeStart)
                }
                else -> error("Unsupported item construction method.")
            }
            val end = Math.addExact(absoluteStart, extent.length)
            require(end <= source.size) { "Item extent exceeds source file bounds." }
            val allowed = if (location.constructionMethod == 0) {
                mdatPayloads.any { it.contains(absoluteStart, extent.length) }
            } else {
                requireNotNull(idatPayload).contains(absoluteStart, extent.length)
            }
            require(allowed) { "Item extent is outside its declared media-data region." }
            total = Math.addExact(total, extent.length)
            require(total <= MAX_ITEM_BYTES) { "Metadata item exceeds the 16 MiB extraction limit." }
            resolved += Range(absoluteStart, extent.length)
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
