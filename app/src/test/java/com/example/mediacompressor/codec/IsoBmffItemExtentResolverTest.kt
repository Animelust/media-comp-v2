package com.example.mediacompressor.codec

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.junit.Assert.*
import org.junit.Test

class IsoBmffItemExtentResolverTest {
    private fun withSource(block: (SeekableImageSource) -> Unit) {
        val file = Files.createTempFile("iso-item", ".bin")
        try {
            Files.write(file, "0123456789abcdefghijklmnopqrstuv".toByteArray())
            FileChannel.open(file, StandardOpenOption.READ).use { channel ->
                block(SeekableImageSource(channel))
            }
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test fun resolvesMultipleAbsoluteExtentsInsideMdatPayload() = withSource { source ->
        val result = IsoBmffItemExtentResolver.extract(
            source,
            IsoBmffItemExtentResolver.Location(
                constructionMethod = 0,
                dataReferenceIndex = 0,
                baseOffset = 0,
                extents = listOf(
                    IsoBmffItemExtentResolver.Extent(null, 8, 3),
                    IsoBmffItemExtentResolver.Extent(null, 20, 4),
                ),
            ),
            mdatPayloads = listOf(IsoBmffItemExtentResolver.Range(8, 20)),
            idatPayload = null,
        )
        assertArrayEquals("89aklmn".toByteArray(), result)
    }

    @Test fun resolvesIdatRelativeExtent() = withSource { source ->
        val result = IsoBmffItemExtentResolver.extract(
            source,
            IsoBmffItemExtentResolver.Location(
                constructionMethod = 1,
                dataReferenceIndex = 0,
                baseOffset = 2,
                extents = listOf(IsoBmffItemExtentResolver.Extent(null, 1, 4)),
            ),
            mdatPayloads = emptyList(),
            idatPayload = IsoBmffItemExtentResolver.Range(10, 12),
        )
        assertArrayEquals("defg".toByteArray(), result)
    }

    @Test fun rejectsExtentOutsideMdatEvenWhenInsideFile() = withSource { source ->
        try {
            IsoBmffItemExtentResolver.extract(
                source,
                IsoBmffItemExtentResolver.Location(0, 0, 0,
                    listOf(IsoBmffItemExtentResolver.Extent(null, 2, 3))),
                listOf(IsoBmffItemExtentResolver.Range(8, 10)),
                null,
            )
            fail("Expected out-of-region extent rejection")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("media-data region"))
        }
    }

    @Test fun rejectsExternalReferencesFullFileExtentOutsideMdatAndNonzeroExtentIndex() = withSource { source ->
        val mdat = listOf(IsoBmffItemExtentResolver.Range(8, 10))
        fun rejected(location: IsoBmffItemExtentResolver.Location) {
            try {
                IsoBmffItemExtentResolver.extract(source, location, mdat, null)
                fail("Expected invalid location rejection")
            } catch (_: IllegalArgumentException) { }
        }
        rejected(IsoBmffItemExtentResolver.Location(0, 1, 0,
            listOf(IsoBmffItemExtentResolver.Extent(null, 0, 1))))
        rejected(IsoBmffItemExtentResolver.Location(0, 0, 0,
            listOf(IsoBmffItemExtentResolver.Extent(null, 0, 0))))
        rejected(IsoBmffItemExtentResolver.Location(0, 0, 0,
            listOf(IsoBmffItemExtentResolver.Extent(1, 0, 1))))
    }

    @Test fun rejectsExtentThatRunsPastItsDataRegion() = withSource { source ->
        try {
            IsoBmffItemExtentResolver.extract(
                source,
                IsoBmffItemExtentResolver.Location(1, 0, 0,
                    listOf(IsoBmffItemExtentResolver.Extent(null, 9, 4))),
                emptyList(),
                IsoBmffItemExtentResolver.Range(10, 5),
            )
            fail("Expected idat range rejection")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("media-data region"))
        }
    }

    @Test fun zeroLengthSingleMdatExtentStopsAtMdatBoundary() = withSource { source ->
        val result = IsoBmffItemExtentResolver.extract(
            source,
            IsoBmffItemExtentResolver.Location(0, 0, 0,
                listOf(IsoBmffItemExtentResolver.Extent(null, 12, 0))),
            listOf(IsoBmffItemExtentResolver.Range(8, 10)),
            null,
        )
        assertArrayEquals("cdefgh".toByteArray(), result)
    }
}
