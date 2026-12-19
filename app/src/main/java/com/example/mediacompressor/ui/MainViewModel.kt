package com.example.mediacompressor.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.mediacompressor.ProcessingService
import com.example.mediacompressor.codec.CodecSupport
import com.example.mediacompressor.codec.ImageEncoder
import com.example.mediacompressor.codec.ImageFormat
import com.example.mediacompressor.codec.MediaSaver
import com.example.mediacompressor.codec.Quality
import com.example.mediacompressor.codec.VideoCodec
import com.example.mediacompressor.codec.VideoEncoder
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class JobStatus { QUEUED, RUNNING, DONE, FAILED, CANCELLED }

data class MediaJob(
    val id: Long,
    val uri: Uri,
    val name: String,
    val isVideo: Boolean,
    val inputBytes: Long,
    val status: JobStatus = JobStatus.QUEUED,
    val progress: Float = 0f,
    val outputBytes: Long? = null,
    val outputUri: Uri? = null,
    val outputMime: String? = null,
    val note: String? = null,
)

data class UiState(
    val jobs: List<MediaJob> = emptyList(),
    val imageFormat: ImageFormat = ImageFormat.AVIF,
    val videoCodec: VideoCodec = VideoCodec.HEVC,
    val quality: Quality = Quality.NEAR_LOSSLESS,
    val jxlLosslessJpeg: Boolean = true,
    val running: Boolean = false,
    val videoWarning: String? = null,
)

class MainViewModel(private val app: Application) : AndroidViewModel(app) {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state
    private val imageEncoder = ImageEncoder(app)
    private val videoEncoder = VideoEncoder(app)
    private val ids = AtomicLong()
    private var runJob: Job? = null

    init { refreshVideoWarning() }

    fun addMedia(uris: List<Uri>) {
        val added = uris.mapNotNull { uri ->
            // Photo Picker grants can be temporary. Persist each grant so queued work remains
            // readable after the picker activity returns or the process is recreated.
            runCatching {
                app.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            val mime = runCatching { app.contentResolver.getType(uri).orEmpty() }.getOrDefault("")
            val isVideo = mime.startsWith("video/")
            val isImage = mime.startsWith("image/")
            if (!isVideo && !isImage) return@mapNotNull null
            MediaJob(
                id = ids.incrementAndGet(),
                uri = uri,
                name = MediaSaver.displayName(app, uri),
                isVideo = isVideo,
                inputBytes = MediaSaver.size(app, uri),
            )
        }
        _state.update { it.copy(jobs = it.jobs + added) }
    }

    fun removeJob(id: Long) = _state.update { s ->
        if (s.running && s.jobs.any { it.id == id && it.status == JobStatus.RUNNING }) s
        else s.copy(jobs = s.jobs.filterNot { it.id == id })
    }

    fun clearFinished() = _state.update { s ->
        s.copy(jobs = s.jobs.filter { it.status == JobStatus.QUEUED || it.status == JobStatus.RUNNING })
    }

    fun setImageFormat(f: ImageFormat) = _state.update { it.copy(imageFormat = f) }
    fun setQuality(q: Quality) = _state.update { it.copy(quality = q) }
    fun setJxlLosslessJpeg(v: Boolean) = _state.update { it.copy(jxlLosslessJpeg = v) }

    fun setVideoCodec(c: VideoCodec) {
        _state.update { it.copy(videoCodec = c) }
        refreshVideoWarning()
    }

    private fun refreshVideoWarning() {
        val codec = _state.value.videoCodec
        val reason = videoEncoder.unavailableReason(codec)
        val note = when {
            reason != null -> reason
            codec == VideoCodec.AV1 && !CodecSupport.hasEncoder(VideoCodec.AV1.mime) ->
                "Using software AV1: much slower than real time."
            else -> null
        }
        _state.update { it.copy(videoWarning = note) }
    }

    fun start() {
        val queuedIds = _state.value.jobs.filter { it.status == JobStatus.QUEUED }.map { it.id }
        if (_state.value.running || queuedIds.isEmpty()) return

        ProcessingService.onProcessingTimeout = { runJob?.cancel() }

        // Start the foreground service before changing UI state. Android can reject this call
        // (for example, because of a foreground-service restriction); leave the queue retryable.
        try {
            ContextCompat.startForegroundService(app, Intent(app, ProcessingService::class.java))
        } catch (error: Exception) {
            val reason = error.localizedMessage ?: error.javaClass.simpleName
            _state.update { state ->
                state.copy(jobs = state.jobs.map { job ->
                    if (job.id in queuedIds && job.status == JobStatus.QUEUED) {
                        job.copy(note = "Could not start foreground processing: $reason")
                    } else job
                })
            }
            ProcessingService.onProcessingTimeout = null
            return
        }

        _state.update { it.copy(running = true) }
        runJob = viewModelScope.launch {
            try {
                for (id in queuedIds) {
                    val job = _state.value.jobs.firstOrNull { it.id == id && it.status == JobStatus.QUEUED }
                        ?: continue
                    process(job)
                }
            } finally {
                runCatching { app.stopService(Intent(app, ProcessingService::class.java)) }
                ProcessingService.onProcessingTimeout = null
                _state.update { state ->
                    state.copy(
                        running = false,
                        jobs = state.jobs.map { job ->
                            if (job.status == JobStatus.RUNNING || job.status == JobStatus.QUEUED) {
                                job.copy(status = JobStatus.CANCELLED, note = "Cancelled")
                            } else job
                        },
                    )
                }
            }
        }
    }
    fun cancel() { runJob?.cancel() }

    fun openOutput(job: MediaJob) {
        val uri = job.outputUri ?: return
        val mime = job.outputMime ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }.onFailure {
            patch(job.id) { current -> current.copy(note = "Saved, but no installed app can open this format.") }
        }
    }

    private suspend fun process(job: MediaJob) {
        val settings = _state.value
        val (ext, mime) = if (job.isVideo) "mp4" to "video/mp4"
            else settings.imageFormat.ext to settings.imageFormat.mime
        val tmp = File(app.cacheDir, "out_${job.id}.$ext")
        patch(job.id) { it.copy(status = JobStatus.RUNNING, progress = 0f, note = null) }
        try {
            if (job.isVideo) {
                videoEncoder.encode(job.uri, settings.videoCodec, settings.quality, tmp) { progress ->
                    patch(job.id) { it.copy(progress = progress.coerceIn(0f, 1f)) }
                }
            } else {
                withContext(Dispatchers.Default) {
                    imageEncoder.encode(job.uri, settings.imageFormat, settings.quality, settings.jxlLosslessJpeg, tmp)
                }
            }
            check(tmp.isFile && tmp.length() > 0L) { "Encoder returned an empty output file." }
            val suffix = if (job.isVideo) settings.videoCodec.name.lowercase()
                else settings.imageFormat.name.lowercase()
            val baseName = job.name.substringBeforeLast('.', job.name)
            val outputName = "${baseName}_${suffix}.$ext"
            val outputBytes = tmp.length()
            val savedUri = withContext(Dispatchers.IO) {
                MediaSaver.saveToDownloads(app, tmp, outputName, mime)
            }
            val note = when {
                job.inputBytes > 0 && outputBytes >= job.inputBytes ->
                    "Output is larger than the original. Keep the original."
                else -> "Saved to Downloads/Compressed"
            }
            patch(job.id) {
                it.copy(status = JobStatus.DONE, progress = 1f, outputBytes = outputBytes,
                    outputUri = savedUri, outputMime = mime, note = note)
            }
        } catch (e: CancellationException) {
            patch(job.id) { it.copy(status = JobStatus.CANCELLED, note = "Cancelled") }
            throw e
        } catch (t: Exception) {
            patch(job.id) {
                it.copy(status = JobStatus.FAILED, note = t.message ?: t.javaClass.simpleName)
            }
        } finally {
            tmp.delete()
        }
    }

    override fun onCleared() {
        ProcessingService.onProcessingTimeout = null
        runJob?.cancel()
        super.onCleared()
    }

    private fun patch(id: Long, change: (MediaJob) -> MediaJob) = _state.update { s ->
        s.copy(jobs = s.jobs.map { if (it.id == id) change(it) else it })
    }
}
