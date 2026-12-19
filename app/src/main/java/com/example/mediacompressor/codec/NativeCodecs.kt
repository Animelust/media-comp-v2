package com.example.mediacompressor.codec

import android.graphics.Bitmap

/**
 * JNI bridge to libavif/libaom and libjxl (see app/src/main/cpp/codec_jni.cpp).
 * Every function returns null on success or a human-readable error message.
 */
object NativeCodecs {
    init {
        System.loadLibrary("codecjni")
    }

    /** [bitmap] must be ARGB_8888. [colorPrimaries]/[transfer] are CICP codes (1/13 = sRGB, 12/13 = Display P3). */
    external fun encodeAvif(
        bitmap: Bitmap,
        outPath: String,
        quality: Int,
        speed: Int,
        yuv444: Boolean,
        depth: Int,
        lossless: Boolean,
        hasAlpha: Boolean,
        colorPrimaries: Int,
        transfer: Int,
        matrixCoefficients: Int,
        fullRange: Boolean,
        exif: ByteArray?,
        icc: ByteArray?,
        xmp: ByteArray?,
        threads: Int,
        maxContentLightLevel: Int,
        maxFrameAverageLightLevel: Int,
        masteringDisplayMetadata: ByteArray?,
    ): String?

    /** High-precision AVIF path. Accepts an RGBA_F16 bitmap and converts it to the requested AVIF depth. */
    external fun encodeAvifF16(
        bitmap: Bitmap,
        outPath: String,
        quality: Int,
        speed: Int,
        yuv444: Boolean,
        depth: Int,
        lossless: Boolean,
        hasAlpha: Boolean,
        colorPrimaries: Int,
        transfer: Int,
        matrixCoefficients: Int,
        fullRange: Boolean,
        exif: ByteArray?,
        icc: ByteArray?,
        xmp: ByteArray?,
        threads: Int,
        maxContentLightLevel: Int,
        maxFrameAverageLightLevel: Int,
        masteringDisplayMetadata: ByteArray?,
    ): String?

    external fun encodeJxl(
        bitmap: Bitmap,
        outPath: String,
        distance: Float,
        effort: Int,
        lossless: Boolean,
        hasAlpha: Boolean,
        displayP3: Boolean,
        cicpPrimaries: Int,
        cicpTransfer: Int,
        exif: ByteArray?,
        icc: ByteArray?,
        xmp: ByteArray?,
        threads: Int,
        maxContentLightLevel: Int,
        masteringDisplayMetadata: ByteArray?,
    ): String?

    /** High-precision JPEG XL path. Bitmap must be RGBA_F16; CICP primaries/transfer describe RGB samples when ICC is absent. */
    external fun encodeJxlF16(
        bitmap: Bitmap,
        outPath: String,
        distance: Float,
        effort: Int,
        lossless: Boolean,
        hasAlpha: Boolean,
        displayP3: Boolean,
        cicpPrimaries: Int,
        cicpTransfer: Int,
        exif: ByteArray?,
        icc: ByteArray?,
        xmp: ByteArray?,
        threads: Int,
        maxContentLightLevel: Int,
        masteringDisplayMetadata: ByteArray?,
    ): String?

    /** Reversible JPEG -> JPEG XL; the original JPEG can be reconstructed bit-for-bit. */
    external fun recompressJpegToJxl(inPath: String, outPath: String, effort: Int): String?
}
