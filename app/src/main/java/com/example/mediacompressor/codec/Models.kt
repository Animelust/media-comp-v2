package com.example.mediacompressor.codec

enum class ImageFormat(val label: String, val ext: String, val mime: String) {
    AVIF("AVIF", "avif", "image/avif"),
    JXL("JPEG XL", "jxl", "image/jxl"),
    HEIC("HEIC", "heic", "image/heic"),
}

enum class VideoCodec(val label: String, val mime: String) {
    HEVC("H.265 / HEVC", "video/hevc"),
    AV1("AV1", "video/av01"),
}

enum class Quality(val label: String, val blurb: String) {
    ARCHIVE(
        "Archive",
        "Photos: mathematically lossless where the format allows it. Video: highest-quality lossy.",
    ),
    NEAR_LOSSLESS(
        "Near-lossless",
        "Visually identical at normal viewing, including zoomed in. Recommended.",
    ),
    HIGH(
        "High quality",
        "Smaller files; differences only show when pixel-peeping.",
    ),
}

data class AvifPreset(
    val quality: Int,
    val speed: Int,
    val yuv444: Boolean,
    val depth: Int,
    val lossless: Boolean,
)

data class JxlPreset(val distance: Float, val effort: Int, val lossless: Boolean)

/** All tunables in one place. */
object Presets {
    // libavif quality is 0..100 (100 + 4:4:4 + identity matrix = lossless). Speed 0 (slow) .. 10.
    fun avif(q: Quality) = when (q) {
        Quality.ARCHIVE -> AvifPreset(quality = 100, speed = 6, yuv444 = true, depth = 8, lossless = true)
        Quality.NEAR_LOSSLESS -> AvifPreset(quality = 90, speed = 6, yuv444 = true, depth = 10, lossless = false)
        Quality.HIGH -> AvifPreset(quality = 80, speed = 6, yuv444 = false, depth = 10, lossless = false)
    }

    // libjxl distance: 0 = lossless, 1.0 is the "visually lossless" reference point.
    fun jxl(q: Quality) = when (q) {
        Quality.ARCHIVE -> JxlPreset(distance = 0f, effort = 6, lossless = true)
        Quality.NEAR_LOSSLESS -> JxlPreset(distance = 0.5f, effort = 6, lossless = false)
        Quality.HIGH -> JxlPreset(distance = 1.0f, effort = 6, lossless = false)
    }

    // HeifWriter quality 0..100. Note: the platform HEVC encoder is never bit-exact.
    fun heic(q: Quality) = when (q) {
        Quality.ARCHIVE -> 100
        Quality.NEAR_LOSSLESS -> 95
        Quality.HIGH -> 90
    }

    // Hardware encoders take a target bitrate: width * height * fps * bitsPerPixel.
    fun videoBitsPerPixel(q: Quality) = when (q) {
        Quality.ARCHIVE -> 0.20
        Quality.NEAR_LOSSLESS -> 0.12
        Quality.HIGH -> 0.08
    }

    // libaom constant-quality (CRF) for the optional software AV1 path. Lower = better.
    fun av1Crf(q: Quality) = when (q) {
        Quality.ARCHIVE -> 16
        Quality.NEAR_LOSSLESS -> 22
        Quality.HIGH -> 27
    }
}
