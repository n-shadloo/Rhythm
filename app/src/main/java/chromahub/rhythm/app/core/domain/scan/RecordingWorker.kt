package chromahub.rhythm.app.core.domain.scan

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chromahub.rhythm.app.RhythmApplication
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.util.OrphanedLyricsCleaner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class RecordingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (RhythmApplication.recovering || !RhythmApplication.installed) return@withContext Result.success()
        try {
            val db = RhythmDatabase.getInstance(applicationContext)
            OrphanedLyricsCleaner.recover(applicationContext.filesDir.resolve("lyrics"), db,
                snapshotSourceId(applicationContext))
            drain(applicationContext, db, MediaInventory(applicationContext))
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            Result.retry()
        }
    }

    companion object {
        internal fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork("recording-inventory",
                ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<RecordingWorker>().build())
        }

        internal suspend fun drain(context: Context, db: RhythmDatabase, inventory: MediaInventory) {
            val installation = snapshotSourceId(context)
            val journal = RecordingJournal(db, installation)
            val assets = CurrentAsset(context, db, inventory)
            while (true) {
                val batch = db.workDao().pending(installation)
                if (batch.isEmpty()) return
                for (work in batch) {
                    val subject = db.workDao().subjects(work.id).single()
                    val verified = journal.execute(work.id, observe = {
                        if (assets.resolve(subject.subject, subject.binding) == null) "unavailable"
                        else db.recordingDao().binding(subject.subject)?.asset?.sha256
                    }, apply = { error("Missing binding") })
                    if (!verified) check(db.workDao().work(work.id)?.state !in setOf("queued", "running"))
                }
            }
        }
    }
}
