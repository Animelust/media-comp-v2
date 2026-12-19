package com.example.mediacompressor.codec

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import org.junit.Assert.*
import org.junit.Test

class SeekableImageSourceTest {
    @Test fun readsAtOffsetsWithoutChangingTheChannelsCurrentPosition() {
        val file = File.createTempFile("image-source", ".bin")
        try {
            file.writeBytes(byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7))
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                channel.position(3)
                val source = SeekableImageSource(channel)
                assertArrayEquals(byteArrayOf(1, 2, 3), source.readAt(1, 3))
                assertEquals(3L, channel.position())
                assertArrayEquals(byteArrayOf(6, 7), source.readAt(6, 2))
            }
        } finally {
            file.delete()
        }
    }

    @Test fun rejectsNegativeOverflowingOutOfBoundsAndOversizedRanges() {
        val file = File.createTempFile("image-source", ".bin")
        try {
            file.writeBytes(ByteArray(16))
            FileChannel.open(file.toPath(), StandardOpenOption.READ).use { channel ->
                val source = SeekableImageSource(channel, maxReadBytes = 8)
                assertFalse(source.containsRange(-1, 1))
                assertFalse(source.containsRange(Long.MAX_VALUE, 8))
                assertFalse(source.containsRange(15, 2))
                assertFalse(source.containsRange(0, 9))
                try { source.readAt(15, 2); fail("Expected out-of-range read to fail") }
                catch (_: IllegalArgumentException) { }
                try { source.readAt(0, 9); fail("Expected oversized read to fail") }
                catch (_: IllegalArgumentException) { }
            }
        } finally {
            file.delete()
        }
    }
}
