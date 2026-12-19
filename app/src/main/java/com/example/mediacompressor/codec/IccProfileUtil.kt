package com.example.mediacompressor.codec

/**
 * Minimal ICC header validation for profiles attached to RGB pixel buffers.
 *
 * This validates the fixed ICC header identity and declared size. It is not a full ICC tag
 * parser or a guarantee that every CMM will accept the profile; the native codec still performs
 * its own profile parsing. Non-RGB source profiles must not be attached to our RGB bitmap data.
 */
internal object IccProfileUtil {
    private const val HEADER_SIZE = 128
    private const val TAG_COUNT_SIZE = 4
    private const val MIN_PROFILE_SIZE = HEADER_SIZE + TAG_COUNT_SIZE

    fun isPlausibleRgbProfile(profile: ByteArray): Boolean {
        if (profile.size < MIN_PROFILE_SIZE) return false
        val declaredSize = readU32(profile, 0)
        if (declaredSize != profile.size.toLong()) return false
        if (!profile.matchesAscii(16, "RGB ")) return false
        if (!profile.matchesAscii(20, "XYZ ") && !profile.matchesAscii(20, "Lab ")) return false
        if (!profile.matchesAscii(36, "acsp")) return false

        val tagCount = readU32(profile, HEADER_SIZE)
        val tableBytes = tagCount * 12L
        if (tagCount == 0L || tagCount > (declaredSize - MIN_PROFILE_SIZE) / 12L) return false
        val tableEnd = MIN_PROFILE_SIZE.toLong() + tableBytes
        if (tableEnd > declaredSize) return false

        val tagSignatures = HashSet<String>()
        for (index in 0 until tagCount.toInt()) {
            val entry = MIN_PROFILE_SIZE + index * 12
            val signature = String(profile, entry, 4, Charsets.US_ASCII)
            if (!tagSignatures.add(signature)) return false
            val offset = readU32(profile, entry + 4)
            val length = readU32(profile, entry + 8)
            if (length < 8L || offset < tableEnd || (offset and 3L) != 0L ||
                offset > declaredSize || length > declaredSize - offset) {
                return false
            }
        }
        return true
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    private fun ByteArray.matchesAscii(offset: Int, value: String): Boolean {
        if (offset < 0 || offset.toLong() + value.length > size.toLong()) return false
        for (i in value.indices) if (this[offset + i] != value[i].code.toByte()) return false
        return true
    }
}
