package chromahub.rhythm.app

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import chromahub.rhythm.app.core.domain.backup.BackupArchive
import chromahub.rhythm.app.core.domain.backup.BackupRestoreManager
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.infrastructure.provider.RhythmAlbumArtProvider
import chromahub.rhythm.app.infrastructure.service.MediaPlaybackService
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.presentation.viewmodel.AppUpdaterViewModel
import chromahub.rhythm.app.util.GsonUtils
import chromahub.rhythm.app.util.PlaylistImportExportUtils
import chromahub.rhythm.app.util.PlaylistImportExportUtils.PlaylistExportFormat
import chromahub.rhythm.app.worker.UpdateNotificationWorker
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class PersonalInstallationTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val settings = AppSettings.getInstance(app)
    private val staleTree = "content://example.invalid/tree/old"

    @Test
    fun identityAndPrivateActionsFollowTheInstalledVariant() {
        assertEquals("app.nima.rhythm.debug", app.packageName)
        assertEquals("Rhythm Personal", app.applicationInfo.loadLabel(app.packageManager).toString())
        assertEquals(0, app.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        assertEquals("${app.packageName}.action.PLAY_PAUSE", MediaPlaybackService.ACTION_PLAY_PAUSE)
        assertEquals("${app.packageName}.albumart", RhythmAlbumArtProvider.PROVIDER_AUTHORITY)
        val old = "content://chromahub.rhythm.app.albumart/song/42?albumId=2"
        val restored = GsonUtils.gson.fromJson(GsonUtils.gson.toJson(old), Uri::class.java)
        assertEquals("content://${app.packageName}.albumart/song/42?albumId=2", restored.toString())
    }

    @Test
    fun restoreCannotAuthorizeWorkOrCompleteSetup() = runBlocking {
        val manager = BackupRestoreManager(app, settings, RhythmDatabase.getInstance(app))
        val general = AppSettings.BackupRestoreSections(true, false, false)
        val stale = JSONObject()
            .put("playlist_sync_uri", staleTree)
            .put("personal_playlist_sync_uri", staleTree)
            .put("backup_location", "content://chromahub.rhythm.app.provider/old")
            .put("auto_backup_enabled", true)
            .put("personal_auto_backup_enabled", true)
            .put("initial_media_scan_completed", true)
            .put("onboarding_completed", true)
            .put("updates_enabled", true)
            .put("auto_check_for_updates", true)
        val payload = JSONObject().put("preferences", stale).put("backup_version", 5).toString()
        settings.setPlaylistSyncUri(staleTree)
        assertNull(settings.playlistSyncUri.value)
        assertFalse(settings.prefs.contains("personal_playlist_sync_uri"))
        val before = settings.prefs.all.filterKeys(stale::has)
        repeat(2) {
            assertTrue(manager.restoreFromBackupPayload(payload, general))
            assertEquals(before, settings.prefs.all.filterKeys(stale::has))
            assertNull(settings.playlistSyncUri.value)
            assertFalse(settings.updatesEnabled.value)
            val archive = BackupArchive.createArchiveBytes(manager.createBackupPayload(general))
            val prefs = JSONObject(BackupArchive.readPayload(archive)).getJSONObject("preferences")
            assertFalse(stale.keys().asSequence().any(prefs::has))
        }
    }

    @Test
    fun pendingWorkAndDownloadedApksCannotReactivateTheUpdater() {
        val work = WorkManager.getInstance(app)
        val request = OneTimeWorkRequestBuilder<UpdateNotificationWorker>()
            .setInitialDelay(1, TimeUnit.DAYS).build()
        work.enqueue(request).result.get(10, TimeUnit.SECONDS)
        val downloads = app.getSharedPreferences("app_updater_downloads", Context.MODE_PRIVATE)
        downloads.edit().putString("downloaded_file", "/sdcard/Download/upstream.apk").apply()
        settings.setUpdatesEnabled(true)
        settings.triggerImmediateUpdateCheck()
        assertEquals(WorkInfo.State.CANCELLED, work.getWorkInfoById(request.id).get(10, TimeUnit.SECONDS)?.state)
        val updater = AppUpdaterViewModel(app)
        updater.forceUpdateAvailable(true)
        updater.checkForUpdates(force = true)
        updater.resumeDownload()
        updater.downloadUpdate()
        updater.installDownloadedApk()
        assertFalse(settings.updatesEnabled.value)
        assertFalse(updater.updateAvailable.value)
        assertFalse(updater.isDownloading.value)
        assertNull(updater.downloadedFile.value)
        assertTrue(downloads.all.isEmpty())
    }

    @Test
    fun manualPlaylistExportsStayInTheAppDirectory() {
        val playlist = Playlist("fixture", "Synthetic")
        val single = PlaylistImportExportUtils.exportPlaylist(app, playlist, PlaylistExportFormat.M3U8).getOrThrow()
        val bundle = PlaylistImportExportUtils.exportAllPlaylists(app, listOf(playlist), PlaylistExportFormat.M3U8).getOrThrow()
        try {
            assertTrue(single.startsWith(app.getExternalFilesDir(null)!!))
            assertEquals(single.parentFile, bundle.parentFile)
            assertTrue(single.readText().startsWith("#EXTM3U"))
            ZipFile(bundle).use { assertNotNull(it.getEntry("Synthetic.m3u8")) }
        } finally {
            single.delete()
            bundle.delete()
        }
    }
}
