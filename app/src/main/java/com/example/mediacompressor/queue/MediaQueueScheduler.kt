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
        WorkManager.getInstance(context).enqueueUniqueWork(
            "$UNIQUE_PREFIX$id", ExistingWorkPolicy.APPEND_OR_REPLACE, request,
        )
    }

    fun cancel(context: Context, id: Long) {
        WorkManager.getInstance(context).cancelAllWorkByTag("$TAG-$id")
    }

    const val TAG = "media-encoding"
    private const val UNIQUE_QUEUE = "media-encoding-serial-queue"
}
