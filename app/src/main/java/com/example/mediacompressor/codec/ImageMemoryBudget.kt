package com.example.mediacompressor.codec

import kotlin.math.min

/**
 * Conservative admission control for the current full-frame bitmap/native codec pipeline.
 *
 * This is deliberately not a claim that an image of [maxPixels] is guaranteed to fit:
 * codec implementations may allocate additional native buffers. The limit leaves headroom
 * for the bitmap, color conversion, codec working buffers and ordinary app activity.
 */
object ImageMemoryBudget {
    private const val STANDARD_WORKING_BYTES_PER_PIXEL = 16L
    private const val HIGH_PRECISION_WORKING_BYTES_PER_PIXEL = 24L
    private const val MAX_PIXELS = 50_000_000L

    data class Decision(
        val allowed: Boolean,
        val sourcePixels: Long,
        val maxPixels: Long,
        val estimatedWorkingBytes: Long,
    )

    fun evaluate(width: Int, height: Int, maxHeapBytes: Long, freeHeapBytes: Long, highPrecision: Boolean = false): Decision {
        require(width > 0 && height > 0) { "Image dimensions must be positive." }
        val pixels = Math.multiplyExact(width.toLong(), height.toLong())
        val heapBudget = maxHeapBytes.coerceAtLeast(0L) / 4L
        val freeBudget = freeHeapBytes.coerceAtLeast(0L) / 2L
        val workingBudget = min(heapBudget, freeBudget)
        val bytesPerPixel = if (highPrecision) HIGH_PRECISION_WORKING_BYTES_PER_PIXEL else STANDARD_WORKING_BYTES_PER_PIXEL
        val maxPixels = min(MAX_PIXELS, workingBudget / bytesPerPixel)
        val estimated = if (pixels > Long.MAX_VALUE / bytesPerPixel) {
            Long.MAX_VALUE
        } else pixels * bytesPerPixel
        return Decision(
            allowed = pixels <= maxPixels,
            sourcePixels = pixels,
            maxPixels = maxPixels,
            estimatedWorkingBytes = estimated,
        )
    }

    fun current(
        width: Int,
        height: Int,
        runtime: Runtime = Runtime.getRuntime(),
        highPrecision: Boolean = false,
    ): Decision {
        val usedHeap = runtime.totalMemory() - runtime.freeMemory()
        val freeHeap = (runtime.maxMemory() - usedHeap).coerceAtLeast(0L)
        return evaluate(width, height, runtime.maxMemory(), freeHeap, highPrecision)
    }
}
