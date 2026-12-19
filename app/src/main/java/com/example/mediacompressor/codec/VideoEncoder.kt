@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.example.mediacompressor.codec

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

data class VideoInfo(
    val width: Int,
    val height: Int,
    val fps: Float,
    val bitrate: Long,
    val durationMs: Long,
)

object VideoProbe {
    fun probe(context: Context, uri: Uri): VideoInfo {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            fun meta(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0L
            val width = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            val height = meta(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            val bitrate = meta(MediaMetadataRetriever.METADATA_KEY_BITRATE)
            val duration = meta(MediaMetadataRetriever.METADATA_KEY_DURATION)
            return VideoInfo(width, height, frameRate(context, uri), bitrate, duration)
        } finally {
            retriever.release()
        }
    }

    private fun frameRate(context: Context, uri: Uri): Float {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true &&
                    f.containsKey(MediaFormat.KEY_FRAME_RATE)
                ) {
                    return runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                        .getOrElse { f.getFloat(MediaFormat.KEY_FRAME_RATE) }
                }
            }
        } catch (_: Exception) {
            // fall through
        } finally {
            extractor.release()
        }
        return 30f
    }
}

/** Pure bitrate policy so its bounds can be covered by local unit tests. */
internal object VideoBitratePolicy {
    fun targetBitrate(info: VideoInfo, quality: Quality): Int {
        require(info.width > 0 && info.height > 0) { "Video dimensions could not be read." }
        val fps = info.fps.takeIf { it.isFinite() && it > 0f }?.toDouble() ?: 30.0
        val pixelsPerSecond = info.width.toDouble() * info.height.toDouble() * fps
        val requested = (pixelsPerSecond * Presets.videoBitsPerPixel(quality))
            .coerceIn(1.0, Int.MAX_VALUE.toDouble()).toLong()
        // Never raise a known low source bitrate: that increases file size without restoring detail.
        val bounded = if (info.bitrate > 0L) {
            min(max(requested, 128_000L), info.bitrate)
        } else {
            max(requested, 1_000_000L)
        }
        return bounded.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }
}
/** Chooses an engine per codec and runs the transcode. */
class VideoEncoder(private val context: Context) {

    /** Why this codec can't run on this device, or null if it can. */
    fun unavailableReason(codec: VideoCodec): String? = when (codec) {
        VideoCodec.HEVC ->
            if (CodecSupport.hasEncoder(VideoCodec.HEVC.mime)) null
            else "This device has no H.265 encoder."
        VideoCodec.AV1 ->
            if (CodecSupport.hasEncoder(VideoCodec.AV1.mime) || Av1SoftwareEngine.available) null
            else "No AV1 encoder: this phone has no hardware AV1 encoder and software AV1 isn't built in (see README)."
    }

    suspend fun encode(
        src: Uri,
        codec: VideoCodec,
        quality: Quality,
        out: File,
        onProgress: (Float) -> Unit,
    ) {
        unavailableReason(codec)?.let { error(it) }
        val info = VideoProbe.probe(context, src)
        require(info.width > 0 && info.height > 0) { "Unable to read video dimensions from the selected file." }

        if (codec == VideoCodec.AV1 && !CodecSupport.hasEncoder(VideoCodec.AV1.mime)) {
            Av1SoftwareEngine.encode(context, src, quality, out, info.durationMs, onProgress)
            return
        }
        transcodeWithMediaCodec(src, codec.mime, targetBitrate(info, quality), out, onProgress)
    }

    private fun targetBitrate(info: VideoInfo, quality: Quality): Int =
        VideoBitratePolicy.targetBitrate(info, quality)
    private suspend fun transcodeWithMediaCodec(
        src: Uri,
        mime: String,
        bitrate: Int,
        out: File,
        onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.Main) { // Transformer must be driven from a thread with a Looper
        suspendCancellableCoroutine<Unit> { cont ->
            val mainHandler = Handler(Looper.getMainLooper())

            val encoderFactory = DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(
                    VideoEncoderSettings.Builder()
                        .setBitrate(bitrate)
                        .setBitrateMode(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                        .build(),
                )
                .setEnableFallback(false) // fail loudly rather than silently switching codec
                .build()

            var poller: Job? = null
            var finished = false
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(mime) // audio is left alone and passed through when possible
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        finished = true
                        poller?.cancel()
                        if (cont.isActive) cont.resume(Unit)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        finished = true
                        poller?.cancel()
                        if (cont.isActive) cont.resumeWithException(exportException)
                    }
                })
                .build()

            val holder = ProgressHolder()
            transformer.start(EditedMediaItem.Builder(MediaItem.fromUri(src)).build(), out.absolutePath)
            // The listener and this setup run on the main thread. Do not create a polling job
            // if a very short export has already completed synchronously.
            if (!finished) {
                poller = launch {
                    while (isActive && !finished) {
                        if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onProgress(holder.progress / 100f)
                        }
                        delay(500)
                    }
                }
            }
            cont.invokeOnCancellation {
                poller?.cancel()
                mainHandler.post { transformer.cancel() }
            }
        }
    }
}
