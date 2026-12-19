@file:OptIn(androidx.media3.common.util.UnstableApi::class)

package com.example.mediacompressor.codec

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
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
    val hasHdrColor: Boolean = false,
    val colorMetadataReadable: Boolean = true,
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
            val retrieverTransfer = if (Build.VERSION.SDK_INT >= 30) {
                meta(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER).toInt().takeIf { it > 0 }
            } else null
            val retrieverStandard = if (Build.VERSION.SDK_INT >= 30) {
                meta(MediaMetadataRetriever.METADATA_KEY_COLOR_STANDARD).toInt().takeIf { it > 0 }
            } else null
            val track = readVideoTrack(context, uri, retrieverTransfer, retrieverStandard)
            return VideoInfo(width, height, track.frameRate, bitrate, duration, track.hasHdrColor, track.metadataReadable)
        } finally {
            retriever.release()
        }
    }

    private data class VideoTrackInfo(val frameRate: Float, val hasHdrColor: Boolean, val metadataReadable: Boolean)

    private fun readVideoTrack(
        context: Context,
        uri: Uri,
        retrieverTransfer: Int?,
        retrieverStandard: Int?,
    ): VideoTrackInfo {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true) continue

                val fps = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                        .getOrElse { runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(30f) }
                } else 30f
                val formatHasTransferKey = format.containsKey(MediaFormat.KEY_COLOR_TRANSFER)
                val formatTransfer = if (formatHasTransferKey) {
                    runCatching { format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()?.takeIf { it > 0 }
                } else null
                val hasTransferKey = formatHasTransferKey || retrieverTransfer != null
                val transfer = formatTransfer ?: retrieverTransfer
                val formatHasStandardKey = format.containsKey(MediaFormat.KEY_COLOR_STANDARD)
                val formatStandard = if (formatHasStandardKey) {
                    runCatching { format.getInteger(MediaFormat.KEY_COLOR_STANDARD) }.getOrNull()?.takeIf { it > 0 }
                } else null
                val hasStandardKey = formatHasStandardKey || retrieverStandard != null
                val standard = formatStandard ?: retrieverStandard
                // Presence of static HDR metadata or a Dolby Vision MIME is an HDR signal even
                // when the transfer key is missing or stripped by the extractor.
                val hasStaticHdrInfo = format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
                val mime = format.getString(MediaFormat.KEY_MIME)
                val metadataReadable = VideoHdrPolicy.isColorMetadataReadable(
                    hasTransferKey,
                    transfer,
                    hasStandardKey,
                    standard,
                )
                return VideoTrackInfo(
                    fps.takeIf { it.isFinite() && it > 0f } ?: 30f,
                    VideoHdrPolicy.isHdr(transfer, hasStaticHdrInfo, mime),
                    metadataReadable,
                )
            }
            return VideoTrackInfo(
                30f,
                VideoHdrPolicy.isHdr(retrieverTransfer, false),
                VideoHdrPolicy.isColorMetadataReadable(
                    retrieverTransfer != null,
                    retrieverTransfer,
                    retrieverStandard != null,
                    retrieverStandard,
                ),
            )
        } catch (_: Exception) {
            // If MediaExtractor fails, use the independent retriever colour tags where possible.
            return VideoTrackInfo(
                30f,
                VideoHdrPolicy.isHdr(retrieverTransfer, false),
                VideoHdrPolicy.isColorMetadataReadable(
                    retrieverTransfer != null,
                    retrieverTransfer,
                    retrieverStandard != null,
                    retrieverStandard,
                ),
            )
        } finally {
            extractor.release()
        }
    }
}

/** HDR video is blocked until the Media3 export path has verified preservation end-to-end. */
internal object VideoHdrPolicy {
    fun isHdr(transfer: Int?, hasStaticHdrInfo: Boolean, mime: String? = null): Boolean =
        hasStaticHdrInfo ||
            transfer == MediaFormat.COLOR_TRANSFER_ST2084 ||
            transfer == MediaFormat.COLOR_TRANSFER_HLG ||
            mime?.contains("dolby-vision", ignoreCase = true) == true

    fun isColorMetadataReadable(
        hasTransferKey: Boolean,
        transfer: Int?,
        hasStandardKey: Boolean,
        standard: Int?,
    ): Boolean =
        (!hasTransferKey || transfer != null) &&
            (!hasStandardKey || standard != null) &&
            !(standard == MediaFormat.COLOR_STANDARD_BT2020 && transfer == null)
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
        require(info.colorMetadataReadable) {
            "The video colour metadata is missing, malformed or ambiguous (for example BT.2020 without a transfer function). Export was blocked rather than assuming the source is SDR."
        }
        require(!info.hasHdrColor) {
            "HDR video (PQ/HLG or static HDR metadata) was detected. The current Media3 export path does not yet verify HDR colour, transfer-function and static-metadata preservation, so conversion was blocked to avoid silently flattening or mis-tagging the video."
        }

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
