package com.example.mediacompressor.queue

import android.content.Context
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.net.Uri
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.Data
import androidx.work.WorkerParameters
import com.example.mediacompressor.data.QueueDatabase
import com.example.mediacompressor.data.StoredMediaJob
import com.example.mediacompressor.codec.ImageEncoder
import com.example.mediacompressor.codec.MediaSaver
import com.example.mediacompressor.codec.Quality
import com.example.mediacompressor.codec.ImageFormat
import com.example.mediacompressor.codec.VideoCodec
import com.example.mediacompressor.codec.VideoEncoder
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext

class MediaJobWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    private val dao = QueueDatabase.get(appContext).jobs()
    private val progressScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Media encoding", NotificationManager.IMPORTANCE_LOW),
        )
        val notification = Notification.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle("Compressing media")
            .setContentText("Encoding queued media on this device")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(
                NOTIFICATION_ID, notification,
                if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else ForegroundInfo(NOTIFICATION_ID, notification)
    }

    override suspend fun doWork(): Result {
        val id = inputData.getLong(KEY_ID, -1L)
        if (id < 0L) return Result.success()

        // A unique WorkRequest can be replayed after process death or duplicate enqueue.
        // The serial WorkManager chain means a RUNNING row seen by a restarted worker
        // is an interrupted attempt, not a concurrent active encode. Reclaim QUEUED or
        // RUNNING atomically; terminal states and deleted rows remain no-ops.
        val initial = dao.get(id) ?: return Result.success()
        if (initial.status != "QUEUED" && initial.status != "RUNNING") return Result.success()
        if (dao.claimQueuedOrInterrupted(id) != 1) return Result.success()
        val job = dao.get(id) ?: return Result.success()

        var encodedOutput: File? = null
        var publishedUri: Uri? = null
        return try {
            setForeground(getForegroundInfo())
            setProgress(Data.Builder().putFloat(KEY_PROGRESS, 0f).build())

            val source = Uri.parse(job.uri)
            val imageFormat = runCatching { ImageFormat.valueOf(job.imageFormat) }.getOrNull()
                ?: return fail(id, "Unsupported image format")
            val videoCodec = runCatching { VideoCodec.valueOf(job.videoCodec) }.getOrNull()
                ?: return fail(id, "Unsupported video codec")
            val quality = runCatching { Quality.valueOf(job.quality) }.getOrNull()
                ?: return fail(id, "Unsupported quality preset")
            val ext = if (job.isVideo) "mp4" else imageFormat.ext
            val mime = if (job.isVideo) "video/mp4" else imageFormat.mime
            val actualOutput = File(applicationContext.cacheDir, "out_$id.$ext")
            encodedOutput = actualOutput

            if (job.isVideo) {
                VideoEncoder(applicationContext).encode(source, videoCodec, quality, actualOutput) { value ->
                    val progress = value.coerceIn(0f, 1f)
                    setProgressAsync(Data.Builder().putFloat(KEY_PROGRESS, progress).build())
                    progressScope.launch { dao.updateProgress(id, progress) }
                }
            } else {
                withContext(Dispatchers.Default) {
                    ImageEncoder(applicationContext).encode(
                        source, imageFormat, quality, job.jxlLosslessJpeg, actualOutput,
                    )
                }
            }
            check(actualOutput.isFile && actualOutput.length() > 0L) {
                "Encoder returned an empty output file."
            }

            // If a user removed/cancelled the row while an encoder was running, do not
            // publish a completed file for a job that is no longer RUNNING.
            if (dao.get(id)?.status != "RUNNING") return Result.success()

            val suffix = if (job.isVideo) videoCodec.name.lowercase() else imageFormat.name.lowercase()
            val safeBase = sanitizeFileBaseName(job.name.substringBeforeLast('.', job.name))
            val savedName = "${safeBase}_${suffix}.$ext"
            val bytes = actualOutput.length()
            val uri = withContext(NonCancellable + Dispatchers.IO) {
                MediaSaver.saveToDownloads(applicationContext, actualOutput, savedName, mime).also {
                    // Store the URI before returning across the cancellable dispatcher boundary.
                    publishedUri = it
                }
            }
            publishedUri = uri

            val note = if (job.inputBytes > 0 && bytes > job.inputBytes) {
                "Output is larger than the original. Keep the original."
            } else "Saved to Downloads/Compressed"

            val committed = dao.markDone(
                id = id,
                outputBytes = bytes,
                outputUri = uri.toString(),
                outputMime = mime,
                note = note,
            )
            if (committed != 1) {
                deletePublishedOutput(uri)
                publishedUri = null
                return Result.success()
            }
            publishedUri = null
            Result.success()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            publishedUri?.let(::deletePublishedOutput)
            dao.markCancelled(id)
            throw cancelled
        } catch (error: Exception) {
            publishedUri?.let(::deletePublishedOutput)
            fail(id, error.message ?: error.javaClass.simpleName)
        } finally {
            progressScope.cancel()
            encodedOutput?.delete()
        }
    }

    private suspend fun fail(id: Long, message: String): Result {
        // Per-item failure must not fail the serial WorkManager chain and cancel later items.
        // The database status is the durable source of truth for the UI.
        dao.markFailed(id, message)
        return Result.success()
    }

    private fun deletePublishedOutput(uri: Uri) {
        runCatching { applicationContext.contentResolver.delete(uri, null, null) }
    }

    private fun sanitizeFileBaseName(name: String): String {
        val sanitized = name.replace(Regex("""[/\\\p{Cntrl}]"""), "_")
            .trim(' ', '.')
            .take(120)
        return sanitized.ifBlank { "media" }
    }

    companion object {
        const val CHANNEL_ID = "media-encoding"
        const val NOTIFICATION_ID = 1001
        const val KEY_ID = "media_job_id"
        const val KEY_PROGRESS = "media_job_progress"
    }
}
