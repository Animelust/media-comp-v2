package com.example.mediacompressor.queue

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object MediaQueueScheduler {
    fun enqueue(context: Context, id: Long) {
        val request = OneTimeWorkRequestBuilder<MediaJobWorker>()
            .setInputData(Data.Builder().putLong(MediaJobWorker.KEY_ID, id).build())
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.NOT_REQUIRED)
                    .setRequiresBatteryNotLow(false)
                    .build(),
            )
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .addTag(TAG)
            .addTag("$TAG-$id")
            .build()
        val workManager = WorkManager.getInstance(context)
        val existing = workManager.getWorkInfosByTag("$TAG-$id").get()
        if (existing.any { !it.state.isFinished }) return
        workManager.enqueueUniqueWork(
            UNIQUE_QUEUE, ExistingWorkPolicy.APPEND_OR_REPLACE, request,
        )
    }

    fun hasUnfinishedWork(context: Context, id: Long): Boolean =
        runCatching {
            WorkManager.getInstance(context).getWorkInfosByTag("$TAG-$id").get()
                .any { !it.state.isFinished }
        }.getOrDefault(true)

    /** Cancels the shared serial queue once, avoiding per-item cancellation of dependent work. */
    fun cancelAll(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_QUEUE).result.get()
    }

    const val TAG = "media-encoding"
    private const val UNIQUE_QUEUE = "media-encoding-serial-queue"
}
