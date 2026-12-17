@file:Suppress("MagicNumber", "TooGenericExceptionCaught", "SwallowedException")

package org.fossify.gallery.smartsearch

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.bumptech.glide.Glide
import java.util.concurrent.TimeUnit
import org.fossify.gallery.R

/**
 * Background indexing for smart search.
 *
 * Design for very large libraries (~40K photos):
 *  - WorkManager, one bounded run at a time (time budget), then re-enqueues
 *    itself while work remains. Survives closing the app / process death.
 *  - Newest photos first, so search is useful after minutes, not hours.
 *  - Already-indexed photos are skipped by MediaStore ID + modified/size.
 *  - Small thumbnails only; the original files are never decoded in full
 *    and never leave the device.
 *  - Pause/resume is persisted; search works on whatever is indexed so far.
 */
object SmartIndexer {
    private const val PREFS = "smart_search"
    private const val KEY_PAUSED = "indexing_paused"
    private const val KEY_TOTAL = "index_total"
    private const val KEY_INDEXED = "index_indexed"
    private const val KEY_RUNNING = "index_running"
    private const val KEY_DONE = "index_done"
    const val WORK_NAME = "smart_search_indexing"

    data class Progress(val indexed: Int, val total: Int, val running: Boolean, val paused: Boolean, val done: Boolean)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isPaused(context: Context): Boolean = prefs(context).getBoolean(KEY_PAUSED, false)

    fun progress(context: Context): Progress {
        val p = prefs(context)
        return Progress(
            indexed = p.getInt(KEY_INDEXED, 0),
            total = p.getInt(KEY_TOTAL, 0),
            running = p.getBoolean(KEY_RUNNING, false),
            paused = p.getBoolean(KEY_PAUSED, false),
            done = p.getBoolean(KEY_DONE, false)
        )
    }

    internal fun setProgress(context: Context, indexed: Int, total: Int, running: Boolean, done: Boolean) {
        prefs(context).edit()
            .putInt(KEY_INDEXED, indexed)
            .putInt(KEY_TOTAL, total)
            .putBoolean(KEY_RUNNING, running)
            .putBoolean(KEY_DONE, done)
            .apply()
    }

    internal fun setRunning(context: Context, running: Boolean) {
        prefs(context).edit().putBoolean(KEY_RUNNING, running).apply()
    }

    /** Start or resume indexing (also used to pick up newly added photos). */
    fun start(context: Context) {
        prefs(context).edit().putBoolean(KEY_PAUSED, false).apply()
        enqueue(context)
    }

    fun pause(context: Context) {
        prefs(context).edit().putBoolean(KEY_PAUSED, true).putBoolean(KEY_RUNNING, false).apply()
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
    }

    internal fun enqueue(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()
        val request = OneTimeWorkRequestBuilder<SmartIndexWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    internal fun enqueueNext(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiresBatteryNotLow(true)
            .build()
        val request = OneTimeWorkRequestBuilder<SmartIndexWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
            .addTag(WORK_NAME)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }
}

class SmartIndexWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val context = applicationContext
        if (SmartIndexer.isPaused(context)) {
            SmartIndexer.setRunning(context, false)
            return Result.success()
        }
        if (!SmartModel.isDownloaded(context)) {
            SmartIndexer.setRunning(context, false)
            return Result.success()
        }

        SmartIndexer.setRunning(context, true)
        try {
            setForegroundAsync(createForegroundInfo(0, 0))
        } catch (e: Exception) {
            // foreground promotion is best-effort; indexing continues regardless
        }

        val db = SmartIndexDb(context)
        var embedder: SmartEmbedder? = null
        try {
            val photos = queryPhotos(context)
            val signatures = db.indexedSignatures()
            val pending = photos.filter { photo ->
                val sig = signatures[photo.id]
                sig == null || sig.first != photo.dateModified || sig.second != photo.size
            }
            var indexed = photos.size - pending.size
            SmartIndexer.setProgress(context, indexed, photos.size, running = true, done = pending.isEmpty())
            if (pending.isEmpty()) {
                SmartIndexer.setRunning(context, false)
                return Result.success()
            }

            embedder = SmartEmbedder(context)
            val deadline = System.currentTimeMillis() + TIME_BUDGET_MS
            val batch = ArrayList<SmartIndexDb.Entry>(BATCH_SIZE)
            var processedThisRun = 0

            for (photo in pending) {
                if (isStopped || SmartIndexer.isPaused(context)) break
                if (System.currentTimeMillis() > deadline) break
                try {
                    val bitmap = loadThumbnail(context, photo.uri)
                    if (bitmap != null) {
                        val vector = embedder.imageEmbedding(bitmap)
                        if (vector != null) {
                            batch.add(
                                SmartIndexDb.Entry(
                                    mediaId = photo.id,
                                    path = photo.path,
                                    dateModified = photo.dateModified,
                                    size = photo.size,
                                    dateAdded = photo.dateAdded,
                                    vector = vector
                                )
                            )
                        }
                    }
                } catch (e: Exception) {
                    // one unreadable photo must not stop the whole index
                }
                processedThisRun++
                if (batch.size >= BATCH_SIZE) {
                    db.upsertAll(batch)
                    indexed += batch.size
                    batch.clear()
                    SmartIndexer.setProgress(context, indexed, photos.size, running = true, done = false)
                    try {
                        setForegroundAsync(createForegroundInfo(indexed, photos.size))
                    } catch (e: Exception) {
                        // best-effort
                    }
                }
            }
            if (batch.isNotEmpty()) {
                db.upsertAll(batch)
                indexed += batch.size
                batch.clear()
            }

            val remaining = pending.size - processedThisRun
            val done = remaining <= 0
            SmartIndexer.setProgress(context, indexed, photos.size, running = false, done = done)
            if (!done && !SmartIndexer.isPaused(context) && !isStopped) {
                // chain the next bounded run after this one finishes
                SmartIndexer.enqueueNext(context)
            }
            return Result.success()
        } catch (e: Exception) {
            SmartIndexer.setRunning(context, false)
            return Result.retry()
        } finally {
            try {
                embedder?.close()
            } catch (e: Exception) {
                // ignore
            }
            db.close()
        }
    }

    private data class Photo(
        val id: Long,
        val uri: Uri,
        val path: String,
        val dateModified: Long,
        val size: Long,
        val dateAdded: Long
    )

    private fun queryPhotos(context: Context): ArrayList<Photo> {
        val result = ArrayList<Photo>()
        val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATA,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_ADDED
        )
        // Fast single query, newest first. No per-row file access (that was
        // the swipe3 loading hang).
        context.contentResolver.query(
            collection, projection, null, null,
            MediaStore.Images.Media.DATE_ADDED + " DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATA)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.SIZE)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val path = cursor.getString(dataCol) ?: continue
                result.add(
                    Photo(
                        id = id,
                        uri = Uri.withAppendedPath(collection, id.toString()),
                        path = path,
                        dateModified = cursor.getLong(modifiedCol),
                        size = cursor.getLong(sizeCol),
                        dateAdded = cursor.getLong(addedCol)
                    )
                )
            }
        }
        return result
    }

    private fun loadThumbnail(context: Context, uri: Uri): Bitmap? {
        return try {
            Glide.with(context.applicationContext)
                .asBitmap()
                .load(uri)
                .submit(THUMB_SIZE, THUMB_SIZE)
                .get(30, TimeUnit.SECONDS)
        } catch (e: Exception) {
            null
        }
    }

    private fun createForegroundInfo(indexed: Int, total: Int): ForegroundInfo {
        val context = applicationContext
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.smart_search),
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
        val text = if (total > 0) {
            context.getString(R.string.smart_indexing_progress, indexed, total)
        } else {
            context.getString(R.string.smart_indexing)
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.smart_search))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val BATCH_SIZE = 16
        private const val THUMB_SIZE = 512
        private const val TIME_BUDGET_MS = 8 * 60 * 1000L
        private const val CHANNEL_ID = "smart_search_indexing"
        private const val NOTIFICATION_ID = 4711
    }
}
