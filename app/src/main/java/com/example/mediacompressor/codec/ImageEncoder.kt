package com.example.mediacompressor.codec

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.Build
import android.os.PowerManager
import android.net.Uri
import androidx.heifwriter.HeifWriter
import java.io.File

/**
 * Photo conversion. Pixels are decoded at full resolution (never downscaled) and handed to:
 *  - AVIF:     libavif + libaom (native)
 *  - JPEG XL:  libjxl (native); JPEG sources can use reversible JPEG recompression
 *  - HEIC:     androidx HeifWriter (platform HEVC encoder)
 */
class ImageEncoder(private val context: Context) {

    fun encode(src: Uri, format: ImageFormat, quality: Quality, jxlLosslessJpeg: Boolean, out: File) {
        val cr = context.contentResolver
        val isJpeg = cr.getType(src) == "image/jpeg"

        // Fast path: bit-exact JPEG -> JXL. Ignores the quality preset because nothing is lost.
        if (format == ImageFormat.JXL && isJpeg && jxlLosslessJpeg) {
            val tmp = File(context.cacheDir, "in_${System.nanoTime()}.jpg")
            try {
                cr.openInputStream(src)!!.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
                NativeCodecs.recompressJpegToJxl(tmp.absolutePath, out.absolutePath, Presets.jxl(quality).effort)
                    ?.let { error(it) }
            } finally {
                tmp.delete()
            }
            return
        }

        // Preserve supported JPEG APP metadata before decoding.
        val metadata = if (isJpeg) cr.openInputStream(src)?.use { ImageMetadata.fromJpeg(it) } ?: ImageMetadata() else ImageMetadata()

        require(!metadata.hasHdrGainMap) {
            "This JPEG contains Ultra HDR gain-map metadata. The current pixel pipeline cannot preserve its HDR image, so conversion was stopped to avoid silently flattening it."
        }
        val bitmap = decode(src, forceSrgb = format == ImageFormat.HEIC)
        try {
            val hasAlpha = bitmap.hasAlpha()
            val p3 = bitmap.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
            when (format) {
                ImageFormat.AVIF -> {
                    val p = Presets.avif(quality)
                    NativeCodecs.encodeAvif(
                        bitmap, out.absolutePath, p.quality, p.speed, p.yuv444, p.depth, p.lossless,
                        hasAlpha,
                        /* CICP primaries */ if (p3) 12 else 1,
                        /* CICP transfer: sRGB curve */ 13,
                        metadata.exifTiff,
                        metadata.iccProfile,
                        metadata.xmp,
                        encoderThreads(),
                    )?.let { error(it) }
                }
                ImageFormat.JXL -> {
                    val p = Presets.jxl(quality)
                    NativeCodecs.encodeJxl(
                        bitmap, out.absolutePath, p.distance, p.effort, p.lossless, hasAlpha, p3,
                        metadata.exifTiff, metadata.iccProfile, metadata.xmp, encoderThreads(),
                    )?.let { error(it) }
                }
                ImageFormat.HEIC -> encodeHeic(bitmap, out, Presets.heic(quality), metadata.exifTiff)
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun encoderThreads(): Int {
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            power.currentThermalStatus
        } else 0
        return EncoderThreadPolicy.recommended(Runtime.getRuntime().availableProcessors(), thermal)
    }

    private fun decode(src: Uri, forceSrgb: Boolean): Bitmap {
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, src)) { decoder, info, _ ->
            // Check before ImageDecoder allocates the full-resolution bitmap. The native AVIF/JXL
            // paths also allocate full-frame working buffers, so use a conservative working-set budget.
            val budget = ImageMemoryBudget.current(info.size.width, info.size.height)
            require(budget.allowed) {
                "Image is ${info.size.width}×${info.size.height} (${budget.sourcePixels / 1_000_000} MP). " +
                    "Estimated encoder working set is ${budget.estimatedWorkingBytes / (1024 * 1024)} MiB; " +
                    "the current safe limit on this device is about ${budget.maxPixels / 1_000_000} MP. " +
                    "Try a smaller source for now. The original was not changed."
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // we need CPU-readable pixels
            val cs = info.colorSpace
            val hdrPq = ColorSpace.get(ColorSpace.Named.BT2020_PQ)
            val hdrHlg = ColorSpace.get(ColorSpace.Named.BT2020_HLG)
            require(cs != hdrPq && cs != hdrHlg) {
                "This image uses an HDR transfer function (PQ/HLG). HDR-preserving encoding is not implemented yet, so conversion was stopped rather than reducing it to SDR."
            }
            val keepNative = !forceSrgb && cs != null && (cs == srgb || cs == p3)
            if (!keepNative) decoder.setTargetColorSpace(srgb) // only sRGB / Display P3 are tagged correctly in the output
        }
        if (decoded.config == Bitmap.Config.ARGB_8888) return decoded
        return decoded.copy(Bitmap.Config.ARGB_8888, false).also { decoded.recycle() }
    }

    private fun encodeHeic(bitmap: Bitmap, out: File, quality: Int, exif: ByteArray?) {
        val writer = HeifWriter.Builder(out.absolutePath, bitmap.width, bitmap.height, HeifWriter.INPUT_MODE_BITMAP)
            .setQuality(quality)
            .setGridEnabled(true)
            .setMaxImages(1)
            .setPrimaryIndex(0)
            .build()
        try {
            writer.start()
            writer.addBitmap(bitmap)
            if (exif != null) writer.addExifData(0, exif, 0, exif.size)
            writer.stop(120_000)
        } finally {
            writer.close()
        }
    }
}
