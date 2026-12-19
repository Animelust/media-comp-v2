package com.example.mediacompressor.codec

import android.media.MediaCodecList
import android.os.Build

data class EncoderCapability(
    val mime: String,
    val encoderName: String?,
    val maxWidth: Int?,
    val maxHeight: Int?,
    val profiles: List<Int>,
    val hardwareAccelerated: Boolean,
) {
    val available: Boolean get() = encoderName != null

    fun summary(label: String): String {
        if (encoderName == null) return "$label: no encoder detected"
        val kind = if (hardwareAccelerated) "hardware encoder" else "software encoder"
        val size = if (maxWidth != null && maxHeight != null) " · up to ${maxWidth}×${maxHeight}" else ""
        val profileText = if (profiles.isNotEmpty()) " · profiles ${profiles.joinToString()}" else ""
        return "$label: $kind detected$size$profileText"
    }
}

object DeviceCapabilities {
    fun deviceLabel(): String = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"

    fun encoder(mime: String): EncoderCapability {
        val candidates = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
        }.getOrDefault(emptyList())

        val best = candidates.firstOrNull {
            it.isHardwareAccelerated &&
                (it.name.startsWith("c2.qti", true) || it.name.startsWith("OMX.qcom", true))
        } ?: candidates.firstOrNull { it.isHardwareAccelerated }
            ?: candidates.firstOrNull()
            ?: return EncoderCapability(mime, null, null, null, emptyList(), false)

        val caps = runCatching { best.getCapabilitiesForType(mime) }.getOrNull()
        val video = runCatching { caps?.videoCapabilities }.getOrNull()
        val maxWidth = runCatching { video?.supportedWidths?.upper }.getOrNull()
        val maxHeight = runCatching { video?.supportedHeights?.upper }.getOrNull()
        val profiles = caps?.profileLevels?.map { it.profile }?.distinct().orEmpty()
        return EncoderCapability(mime, best.name, maxWidth, maxHeight, profiles, best.isHardwareAccelerated)
    }

    fun videoReport(): List<String> = listOf(
        encoder(VideoCodec.HEVC.mime).summary("H.265 / HEVC"),
        encoder(VideoCodec.AV1.mime).summary("AV1"),
        "HEIC still images use AndroidX HeifWriter and the platform HEVC encoder.",
    )
}
