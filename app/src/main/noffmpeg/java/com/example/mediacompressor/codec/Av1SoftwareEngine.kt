package com.example.mediacompressor.codec

import android.content.Context
import android.net.Uri
import java.io.File

/** Stub used when no FFmpegKit-compatible library is configured. AV1 then needs a hardware encoder. */
object Av1SoftwareEngine {
    val available = false

    @Suppress("UNUSED_PARAMETER")
    suspend fun encode(
        context: Context,
        src: Uri,
        quality: Quality,
        out: File,
        durationMs: Long,
        onProgress: (Float) -> Unit,
    ) {
        throw UnsupportedOperationException(
            "Software AV1 isn't included in this build. Set the ffmpegKit property in gradle.properties.",
        )
    }
}
