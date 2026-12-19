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
        if (id < 0L) return Result.failure()
        val job = dao.get(id) ?: return Result.failure()
        val source = Uri.parse(job.uri)
        val imageFormat = runCatching { ImageFormat.valueOf(job.imageFormat) }.getOrNull()
            ?: return fail(job, "Unsupported image format")
        val videoCodec = runCatching { VideoCodec.valueOf(job.videoCodec) }.getOrNull()
            ?: return fail(job, "Unsupported video codec")
        val quality = runCatching { Quality.valueOf(job.quality) }.getOrNull()
            ?: return fail(job, "Unsupported quality preset")
        val ext = if (job.isVideo) "mp4" else imageFormat.ext
        val mime = if (job.isVideo) "video/mp4" else imageFormat.mime
        val output = File(applicationContext.cacheDir, "out_${job.id}.$ext")

        setForeground(getForegroundInfo())
        dao.upsert(job.copy(status = "RUNNING", progress = 0f, note = null))
        setProgress(Data.Builder().putFloat(KEY_PROGRESS, 0f).build())
        return try {
            if (job.isVideo) {
                VideoEncoder(applicationContext).encode(source, videoCodec, quality, output) { value ->
                    setProgressAsync(Data.Builder().putFloat(KEY_PROGRESS, value.coerceIn(0f, 1f)).build())
                    progressScope.launch { dao.updateProgress(id, value.coerceIn(0f, 1f)) }
                }
            } else {
                withContext(Dispatchers.Default) {
                    ImageEncoder(applicationContext).encode(
                        source, imageFormat, quality, job.jxlLosslessJpeg, output,
                    )
                }
            }
            check(output.isFile && output.length() > 0L) { "Encoder returned an empty output file." }
            val suffix = if (job.isVideo) videoCodec.name.lowercase() else imageFormat.name.lowercase()
            val base = job.name.substringBeforeLast('.', job.name)
            val savedName = "${base}_${suffix}.$ext"
            val bytes = output.length()
            val uri = withContext(Dispatchers.IO) {
                MediaSaver.saveToDownloads(applicationContext, output, savedName, mime)
            }
            val note = if (job.inputBytes > 0 && bytes >= job.inputBytes) {
                "Output is larger than the original. Keep the original."
            } else "Saved to Downloads/Compressed"
            dao.upsert(job.copy(
                status = "DONE", progress = 1f, outputBytes = bytes,
                outputUri = uri.toString(), outputMime = mime, note = note,
                updatedAt = System.currentTimeMillis(),
            ))
            Result.success()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (dao.get(id) != null) dao.upsert(job.copy(status = "CANCELLED", note = "Cancelled", updatedAt = System.currentTimeMillis()))
            throw cancelled
        } catch (error: Exception) {
            fail(job, error.message ?: error.javaClass.simpleName)
        } finally {
            progressScope.cancel()
            output.delete()
        }
    }

    private suspend fun fail(job: StoredMediaJob, message: String): Result {
        dao.upsert(job.copy(status = "FAILED", note = message, updatedAt = System.currentTimeMillis()))
        return Result.failure()
    }

    companion object {
        const val CHANNEL_ID = "media-encoding"
        const val NOTIFICATION_ID = 1001
        const val KEY_ID = "media_job_id"
        const val KEY_PROGRESS = "media_job_progress"
    }
}
