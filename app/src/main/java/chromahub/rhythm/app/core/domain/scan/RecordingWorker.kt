package chromahub.rhythm.app.core.domain.scan

import chromahub.rhythm.app.util.SongMetadataWriteBack
import kotlinx.coroutines.sync.withLock
import android.content.Context
import androidx.work.workDataOf
import androidx.work.WorkInfo
import chromahub.rhythm.app.core.domain.backup.InitialSetup
import chromahub.rhythm.app.core.domain.backup.RestoreSession
import chromahub.rhythm.app.core.domain.backup.SearchBlocked
import chromahub.rhythm.app.core.domain.backup.SetupContinuation
import chromahub.rhythm.app.core.domain.backup.SetupProgress
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit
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

internal class SetupStopped(val code: String) : IllegalStateException()

// WorkManager persists output. Only fixed labels may cross this boundary.
internal fun setupStopCode(checkpoint: String?, failure: Exception): String {
    val step = when (val name = checkpoint?.substringBefore('/')) {
        "history" -> "H1"
        "source", "H2", "H3", "H4", "H5", "scan", "audio", "quality", "identify", "review",
        "art", "cover", "lyrics", "duplicates", "artists", "playlists", "references", "queue",
        "effects", "export", "preferences", "lookups", "verify" -> name
        else -> "start"
    }
    val reason = when (failure) {
        is android.database.sqlite.SQLiteFullException -> "FULL"
        is android.database.sqlite.SQLiteException -> "SQL"
        is SecurityException -> "ACCESS"
        is java.io.FileNotFoundException -> "FILE"
        is java.io.IOException -> "IO"
        is ClassCastException -> "TYPE"
        is IllegalArgumentException -> "DATA"
        is IllegalStateException -> "CHECK"
        else -> "OTHER"
    }
    return "$step-$reason"
}

class RecordingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (inputData.getBoolean("wake", false)) {
            schedule(applicationContext)
            return@withContext Result.success()
        }
        if (inputData.getBoolean("setup", false)) return@withContext setup()
        if (RhythmApplication.recovering || !RhythmApplication.installed) return@withContext Result.success()
        try {
            val db = RhythmDatabase.getInstance(applicationContext)
            MediaScanEngine.scanLock.withLock {
                SongMetadataWriteBack(applicationContext, db, AppSettings.getInstance(applicationContext)).recover()
            }
            OrphanedLyricsCleaner.recover(applicationContext.filesDir.resolve("lyrics"), db,
                snapshotSourceId(applicationContext))
            drain(applicationContext, db, MediaInventory(applicationContext), limit = 128)
            val source = snapshotSourceId(applicationContext)
            if (db.workDao().pending(source).isEmpty()) {
                LibraryLookups(applicationContext, db, AppSettings.getInstance(applicationContext)).drain()
                db.lookups().next()?.let { schedule(applicationContext, it) }
            } else schedule(applicationContext)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }

    private suspend fun setup(): Result {
        if (RhythmApplication.installed) return Result.success()
        val app = applicationContext
        var setup: InitialSetup? = null
        val original = RhythmDatabase.openLibrary(app)
        return try {
            RestoreSession(app, original).use { session ->
                InitialSetup(app, original, session, progress = {
                    setProgressAsync(workDataOf("phase" to it.job.substringBefore('/'), "done" to it.done, "total" to it.total))
                }).also { setup = it }.start(false, inputData.getString("keep"), budget = 4_096,
                    deferAnalysis = inputData.getBoolean("deferAnalysis", false))
            }
            Result.success()
        } catch (next: SetupContinuation) {
            if (!next.changed) {
                enqueue(app, inputData)
            } else {
                val attempts = inputData.getInt("changes", 0)
                if (attempts >= 2) return Result.success(workDataOf("blocked" to true, "code" to "verify-CHANGED"))
                // Keep the durable source and grants, never replay an answer on a changed input.
                enqueue(app, workDataOf("setup" to true, "changes" to attempts + 1))
            }
            Result.success()
        } catch (_: SearchBlocked) {
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.success(workDataOf("blocked" to true, "code" to setupStopCode(setup?.checkpoint, e)))
        } finally {
            original.close()
        }
    }

    companion object {
        private const val QUEUE = "recording-inventory"

        // Append before exit so a concurrent publication cannot lose its wake-up to KEEP.
        private fun enqueue(context: Context, data: androidx.work.Data, after: Long = 0, startup: Boolean = false) {
            // A delayed retry must never hold a new scan behind a provider's backoff.
            val delay = (after - System.currentTimeMillis()).coerceAtLeast(0)
            val request = OneTimeWorkRequestBuilder<RecordingWorker>()
                .setInputData(if (delay > 0) workDataOf("wake" to true) else data)
                .setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
            val policy = when {
                delay > 0 -> ExistingWorkPolicy.REPLACE
                startup -> ExistingWorkPolicy.KEEP
                else -> ExistingWorkPolicy.APPEND_OR_REPLACE
            }
            WorkManager.getInstance(context).enqueueUniqueWork(if (delay > 0) "$QUEUE-wake" else QUEUE, policy, request)
                .also { if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) it.result.get() }
        }

        internal fun schedule(context: Context, after: Long = 0, startup: Boolean = false) =
            enqueue(context, androidx.work.Data.EMPTY, after, startup)

        internal fun pauseSetup(context: Context) {
            if (!RhythmApplication.installed) WorkManager.getInstance(context).cancelUniqueWork(QUEUE)
        }

        internal suspend fun awaitSetup(context: Context, start: Boolean, keep: String?,
                                        deferAnalysis: Boolean, waiting: () -> Unit,
                                        progress: (SetupProgress) -> Unit) {
            val manager = WorkManager.getInstance(context)
            val prior = manager.getWorkInfosForUniqueWorkFlow(QUEUE).first().filter { it.state.isFinished }.map { it.id }.toSet()
            if (start) enqueue(context, workDataOf("setup" to true, "keep" to keep,
                "deferAnalysis" to deferAnalysis))
            val finished = manager.getWorkInfosForUniqueWorkFlow(QUEUE).first { infos ->
                if (infos.any { !it.state.isFinished }) waiting()
                val active = infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                active?.progress?.let { data ->
                    data.getString("phase")?.let { phase ->
                        progress(SetupProgress(phase, data.getInt("done", 0), data.getInt("total", 0)))
                    }
                }
                infos.none { !it.state.isFinished }
            }
            InitialSetup.awaitIdle()
            if (start) finished.firstOrNull { it.id !in prior &&
                (it.outputData.getBoolean("blocked", false) || it.state == WorkInfo.State.FAILED) }?.let {
                throw SetupStopped(it.outputData.getString("code") ?: "worker-STOP")
            }
        }

        internal suspend fun drain(context: Context, db: RhythmDatabase, inventory: MediaInventory,
                                   limit: Int = Int.MAX_VALUE) {
            var remaining = limit
            val installation = snapshotSourceId(context)
            val journal = RecordingJournal(db, installation)
            val assets = CurrentAsset(context, db, inventory)
            while (true) {
                val batch = db.workDao().pending(installation)
                if (batch.isEmpty()) return
                for (work in batch) {
                    if (remaining-- <= 0) return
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
