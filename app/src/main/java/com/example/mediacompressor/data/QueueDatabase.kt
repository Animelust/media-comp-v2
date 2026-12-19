package com.example.mediacompressor.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "media_jobs")
data class StoredMediaJob(
    @PrimaryKey val id: Long,
    val uri: String,
    val name: String,
    val isVideo: Boolean,
    val inputBytes: Long,
    val imageFormat: String,
    val videoCodec: String,
    val quality: String,
    val jxlLosslessJpeg: Boolean,
    val status: String = "QUEUED",
    val progress: Float = 0f,
    val outputBytes: Long? = null,
    val outputUri: String? = null,
    val outputMime: String? = null,
    val note: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Dao
interface MediaJobDao {
    @Query("SELECT * FROM media_jobs ORDER BY id")
    fun observeAll(): Flow<List<StoredMediaJob>>

    @Query("SELECT * FROM media_jobs WHERE id = :id LIMIT 1")
    suspend fun get(id: Long): StoredMediaJob?

    @Query("UPDATE media_jobs SET progress = :progress WHERE id = :id AND status = 'RUNNING'")
    suspend fun updateProgress(id: Long, progress: Float)

    @Query("UPDATE media_jobs SET status = 'RUNNING', progress = 0, note = NULL, updatedAt = :now WHERE id = :id AND status IN ('QUEUED', 'RUNNING')")
    suspend fun claimQueuedOrInterrupted(id: Long, now: Long = System.currentTimeMillis()): Int

    @Query("UPDATE media_jobs SET status = 'DONE', progress = 1, outputBytes = :outputBytes, outputUri = :outputUri, outputMime = :outputMime, note = :note, updatedAt = :now WHERE id = :id AND status = 'RUNNING'")
    suspend fun markDone(
        id: Long,
        outputBytes: Long,
        outputUri: String,
        outputMime: String,
        note: String,
        now: Long = System.currentTimeMillis(),
    ): Int

    @Query("UPDATE media_jobs SET status = 'FAILED', note = :message, updatedAt = :now WHERE id = :id AND status = 'RUNNING'")
    suspend fun markFailed(id: Long, message: String, now: Long = System.currentTimeMillis()): Int

    @Query("UPDATE media_jobs SET status = 'CANCELLED', note = :message, updatedAt = :now WHERE id = :id AND status = 'RUNNING'")
    suspend fun markCancelled(id: Long, message: String = "Cancelled", now: Long = System.currentTimeMillis()): Int

    @Upsert
    suspend fun upsert(job: StoredMediaJob)

    @Query("DELETE FROM media_jobs WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM media_jobs WHERE status IN ('DONE', 'FAILED', 'CANCELLED')")
    suspend fun clearFinished()

    @Query("UPDATE media_jobs SET status = 'CANCELLED', note = 'Cancelled', updatedAt = :now WHERE status IN ('QUEUED', 'RUNNING')")
    suspend fun cancelActive(now: Long = System.currentTimeMillis())

    @Query("UPDATE media_jobs SET status = 'QUEUED', progress = 0, note = 'Recovered after app restart', updatedAt = :now WHERE id = :id AND status = 'RUNNING'")
    suspend fun recoverInterrupted(id: Long, now: Long = System.currentTimeMillis()): Int
}

@Database(entities = [StoredMediaJob::class], version = 1, exportSchema = true)
abstract class QueueDatabase : RoomDatabase() {
    abstract fun jobs(): MediaJobDao

    companion object {
        @Volatile private var instance: QueueDatabase? = null

        fun get(context: Context): QueueDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                QueueDatabase::class.java,
                "media-queue.db",
            ).build().also { instance = it }
        }
    }
}
