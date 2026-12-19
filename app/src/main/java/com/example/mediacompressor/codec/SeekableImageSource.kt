package com.example.mediacompressor.codec

import java.io.Closeable
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Bounded positional access to an image source.
 *
 * Positional FileChannel reads do not mutate the channel's shared cursor, so metadata parsing
 * can safely inspect box headers and later resolve item extents without loading the full image.
 * The caller owns the channel and controls its lifetime.
 */
internal class SeekableImageSource(
    private val channel: FileChannel,
    private val maxReadBytes: Long = DEFAULT_MAX_READ_BYTES,
) {
    val size: Long = channel.size()

    init {
        require(maxReadBytes > 0)
        require(size >= 0)
    }

    fun readAt(offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "Negative source offset." }
        require(length >= 0) { "Negative read length." }
        require(length.toLong() <= maxReadBytes) { "Requested read exceeds metadata safety limit." }
        val end = Math.addExact(offset, length.toLong())
        require(end <= size) { "Requested byte range is outside the source." }

        val result = ByteArray(length)
        val buffer = ByteBuffer.wrap(result)
        var position = offset
        while (buffer.hasRemaining()) {
            val count = channel.read(buffer, position)
            if (count < 0) throw EOFException("Unexpected end of image source.")
            if (count == 0) continue
            position = Math.addExact(position, count.toLong())
        }
        return result
    }

    fun containsRange(offset: Long, length: Long): Boolean {
        if (offset < 0 || length < 0 || length > maxReadBytes) return false
        return try {
            Math.addExact(offset, length) <= size
        } catch (_: ArithmeticException) {
            false
        }
    }

    companion object {
        const val DEFAULT_MAX_READ_BYTES = 32L * 1024 * 1024
    }
}
