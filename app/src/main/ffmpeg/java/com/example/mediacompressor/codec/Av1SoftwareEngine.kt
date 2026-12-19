package com.example.mediacompressor.codec

import android.content.Context
import android.net.Uri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Software AV1 (libaom) through an FFmpegKit-compatible library. Only compiled when the
 * `ffmpegKit` Gradle property is set (see gradle.properties). libaom on a phone CPU is slow:
 * expect well below real-time speed for HD/4K footage.
 */
object Av1SoftwareEngine {
    val available = true

    suspend fun encode(
        context: Context,
        src: Uri,
        quality: Quality,
        out: File,
        durationMs: Long,
        onProgress: (Float) -> Unit,
    ) = suspendCancellableCoroutine<Unit> { cont ->
        val input = FFmpegKitConfig.getSafParameterForRead(context, src)
        val crf = Presets.av1Crf(quality)
        val command = "-y -i $input -map 0:v:0 -map 0:a? -c:v libaom-av1 -crf $crf -b:v 0 " +
            "-cpu-used 6 -row-mt 1 -tiles 2x2 -pix_fmt yuv420p10le -c:a copy " +
            "-movflags +faststart ${out.absolutePath}"

        val session = FFmpegKit.executeAsync(
            command,
            { s ->
                when {
                    ReturnCode.isSuccess(s.returnCode) -> cont.resume(Unit)
                    ReturnCode.isCancel(s.returnCode) -> cont.cancel()
                    else -> cont.resumeWithException(
                        IllegalStateException("FFmpeg failed: ${s.failStackTrace ?: s.output?.takeLast(400)}"),
                    )
                }
            },
            null,
            { stats ->
                if (durationMs > 0) {
                    onProgress((stats.time.toDouble() / durationMs).toFloat().coerceIn(0f, 1f))
                }
            },
        )
        cont.invokeOnCancellation { FFmpegKit.cancel(session.sessionId) }
    }
}
