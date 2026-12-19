package com.example.mediacompressor.codec

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageMemoryBudgetTest {
    @Test
    fun rejects200MegapixelSourceOnTypicalHeap() {
        val decision = ImageMemoryBudget.evaluate(
            width = 16_384,
            height = 12_288,
            maxHeapBytes = 512L * 1024 * 1024,
            freeHeapBytes = 400L * 1024 * 1024,
        )
        assertFalse(decision.allowed)
        assertTrue(decision.sourcePixels > decision.maxPixels)
    }

    @Test
    fun admits12MegapixelSourceWhenWorkingSetBudgetAllows() {
        val decision = ImageMemoryBudget.evaluate(
            width = 4_000,
            height = 3_000,
            maxHeapBytes = 2L * 1024 * 1024 * 1024,
            freeHeapBytes = 1_500L * 1024 * 1024,
        )
        assertTrue(decision.allowed)
    }

    @Test
    fun highPrecisionPathReservesMoreMemoryThanStandardBitmapPath() {
        val standard = ImageMemoryBudget.evaluate(
            width = 4_000,
            height = 3_000,
            maxHeapBytes = 1L * 1024 * 1024 * 1024,
            freeHeapBytes = 512L * 1024 * 1024,
        )
        val highPrecision = ImageMemoryBudget.evaluate(
            width = 4_000,
            height = 3_000,
            maxHeapBytes = 1L * 1024 * 1024 * 1024,
            freeHeapBytes = 512L * 1024 * 1024,
            highPrecision = true,
        )

        assertTrue(standard.allowed)
        assertFalse(highPrecision.allowed)
        assertTrue(highPrecision.estimatedWorkingBytes > standard.estimatedWorkingBytes)
        assertTrue(highPrecision.maxPixels < standard.maxPixels)
    }

    @Test
    fun freeHeapConstrainsAdmissionEvenWhenMaxHeapIsLarge() {
        val decision = ImageMemoryBudget.evaluate(
            width = 8_000,
            height = 6_000,
            maxHeapBytes = 4L * 1024 * 1024 * 1024,
            freeHeapBytes = 64L * 1024 * 1024,
        )
        assertFalse(decision.allowed)
        assertTrue(decision.maxPixels <= (64L * 1024 * 1024) / 2 / 16)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidDimensions() {
        ImageMemoryBudget.evaluate(0, 4_000, 1_000_000_000, 500_000_000)
    }
}
