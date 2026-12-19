package com.example.mediacompressor.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.mediacompressor.data.QueueDatabase
import com.example.mediacompressor.data.StoredMediaJob
import com.example.mediacompressor.queue.MediaQueueScheduler
import com.example.mediacompressor.codec.ImageFormat
import com.example.mediacompressor.codec.Quality
import com.example.mediacompressor.codec.VideoCodec
import com.example.mediacompressor.codec.MediaSaver
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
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
    private val dao = QueueDatabase.get(app).jobs()
    private val settings = MutableStateFlow(UiState())
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state
    private val ids = AtomicLong(System.currentTimeMillis())

    init {
        viewModelScope.launch(Dispatchers.IO) {
            // Only recover RUNNING rows that no longer have unfinished WorkManager work.
            // A background worker can outlive the Activity/ViewModel and must not be reset
            // by a second UI instance while it is still encoding.
            dao.observeAll().first()
                .filter { it.status == "RUNNING" }
                .forEach { job ->
                    if (!MediaQueueScheduler.hasUnfinishedWork(app, job.id)) {
                        dao.recoverInterrupted(job.id)
                    }
                }
            dao.observeAll().first()
                .filter { it.status == "QUEUED" }
                .forEach { MediaQueueScheduler.enqueue(app, it.id) }
        }
        viewModelScope.launch {
            combine(dao.observeAll(), settings) { stored, ui ->
                ui.copy(
                    jobs = stored.map(::toUiJob),
                    running = stored.any { it.status == "RUNNING" },
                )
            }.collect { _state.value = it }
        }
        refreshVideoWarning()
    }

    fun addMedia(uris: List<Uri>) {
        viewModelScope.launch(Dispatchers.IO) {
            for (uri in uris) {
                runCatching {
                    app.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
                val mime = runCatching { app.contentResolver.getType(uri).orEmpty() }.getOrDefault("")
                val isVideo = mime.startsWith("video/")
                val isImage = mime.startsWith("image/")
                if (!isVideo && !isImage) continue
                val options = settings.value
                val id = ids.incrementAndGet()
                dao.upsert(
                    StoredMediaJob(
                        id = id,
                        uri = uri.toString(),
                        name = MediaSaver.displayName(app, uri),
                        isVideo = isVideo,
                        inputBytes = MediaSaver.size(app, uri),
                        imageFormat = options.imageFormat.name,
                        videoCodec = options.videoCodec.name,
                        quality = options.quality.name,
                        jxlLosslessJpeg = options.jxlLosslessJpeg,
                    ),
                )
            }
        }
    }

    fun removeJob(id: Long) {
        viewModelScope.launch(Dispatchers.IO) {
            // Do not cancel an individual WorkRequest in the shared serial chain:
            // WorkManager can cancel downstream dependents as well. Removing the Room
            // row makes a queued worker a no-op; an active worker discards its output
            // after the encode completes when it observes that the row no longer exists.
            dao.delete(id)
        }
    }

    fun clearFinished() {
        viewModelScope.launch(Dispatchers.IO) { dao.clearFinished() }
    }

    fun setImageFormat(f: ImageFormat) = settings.update { it.copy(imageFormat = f) }
    fun setQuality(q: Quality) = settings.update { it.copy(quality = q) }
    fun setJxlLosslessJpeg(v: Boolean) = settings.update { it.copy(jxlLosslessJpeg = v) }

    fun setVideoCodec(c: VideoCodec) {
        settings.update { it.copy(videoCodec = c) }
        refreshVideoWarning()
    }

    private fun refreshVideoWarning() {
        val codec = settings.value.videoCodec
        val reason = com.example.mediacompressor.codec.VideoEncoder(app).unavailableReason(codec)
        val note = when {
            reason != null -> reason
            codec == VideoCodec.AV1 && !com.example.mediacompressor.codec.CodecSupport.hasEncoder(VideoCodec.AV1.mime) ->
                "Using software AV1: much slower than real time."
            else -> null
        }
        settings.update { it.copy(videoWarning = note) }
    }

    fun start() {
        viewModelScope.launch(Dispatchers.IO) {
            dao.observeAll().first().filter { it.status == "QUEUED" }.forEach { MediaQueueScheduler.enqueue(app, it.id) }
        }
    }

    fun cancel() {
        viewModelScope.launch(Dispatchers.IO) {
            dao.observeAll().first().filter { it.status == "QUEUED" || it.status == "RUNNING" }.forEach { MediaQueueScheduler.cancel(app, it.id) }
            dao.cancelActive()
        }
    }

    fun openOutput(job: MediaJob) {
        val uri = job.outputUri ?: return
        val mime = job.outputMime ?: return
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }.onFailure {
            viewModelScope.launch(Dispatchers.IO) {
                dao.get(job.id)?.let { dao.upsert(it.copy(note = "Saved, but no installed app can open this format.")) }
            }
        }
    }

    private fun toUiJob(job: StoredMediaJob) = MediaJob(
        id = job.id,
        uri = Uri.parse(job.uri),
        name = job.name,
        isVideo = job.isVideo,
        inputBytes = job.inputBytes,
        status = runCatching { JobStatus.valueOf(job.status) }.getOrDefault(JobStatus.FAILED),
        progress = job.progress,
        outputBytes = job.outputBytes,
        outputUri = job.outputUri?.let(Uri::parse),
        outputMime = job.outputMime,
        note = job.note,
    )
}
