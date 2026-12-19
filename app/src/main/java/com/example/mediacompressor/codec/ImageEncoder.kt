package com.example.mediacompressor.codec

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.os.Build
import android.os.PowerManager
import android.os.ParcelFileDescriptor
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
        val metadata = readSourceMetadata(src)
        if (format == ImageFormat.AVIF || format == ImageFormat.JXL) {
            require(metadata.iccProfile == null || IccProfileUtil.isPlausibleRgbProfile(metadata.iccProfile)) {
                "The source ICC profile is malformed or does not describe RGB samples. The decoder produces RGB pixels, so attaching this profile could mis-tag the output. Conversion was stopped."
            }
        }

        require(!metadata.hdr.hasGainMap) {
            "This source contains HDR gain-map metadata or an unresolved extended-XMP reference. The current pixel pipeline cannot prove that its auxiliary image is preserved, so conversion was stopped rather than risk flattening HDR."
        }
        val signalledHdr = metadata.hdr.cicpTransfer == 16 || metadata.hdr.cicpTransfer == 18
        require(!signalledHdr || format == ImageFormat.JXL || format == ImageFormat.AVIF) {
            "The source container signals PQ/HLG HDR. HEIC HDR output is not implemented; choose AVIF/JPEG XL or retain the original."
        }
        val hasCicp = metadata.hdr.cicpPrimaries != null || metadata.hdr.cicpTransfer != null
        val preserveSourceColor = format == ImageFormat.JXL || format == ImageFormat.AVIF
        val requireSourceColor = metadata.iccProfile != null ||
            ((format == ImageFormat.AVIF || format == ImageFormat.JXL) && (hasCicp || signalledHdr))
        val bitmap = decode(
            src,
            forceSrgb = format == ImageFormat.HEIC,
            preserveSourceColor = preserveSourceColor,
            requireSourceColor = requireSourceColor,
            allowHdr = format == ImageFormat.JXL || format == ImageFormat.AVIF,
            highPrecisionSource = signalledHdr,
        )
        try {
            require(format != ImageFormat.AVIF ||
                bitmap.config == Bitmap.Config.ARGB_8888 || bitmap.config == Bitmap.Config.RGBA_F16) {
                "AVIF accepts 8-bit RGBA or 16-bit float RGBA input. The decoded bitmap format is unsupported."
            }
            val hasAlpha = bitmap.hasAlpha()
            val p3 = bitmap.colorSpace == ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
            when (format) {
                ImageFormat.AVIF -> {
                    val p = Presets.avif(quality)
                    val sourceColorSpace = bitmap.colorSpace
                    val sourceIsPq = Build.VERSION.SDK_INT >= 34 && sourceColorSpace == ColorSpace.get(ColorSpace.Named.BT2020_PQ)
                    val sourceIsHlg = Build.VERSION.SDK_INT >= 34 && sourceColorSpace == ColorSpace.get(ColorSpace.Named.BT2020_HLG)
                    val isHdr = sourceIsPq || sourceIsHlg || signalledHdr
                    val hasExplicitProfile = metadata.iccProfile != null
                    val inferredPrimaries = when {
                        sourceIsPq || sourceIsHlg -> 9
                        p3 -> 12
                        sourceColorSpace == ColorSpace.get(ColorSpace.Named.SRGB) -> 1
                        else -> 0
                    }
                    val inferredTransfer = when {
                        sourceIsPq -> 16
                        sourceIsHlg -> 18
                        p3 || sourceColorSpace == ColorSpace.get(ColorSpace.Named.SRGB) -> 13
                        else -> 0
                    }
                    val cicpCompatible = CICPPolicy.isCompatible(
                        metadata.hdr.cicpPrimaries,
                        metadata.hdr.cicpTransfer,
                        inferredPrimaries.takeIf { it != 0 },
                        inferredTransfer.takeIf { it != 0 },
                    )
                    val cicpPrimaries = metadata.hdr.cicpPrimaries ?: inferredPrimaries
                    val cicpTransfer = metadata.hdr.cicpTransfer ?: inferredTransfer
                    val hasSupportedCicp = CICPPolicy.isSupported(cicpPrimaries, cicpTransfer) && cicpCompatible
                    val outputPrimaries = when {
                        hasSupportedCicp -> cicpPrimaries
                        hasExplicitProfile -> 2 // unspecified; the ICC profile is authoritative
                        else -> 0
                    }
                    val outputTransfer = when {
                        hasSupportedCicp -> cicpTransfer
                        hasExplicitProfile -> 2
                        else -> 0
                    }
                    // Pixels are RGB after Android decode. Choose output YUV matrix
                    // for the newly encoded frame rather than copying the source YUV matrix.
                    val outputMatrix = when {
                        p.lossless -> 0 // identity matrix for the lossless RGB transform
                        outputPrimaries == 9 -> 9 // BT.2020 non-constant luminance
                        else -> 1 // BT.709 matrix for sRGB / Display P3 output
                    }
                    // Android has already decoded the source into full-range RGB samples.
                    // The AVIF lossless identity-matrix path must encode those samples full-range,
                    // irrespective of the original container's YUV range flag.
                    val fullRange = if (p.lossless) true else (metadata.hdr.fullRange ?: true)

                    require(hasExplicitProfile || hasSupportedCicp) {
                        "The source colour space has no extractable RGB ICC profile and no compatible CICP description. AVIF conversion stopped to avoid writing incorrect colour metadata."
                    }
                    if (isHdr && !hasExplicitProfile) {
                        require(
                            (sourceIsPq && cicpPrimaries == 9 && cicpTransfer == 16) ||
                                (sourceIsHlg && cicpPrimaries == 9 && cicpTransfer == 18)
                        ) {
                            "Without an ICC profile, HDR AVIF requires Android's matching BT.2020 PQ/HLG F16 colour space and a matching CICP description."
                        }
                    }

                    if (bitmap.config == Bitmap.Config.RGBA_F16) {
                        require(!p.lossless) {
                            "The F16 AVIF path converts to 10/12-bit AV1 and is not mathematically lossless. Use JPEG XL for F16 lossless output."
                        }
                        require(!isHdr || hasExplicitProfile || hasSupportedCicp) {
                            "HDR AVIF requires an ICC profile or supported CICP primaries/transfer metadata."
                        }
                        NativeCodecs.encodeAvifF16(
                            bitmap, out.absolutePath, p.quality, p.speed, p.yuv444, p.depth, p.lossless,
                            hasAlpha, outputPrimaries, outputTransfer, outputMatrix, fullRange,
                            metadata.exifTiff, metadata.iccProfile, metadata.xmp, encoderThreads(),
                            metadata.hdr.maxContentLightLevel ?: 0,
                            metadata.hdr.maxFrameAverageLightLevel ?: 0,
                            metadata.hdr.masteringDisplayMetadata,
                        )?.let { error(it) }
                    } else {
                        require(!isHdr) {
                            "Android did not return a 16-bit float bitmap for this HDR source. AVIF conversion stopped to avoid reducing precision."
                        }
                        NativeCodecs.encodeAvif(
                            bitmap, out.absolutePath, p.quality, p.speed, p.yuv444, p.depth, p.lossless,
                            hasAlpha, outputPrimaries, outputTransfer, outputMatrix, fullRange,
                            metadata.exifTiff, metadata.iccProfile, metadata.xmp, encoderThreads(),
                            metadata.hdr.maxContentLightLevel ?: 0,
                            metadata.hdr.maxFrameAverageLightLevel ?: 0,
                            metadata.hdr.masteringDisplayMetadata,
                        )?.let { error(it) }
                    }
                }
                ImageFormat.JXL -> {
                    val p = Presets.jxl(quality)
                    val sourceColorSpace = bitmap.colorSpace
                    val sourceIsPq = Build.VERSION.SDK_INT >= 34 && sourceColorSpace == ColorSpace.get(ColorSpace.Named.BT2020_PQ)
                    val sourceIsHlg = Build.VERSION.SDK_INT >= 34 && sourceColorSpace == ColorSpace.get(ColorSpace.Named.BT2020_HLG)
                    val isHdr = sourceIsPq || sourceIsHlg || signalledHdr
                    val hasExplicitProfile = metadata.iccProfile != null

                    // Prefer container CICP. If it is absent, infer only from Android's named,
                    // built-in source spaces; never invent a profile for an unknown custom space.
                    val inferredPrimaries = when {
                        sourceIsPq || sourceIsHlg -> 9 // BT.2020 / BT.2100
                        p3 -> 12 // Display P3, D65
                        sourceColorSpace == ColorSpace.get(ColorSpace.Named.SRGB) -> 1
                        else -> 0
                    }
                    val inferredTransfer = when {
                        sourceIsPq -> 16 // PQ
                        sourceIsHlg -> 18 // HLG
                        p3 || sourceColorSpace == ColorSpace.get(ColorSpace.Named.SRGB) -> 13 // sRGB
                        else -> 0
                    }
                    val cicpCompatible = CICPPolicy.isCompatible(
                        metadata.hdr.cicpPrimaries,
                        metadata.hdr.cicpTransfer,
                        inferredPrimaries.takeIf { it != 0 },
                        inferredTransfer.takeIf { it != 0 },
                    )
                    val cicpPrimaries = metadata.hdr.cicpPrimaries ?: inferredPrimaries
                    val cicpTransfer = metadata.hdr.cicpTransfer ?: inferredTransfer
                    val hasSupportedCicp = CICPPolicy.isSupported(cicpPrimaries, cicpTransfer) && cicpCompatible

                    // Never fall back to a convenient built-in profile when container CICP
                    // disagrees with Android's decoded colour space. Without an RGB ICC profile,
                    // conflicting or partial CICP signalling is a hard failure.
                    val outputPrimaries = when {
                        hasExplicitProfile -> 0
                        hasSupportedCicp -> cicpPrimaries
                        else -> 0
                    }
                    val outputTransfer = when {
                        hasExplicitProfile -> 0
                        hasSupportedCicp -> cicpTransfer
                        else -> 0
                    }

                    require(!isHdr || bitmap.config == Bitmap.Config.RGBA_F16) {
                        "Android did not return a 16-bit float bitmap for this HDR source. Conversion stopped to avoid reducing precision."
                    }
                    if (isHdr && !hasExplicitProfile) {
                        require(
                            (sourceIsPq && cicpPrimaries == 9 && cicpTransfer == 16) ||
                                (sourceIsHlg && cicpPrimaries == 9 && cicpTransfer == 18)
                        ) {
                            "Without an ICC profile, HDR encoding currently requires Android's matching BT.2020 PQ/HLG F16 colour space and CICP signalling. Conversion stopped rather than attaching an unverified HDR profile."
                        }
                    }
                    require(hasExplicitProfile || hasSupportedCicp) {
                        "The source colour space has no extractable RGB ICC profile and no compatible CICP description. Conversion stopped to avoid writing incorrect colour metadata."
                    }
                    if (bitmap.config == Bitmap.Config.RGBA_F16) {
                        require(!isHdr || hasExplicitProfile || hasSupportedCicp) {
                            "HDR source has neither an extractable ICC profile nor supported CICP primaries/transfer metadata. Conversion stopped."
                        }
                        NativeCodecs.encodeJxlF16(
                            bitmap, out.absolutePath, p.distance, p.effort, p.lossless, hasAlpha, p3,
                            outputPrimaries, outputTransfer,
                            metadata.exifTiff, metadata.iccProfile, metadata.xmp, encoderThreads(),
                            metadata.hdr.maxContentLightLevel ?: 0,
                            metadata.hdr.masteringDisplayMetadata,
                        )?.let { error(it) }
                    } else {
                        NativeCodecs.encodeJxl(
                            bitmap, out.absolutePath, p.distance, p.effort, p.lossless, hasAlpha, p3,
                            outputPrimaries, outputTransfer,
                            metadata.exifTiff, metadata.iccProfile, metadata.xmp, encoderThreads(),
                            metadata.hdr.maxContentLightLevel ?: 0,
                            metadata.hdr.masteringDisplayMetadata,
                        )?.let { error(it) }
                    }
                }
                ImageFormat.HEIC -> encodeHeic(bitmap, out, Presets.heic(quality), metadata.exifTiff)
            }
        } finally {
            bitmap.recycle()
        }
    }


    /** Prefer positional reads for HEIF/AVIF metadata item extents. */
    private fun readSourceMetadata(src: Uri): ContainerMetadata {
        val resolver = context.contentResolver
        try {
            val descriptor = resolver.openFileDescriptor(src, "r")
            if (descriptor != null) {
                // AutoCloseInputStream is the single owner of the ParcelFileDescriptor. This
                // avoids leaving a FileInputStream wrapper alive after pfd.use closes its FD.
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                    try {
                        val source = SeekableImageSource(stream.channel)
                        if (source.size >= 12) {
                            val prefix = source.readAt(0, minOf(32L, source.size).toInt())
                            if (String(prefix, 4, 4, Charsets.US_ASCII) == "ftyp") {
                                return UniversalMetadataReader.readSeekable(source)
                            }
                        }
                    } catch (_: Exception) {
                        // Some document providers expose non-seekable pipes; retry through stream API.
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to the stream-based reader.
        }
        return resolver.openInputStream(src)?.use { UniversalMetadataReader.read(it) }
            ?: ContainerMetadata(SourceImageFormat.UNKNOWN, warnings = listOf("Could not open source metadata stream."))
    }

    private fun encoderThreads(): Int {
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            power.currentThermalStatus
        } else 0
        return EncoderThreadPolicy.recommended(Runtime.getRuntime().availableProcessors(), thermal)
    }

    private fun decode(
        src: Uri,
        forceSrgb: Boolean,
        preserveSourceColor: Boolean = false,
        requireSourceColor: Boolean = false,
        allowHdr: Boolean = false,
        highPrecisionSource: Boolean = false,
    ): Bitmap {
        val srgb = ColorSpace.get(ColorSpace.Named.SRGB)
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, src)) { decoder, info, _ ->
            val cs = info.colorSpace
            // These named transfer spaces were added in API 34. Keep their enum
            // references behind the SDK check because the app still supports API 29+.
            val sourceIsHdr = Build.VERSION.SDK_INT >= 34 && (
                cs == ColorSpace.get(ColorSpace.Named.BT2020_PQ) ||
                    cs == ColorSpace.get(ColorSpace.Named.BT2020_HLG)
                )
            val needsHighPrecisionBudget = highPrecisionSource || sourceIsHdr ||
                (preserveSourceColor && cs != null && cs != srgb)
            // Check before ImageDecoder allocates the full-resolution bitmap. F16/wide-gamut
            // paths need a larger reserve for the source and full-frame codec working buffers.
            val budget = ImageMemoryBudget.current(
                info.size.width,
                info.size.height,
                highPrecision = needsHighPrecisionBudget,
            )
            require(budget.allowed) {
                "Image is ${info.size.width}×${info.size.height} (${budget.sourcePixels / 1_000_000} MP). " +
                    "Estimated encoder working set is ${budget.estimatedWorkingBytes / (1024 * 1024)} MiB; " +
                    "the current safe limit on this device is about ${budget.maxPixels / 1_000_000} MP. " +
                    "Try a smaller source for now. The original was not changed."
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // we need CPU-readable pixels
            require(!sourceIsHdr || Build.VERSION.SDK_INT >= 28) {
                "This Android version cannot reliably request an HDR-preserving ImageDecoder output. Conversion stopped."
            }
            require(allowHdr || !sourceIsHdr) {
                "This image uses an HDR transfer function (PQ/HLG). Select JPEG XL for the high-precision path; AVIF/HEIC HDR encoding is not available yet."
            }
            val keepNative = !forceSrgb && cs != null && (cs == srgb || cs == p3)
            if (preserveSourceColor && cs != null && Build.VERSION.SDK_INT >= 28) {
                decoder.setTargetColorSpace(cs)
            } else {
                require(!requireSourceColor || cs != null) {
                    "The source contains an ICC profile, but Android did not expose a usable source colour space. Conversion stopped rather than attaching an unverified profile to transformed pixels."
                }
                if (!keepNative) decoder.setTargetColorSpace(srgb)
            }
        }
        if (decoded.config == Bitmap.Config.ARGB_8888 || decoded.config == Bitmap.Config.RGBA_F16) return decoded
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
