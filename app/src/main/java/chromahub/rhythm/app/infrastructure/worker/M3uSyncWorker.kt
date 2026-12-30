/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.infrastructure.worker

import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.features.local.data.repository.PlaylistDocument
import chromahub.rhythm.app.features.local.data.repository.PlaylistSync
import android.content.Context
import android.util.Log
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.util.PlaylistImportExportUtils
import chromahub.rhythm.app.util.diagnostics.SessionMarker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException

/** The manual and scheduled actions share this single, grant-bound SAF path. */
class M3uSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = SessionMarker.traceWorker(applicationContext, "m3u_sync") {
        withContext(Dispatchers.IO) {
            val settings = AppSettings.getInstance(applicationContext)
            val syncUriRaw = settings.playlistSyncUri.value
                ?.takeIf { it.isNotBlank() } ?: return@withContext Result.success()

            val tree = syncUriRaw.toUri()
            fun granted() = settings.playlistSyncUri.value == syncUriRaw && settings.hasPlaylistGrant(tree)
            if (!granted()) return@withContext Result.failure()
            val selected = DocumentFile.fromTreeUri(applicationContext, tree) ?: return@withContext Result.failure()
            val folder = applicationContext.packageName
            val root = selected.findFile(folder) ?: selected.createDirectory(folder) ?: return@withContext Result.failure()
            if (!root.isDirectory || !root.canRead() || !root.canWrite()) return@withContext Result.failure()

            val db = RhythmDatabase.getInstance(applicationContext)
            val sync = PlaylistSync(db, CurrentAsset(applicationContext, db))
            val documents = root.listFiles().filter {
                it.isFile && it.name?.substringAfterLast('.')?.lowercase() in setOf("m3u", "m3u8")
            }
            val remote = documents.groupBy { normalizeSyncKey(checkNotNull(it.name).substringBeforeLast('.')) }
            val local = db.playlistDao().getAllPlaylists().groupBy { normalizeSyncKey(it.name) }
            var conflict = false
            for ((key, matches) in local) {
                val playlist = matches.singleOrNull()
                if (playlist == null || remote[key].orEmpty().size > 1) {
                    conflict = true
                    continue
                }
                if (!granted()) return@withContext Result.failure()
                try {
                    val known = db.playlistState().documents(playlist.id)
                    val tracked = documents.singleOrNull { file -> known.any { it.uri == file.uri.toString() } }
                    val existing = tracked ?: remote[key]?.single()
                    if (existing == null && (known.isNotEmpty() || !sync.canCreate(playlist.id))) {
                        conflict = true
                        continue
                    }
                    val file = existing ?: checkNotNull(root.createFile(
                        PlaylistImportExportUtils.PlaylistExportFormat.M3U8.mimeType,
                        PlaylistImportExportUtils.sanitizeFileName(playlist.name) + ".m3u8"))
                    val doc = managedDocument(applicationContext, settings, tree, file)
                    if (!sync.sync(doc, playlist.id, existing == null)) conflict = true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    conflict = true
                }
            }
            if (conflict) Result.failure() else Result.success()
        }
    }

    companion object {
        private const val TAG = "M3uSyncWorker"
        internal const val UNIQUE_WORK_NAME = "rhythm_m3u8_saf_sync"
        internal fun normalizeSyncKey(name: String): String =
            java.text.Normalizer.normalize(PlaylistImportExportUtils.sanitizeFileName(name).trim(),
                java.text.Normalizer.Form.NFC).lowercase()

        suspend fun awaitSync(context: Context) {
            val manager = WorkManager.getInstance(context)
            val request = OneTimeWorkRequestBuilder<M3uSyncWorker>().build()
            manager.enqueueUniqueWork(UNIQUE_WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request).result.get()
            val info = manager.getWorkInfoByIdFlow(request.id).first { it?.state?.isFinished == true }
            check(info?.state == androidx.work.WorkInfo.State.SUCCEEDED)
        }

        fun enqueue(context: Context) {
            runCatching {
                val request = OneTimeWorkRequestBuilder<M3uSyncWorker>().build()
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.APPEND_OR_REPLACE,
                    request
                )
            }.onFailure { e ->
                Log.w(TAG, "Unable to enqueue M3uSyncWorker", e)
            }
        }
    }
}

internal fun managedDocument(
    context: Context, settings: AppSettings, tree: android.net.Uri, file: DocumentFile
): PlaylistDocument {
    val resolver = context.contentResolver
    return object : PlaylistDocument {
        override val uri = file.uri.toString()
        override val directory get() = PlaylistImportExportUtils.getM3uDirectoryPath(context, file.uri)
        override fun granted() = settings.playlistSyncUri.value == tree.toString() &&
            settings.hasPlaylistGrant(tree) && file.canRead() && file.canWrite()
        override fun read(): ByteArray {
            check(granted())
            return checkNotNull(resolver.openInputStream(file.uri)).use { it.readBytes() }
        }
        override fun write(bytes: ByteArray) {
            check(granted())
            checkNotNull(resolver.openOutputStream(file.uri, "wt")).use { it.write(bytes) }
        }
    }
}
