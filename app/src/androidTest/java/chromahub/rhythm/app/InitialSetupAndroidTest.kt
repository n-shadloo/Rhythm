package chromahub.rhythm.app

import android.content.ContentValues
import chromahub.rhythm.app.core.domain.backup.checkReferences
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistEntity
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistSongEntity
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.features.local.data.repository.PlaylistStore
import android.os.Bundle
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import chromahub.rhythm.app.infrastructure.service.player.RESTORE_QUEUE
import chromahub.rhythm.app.infrastructure.service.player.RhythmMediaDataSourceFactory
import chromahub.rhythm.app.infrastructure.service.player.queueItem
import chromahub.rhythm.app.infrastructure.service.player.resolveQueue
import chromahub.rhythm.app.infrastructure.service.player.shuffleIndices
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.Player
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.local.data.database.entity.toEntity
import chromahub.rhythm.app.infrastructure.service.player.Release
import chromahub.rhythm.app.core.domain.scan.setupStopCode
import chromahub.rhythm.app.core.domain.scan.decide
import chromahub.rhythm.app.core.domain.scan.reviewTarget
import chromahub.rhythm.app.core.domain.scan.undoReview
import chromahub.rhythm.app.core.domain.scan.Decision
import chromahub.rhythm.app.network.Field
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.core.domain.scan.editCatalog
import chromahub.rhythm.app.features.local.data.repository.SavedLibrary
import chromahub.rhythm.app.infrastructure.service.player.OCCURRENCE
import chromahub.rhythm.app.infrastructure.service.player.PreloadController
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.infrastructure.service.player.QueueFilters
import chromahub.rhythm.app.infrastructure.service.player.TemporaryQueue
import chromahub.rhythm.app.infrastructure.service.player.ListeningItem
import chromahub.rhythm.app.infrastructure.service.player.ListeningMeter
import chromahub.rhythm.app.infrastructure.service.player.ListeningRecorder
import chromahub.rhythm.app.infrastructure.service.player.ServiceQueue
import chromahub.rhythm.app.infrastructure.service.player.occurrence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import android.content.ContextWrapper
import android.provider.MediaStore
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.core.domain.backup.ForkArchive
import chromahub.rhythm.app.core.domain.backup.InitialSetup
import chromahub.rhythm.app.core.domain.backup.RestoreCatalog
import chromahub.rhythm.app.core.domain.backup.RestoreGeneration
import chromahub.rhythm.app.core.domain.backup.RestoreSession
import chromahub.rhythm.app.core.domain.backup.SearchBlocked
import chromahub.rhythm.app.core.domain.backup.SetupJob
import chromahub.rhythm.app.core.domain.backup.SetupRun
import chromahub.rhythm.app.core.domain.backup.SnapshotCapture
import chromahub.rhythm.app.core.domain.backup.installedRun
import chromahub.rhythm.app.core.domain.scan.LocalFingerprints
import chromahub.rhythm.app.core.domain.scan.MediaScanEngine
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.MediaScanMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class InitialSetupAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    @get:Rule val temp = TemporaryFolder(app.cacheDir)
    @get:Rule val helper = MigrationTestHelper(instrumentation, RestoreCatalog::class.java)
    private val keys = mutableSetOf<String>()
    private val context = object : ContextWrapper(app) {
        override fun getApplicationContext() = this
        override fun getNoBackupFilesDir() = temp.root.resolve("private").apply { mkdirs() }
        override fun getFilesDir() = temp.root.resolve("files").apply { mkdirs() }
        override fun getCacheDir() = temp.root.resolve("cache").apply { mkdirs() }
        override fun getDatabasePath(name: String) = temp.root.resolve(name)
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("${temp.root.name}_$name".also { keys.add(it) }, mode)
    }

    @Test fun migrationRetainsRecoveryWithoutGrantingEntry() {
        val name = "setup-migration"
        helper.createDatabase(name, 1).apply {
            execSQL("INSERT INTO personal_restore VALUES (1,'selected','safe','held','overlap')")
            close()
        }
        helper.runMigrationsAndValidate(name, 3, true).apply {
            query("SELECT active,rescue,pending,checkpoint FROM personal_restore").use {
                check(it.moveToFirst())
                assertEquals(listOf("selected", "safe", "held", "overlap"), (0..3).map(it::getString))
            }
            query("SELECT * FROM setup_run").use { assertEquals(0, it.count) }
            close()
        }
    }

    @Test fun previousSetupDistinguishesCompletedFromUnfinishedOnUpgrade() {
        for (complete in listOf(false, true)) {
            val name = "setup-migration-$complete"
            val hash = chromahub.rhythm.app.core.domain.backup.BackupArchive.sha256Hex(
                "run|here|null|UTC|false|10|revision|children".toByteArray())
            helper.createDatabase(name, 2).apply {
                execSQL("""INSERT INTO setup_run VALUES
                    (1,'run','here',NULL,'UTC',0,10,'revision','children',?)""", arrayOf(if (complete) hash else null))
                execSQL("INSERT INTO setup_job VALUES ('scan','run','revision',NULL,'verified',1)")
                close()
            }
            helper.runMigrationsAndValidate(name, 3, true).close()
            val catalog = androidx.room.Room.databaseBuilder(app, RestoreCatalog::class.java, name).build()
            try {
                val dao = catalog.setup()
                assertEquals("run", dao.run()?.id)
                assertEquals(complete, dao.admitted("here", null) != null)
                assertNull(dao.admitted("elsewhere", null))
                assertEquals("verified", dao.jobs().single().outcome)
            } finally { catalog.close() }
        }
    }

    private fun fixture(block: suspend (RhythmDatabase, RestoreSession) -> Unit) = runBlocking {
        check(RestoreSession.directory(context).mkdir())
        val original = RhythmDatabase.openLibrary(context)
        try {
            RestoreSession(context, original).use { block(original, it) }
        } finally {
            original.close()
            keys.forEach(app::deleteSharedPreferences)
        }
    }

    private fun isolate(scope: android.content.Context) {
        AppSettings(scope, setup = true).apply {
            setMediaScanMode(MediaScanMode.WHITELIST)
            if (folder.isDirectory) addFolderToWhitelist(folder.path)
        }
    }

    private val folder get() = android.os.Environment.getExternalStorageDirectory().resolve("Music/${temp.root.name}")

    @Test fun eachProducerAndItsFinalChildBlockPublication() = fixture { _, session ->
        val dao = session.catalog.setup()
        val start = SetupRun(installation = "here", source = null, cutoff = 10, revision = "one", search = false)
        dao.begin(start)
        assertThrows(IllegalStateException::class.java) { dao.publish(start, "one", null) }
        val children = listOf("audio", "quality", "identify", "review", "art", "cover", "lyrics").map {
            SetupJob("$it/7", start.id, "one", "scan")
        } + listOf("duplicates", "queue", "effects", "export", "lookups").map {
            SetupJob(it, start.id, "one", "scan")
        }
        val run = dao.closeEnrollment(start, children)
        val jobs = dao.jobs()
        assertEquals(20, jobs.size)
        for (job in jobs) {
            assertNull(dao.admitted("here", null))
            assertThrows(IllegalStateException::class.java) { dao.publish(run, "one", null) }
            assertEquals(0, dao.settle(job.name, "other", "one", "verified"))
            assertEquals(1, dao.settle(job.name, run.id, "one", "verified"))
        }
        for (name in listOf("quality/7", "duplicates", "history")) {
            val db = session.catalog.openHelper.writableDatabase
            db.execSQL("UPDATE setup_job SET outcome='deferred' WHERE name=?", arrayOf(name))
            assertThrows(IllegalStateException::class.java) { dao.publish(run, "one", null) }
            db.execSQL("UPDATE setup_job SET outcome='verified' WHERE name=?", arrayOf(name))
        }
        // With all other work verified, withhold just the final receipt of each producer.
        for (job in jobs) {
            session.catalog.openHelper.writableDatabase.execSQL(
                "UPDATE setup_job SET outcome=NULL WHERE name=?", arrayOf(job.name))
            assertThrows(IllegalStateException::class.java) { dao.publish(run, "one", null) }
            assertEquals(1, dao.settle(job.name, run.id, "one", "verified"))
        }
        assertThrows(IllegalStateException::class.java) { dao.publish(run, "two", null) }
        assertThrows(IllegalStateException::class.java) { dao.publish(run, "one", "other") }
        assertThrows(IllegalStateException::class.java) { dao.closeEnrollment(start, emptyList()) }
        dao.publish(run, "one", null)
        assertEquals(start.id, dao.admitted("here", null)?.id)
        assertNull(dao.admitted("copied", null))
        assertThrows(IllegalStateException::class.java) { dao.publish(run, "one", null) }
    }

    @Test fun interruptedHistoryShowsOnlyTheCheckpointAndResumes() = fixture { db, session ->
        isolate(context)
        val setup = InitialSetup(context, db, session, { "one" }, progress = {
            if (it.job == "history") throw java.io.IOException("private file name")
        })
        val failure = runCatching { setup.start(false) }.exceptionOrNull()
        assertEquals("H1-IO", setupStopCode(setup.checkpoint, failure as Exception))
        assertEquals("audio-ACCESS", setupStopCode("audio/private-id", SecurityException("private path")))
        assertEquals("start-CHECK", setupStopCode("private title", IllegalStateException("private value")))
        assertNull(installedRun(context))
        val id = session.catalog.setup().run()!!.id
        assertEquals(id, InitialSetup(context, db, session, { "one" }).start(false).id)
        assertEquals(id, installedRun(context)?.id)
    }

    @Test fun unavailableVolumeKeepsTheOriginalSourceChoiceAndRun() = fixture { db, session ->
        isolate(context)
        val unavailable = InitialSetup(context, db, session, revision = { error("missing volume") })
        check(runCatching { unavailable.start(false) }.isFailure)
        val waiting = checkNotNull(session.catalog.setup().run())
        assertNull(installedRun(context))
        val restored = InitialSetup(context, db, session, { "mounted" }).start(true)
        assertEquals(waiting.id, restored.id)
        assertFalse(restored.search)
    }

    @Test fun failedEffectAndLateRevisionResumeWithoutPublishingPartialWork() = fixture { db, session ->
        isolate(context)
        val prefs = context.getSharedPreferences("rhythm_preferences", 0)
        check(prefs.edit().putBoolean("initial_media_scan_completed", true)
            .putBoolean("onboarding_completed", true).putBoolean("auto_play_on_launch", true).commit())
        assertNull(installedRun(context))
        var revision = "one"
        val setup = InitialSetup(context, db, session, revision = { revision }, progress = {
            if (it.job == "references") error("interrupted")
        })
        check(runCatching { setup.start(false) }.isFailure)
        val id = session.catalog.setup().run()!!.id
        assertNull(installedRun(context))
        val next = InitialSetup(context, db, session, revision = { revision }, progress = {
            check(it.job != "scan")
            if (it.job == "verify") revision = "two"
        })
        check(runCatching { next.start(false) }.isFailure)
        assertNull(installedRun(context))
        val final = InitialSetup(context, db, session, revision = { revision }).start(false)
        assertEquals(id, final.id)
        assertEquals("two", final.revision)
        assertFalse(prefs.getBoolean("auto_play_on_launch", true))
        assertEquals(final, installedRun(context))
        assertEquals(final, InitialSetup(context, db, session, progress = { error("replayed") }).start(false))
        context.noBackupFilesDir.resolve("installation").writeText("another")
        assertNull(installedRun(context))
    }

    @Test fun officialMissingSlotIsPreservedButNeverPlayable() = fixture { db, session ->
        val source = RestoreGeneration(context, temp.newFolder("official"))
        isolate(source)
        source.filesDir.mkdirs()
        val file = source.read { library ->
            val playlists = library.playlistDao()
            playlists.insertPlaylist(PlaylistEntity("owner", "Old", 1, 2, null))
            playlists.insertPlaylistSongs(listOf(PlaylistSongEntity("owner", "42", 0)))
            // A broken reference without a preserved recording must still block setup.
            assertTrue(runCatching { checkReferences(source, library) }.isFailure)
            val song = SongEntity("42", "Absent", "Artist", "Album", "7", 90000,
                "unavailable:42", null, 1, 0, null, 1000, 1000, null, null, null, null, null,
                path = "/storage/emulated/0/Music/Absent.flac")
            library.recordingDao().insert(listOf(Recording(song, null, 1000, "official_missing", "unresolved", 1, 1)))
            checkReferences(source, library)
            ForkArchive.publish(temp.root, "synthetic") {
                SnapshotCapture(source, library).capture(it, null) { null }
            }.file
        }
        file.inputStream().use { session.restore(it, "synthetic") }
        val run = InitialSetup(context, db, session, { "one" }).start(false)
        assertEquals(run, installedRun(context))
        RestoreGeneration(context, RestoreSession.directory(context).resolve(run.id)).read { library ->
            val list = PlaylistStore(library).read("owner").single()
            assertEquals(1, list.unavailableCount)
            assertTrue(list.songs.isEmpty())
            assertEquals(listOf("42"), library.playlistDao().getSongIdsForPlaylist("owner"))
            assertEquals("Absent", library.recordingDao().recording("42")?.song?.title)
            assertNull(library.recordingDao().binding("42"))
        }
    }

    @Test fun sealedImportOpensOnlyItsVerifiedCopyAndReexportsWithoutAuthority() = fixture { db, session ->
        val source = RestoreGeneration(context, temp.newFolder("snapshot"))
        isolate(source)
        source.filesDir.mkdirs()
        source.filesDir.resolve("lyrics").mkdir()
        source.filesDir.resolve("lyrics/fixture.json").writeText("{}")
        val file = source.read { library ->
            library.openHelper.writableDatabase.execSQL(
                "INSERT INTO listening_spans VALUES(1,'old','T','A','B',NULL,1,11,10,0)")
            ForkArchive.publish(temp.root, "synthetic") {
                SnapshotCapture(source, library).capture(it, null) { null }
            }.file
        }
        check(runCatching { session.restore("broken".byteInputStream(), "synthetic") }.isFailure)
        check(runCatching { InitialSetup(context, db, session, { "one" }).start(false) }.isFailure)
        file.inputStream().use { session.restore(it, "synthetic") }
        assertNull(installedRun(context))
        val final = InitialSetup(context, db, session, { "one" }).start(false)
        check(final.source != null)
        assertEquals(final, installedRun(context))
        assertEquals(0, db.listeningStatsDao().getSpanCount())
        val target = RestoreGeneration(context, RestoreSession.directory(context).resolve(final.id))
        target.read { library ->
            assertEquals(1, library.listeningStatsDao().getSpanCount())
            assertEquals("{}", target.filesDir.resolve("lyrics/fixture.json").readText())
            val copy = ForkArchive.publish(temp.root, "synthetic") {
                SnapshotCapture(target, library).capture(it, null) { null }
            }
            assertTrue(copy.report.entries.keys.none { it.contains("setup_") || it.contains("selection.db") })
            assertEquals(copy.report, ForkArchive.inspect(copy.file, "synthetic"))
        }
        session.selected { _, original -> assertEquals(1, original.listeningStatsDao().getSpanCount()) }
    }

    @Test fun failedHistoryWriteCannotSettleOrUnlock() = fixture { db, session ->
        isolate(context)
        val history = context.filesDir.resolve("playback_history.json")
        history.writeText("""[{"songId":"gone","timestamp":20,"durationMs":10}]""")
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER block_insert BEFORE INSERT ON personal_occurrences
            BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END""")
        val setup = InitialSetup(context, db, session, { "one" })
        check(runCatching { setup.start(false) }.isFailure)
        assertNull(installedRun(context))
        assertEquals(0, db.listeningStatsDao().getSpanCount())
        assertNull(session.catalog.setup().jobs().single { it.name == "history" }.outcome)
        sql.execSQL("DROP TRIGGER block_insert")
        repeat(2) { setup.start(false) }
        assertEquals(0, db.listeningStatsDao().getSpanCount())
        assertEquals("gone", db.historyDao().occurrences("library").single().originalId)
    }

    @Test fun tenThousandSetupChildrenCannotPublishAheadOfTheLastReceipt() = fixture { _, session ->
        val dao = session.catalog.setup()
        val start = SetupRun(installation = "fixture", source = null, cutoff = 1, revision = "same", search = true)
        dao.begin(start)
        val run = dao.closeEnrollment(start, (1..10_000).map {
            SetupJob("lyrics/$it", start.id, start.revision, "scan")
        })
        session.catalog.runInTransaction {
            for (job in dao.jobs()) {
                val result = if (job.name == "lyrics/9999") "offline" else "verified"
                check(dao.settle(job.name, run.id, run.revision, result) == 1)
            }
        }
        assertThrows(IllegalStateException::class.java) { dao.publish(run, run.revision, null) }
        assertNull(dao.admitted("fixture", null))
        assertEquals(1, dao.settle("lyrics/9999", run.id, run.revision, "no-match"))
        dao.publish(run, run.revision, null)
        assertEquals(run.id, dao.admitted("fixture", null)?.id)
    }

    @Test fun boundedSetupResumesAtEachChildAndPublishesOnlyAfterVerification() = withAudio { db, session, _ ->
        isolate(context)
        var resumes = 0
        while (true) {
            val result = runCatching {
                InitialSetup(context, db, session, revision = { "stable" }).start(false, budget = 2)
            }
            if (result.isSuccess) break
            assertTrue(result.exceptionOrNull().toString(),
                result.exceptionOrNull() is chromahub.rhythm.app.core.domain.backup.SetupContinuation)
            assertNull(installedRun(context))
            check(++resumes < 40)
        }
        assertTrue(resumes >= 5)
        assertTrue(session.catalog.setup().jobs().all { it.attempts == 1 })
        assertTrue(installedRun(context) != null)
        val settings = AppSettings(context, setup = true)
        if (settings.defaultPlaylistsEnabled.value && settings.smartPlaylistRecentlyAdded.value)
            assertEquals(db.songDao().getAllSongs().map { it.id }, db.playlistDao().getSongIdsForPlaylist("2"))
        val engine = MediaScanEngine(context, db, settings)
        repeat(2) {
            engine.performScan()
            assertNull(db.lookups().next())
        }
    }

    @Test fun copiedSelectionCannotOpenOnAnotherLineage() = fixture { db, session ->
        isolate(context)
        val ready = InitialSetup(context, db, session).start(false)
        assertEquals(ready, installedRun(context))
        context.noBackupFilesDir.resolve("snapshot-source").writeText(java.util.UUID.randomUUID().toString())
        assertNull(installedRun(context))
    }

    @Test fun lateRevisionWithoutVisibleTitleChangeBlocksPublication() = withAudio { db, session, _ ->
        isolate(context)
        val setup = InitialSetup(context, db, session, progress = {
            if (it.job == "verify") db.openHelper.writableDatabase.execSQL(
                "UPDATE personal_recordings SET revision=revision+1")
        })
        assertTrue(runCatching { setup.start(false) }.isFailure)
        assertNull(installedRun(context))
        assertTrue(runCatching { InitialSetup(context, db, session).start(false) }.isFailure)
    }

    @Test fun lateReaderDriftCannotPublish() = withAudio { db, session, _ ->
        isolate(context)
        var changed = false
        val setup = InitialSetup(context, db, session, { "stable" }, progress = {
            if (it.job == "verify") {
                db.openHelper.writableDatabase.execSQL("UPDATE songs SET title='unreviewed'")
                changed = true
            }
        })
        assertTrue(runCatching { setup.start(false) }.isFailure)
        assertTrue(changed)
        assertNull(installedRun(context))
    }

    @Test fun identicalStampDoesNotHideLateContentChange() = withAudio { db, session, row ->
        isolate(context)
        var changed = false
        val setup = InitialSetup(context, db, session, { "stable" }, progress = {
            if (it.job == "verify") {
                val path = db.openHelper.readableDatabase.query("SELECT path FROM songs WHERE uri LIKE '%/$row'").use {
                    check(it.moveToFirst())
                    it.getString(0)
                }
                val file = java.io.File(path)
                val mtime = file.lastModified()
                java.io.RandomAccessFile(file, "rw").use { it.seek(16043); it.write(1) }
                check(file.setLastModified(mtime))
                changed = true
            }
        })
        assertTrue(runCatching { setup.start(false) }.isFailure)
        assertTrue(changed)
        assertNull(installedRun(context))
        val resumed = InitialSetup(context, db, session, { "stable" }).start(false)
        assertEquals(resumed, installedRun(context))
        assertEquals(1, db.songDao().getCount())
    }

    @Test fun refreshWaitsForImportsAndReusesVerifiedWork() = fixture { db, session ->
        isolate(context)
        val settings = AppSettings(context, setup = true)
        val privateLyrics = context.filesDir.resolve("lyrics").apply { mkdirs() }.resolve("unmatched.lrc")
        privateLyrics.writeText("synthetic")
        val ready = InitialSetup(context, db, session).start(false)
        fun copies() = db.openHelper.readableDatabase.query(
            "SELECT COUNT(*) FROM personal_operations WHERE kind='review'").use { check(it.moveToFirst()); it.getInt(0) }
        val preserved = copies()
        assertEquals(1, preserved)
        val repo = chromahub.rhythm.app.features.local.data.repository.MusicRepository(context, db, settings)
        suspend fun refresh(): List<chromahub.rhythm.app.shared.data.model.Song> {
            val songs = repo.refreshMusicData().first
            assertNull(db.lookups().next())
            assertEquals(ready, installedRun(context))
            return songs
        }
        withClip("incremental") { row ->
            settings.addFolderToWhitelist(folder.path)
            settings.setManualLibraryScanOnly(true)
            assertTrue(runCatching { repo.refreshMusicData(automatic = true) }.isFailure)
            assertEquals(0, db.songDao().getCount())
            settings.setManualLibraryScanOnly(false)
            val added = repo.refreshMusicData(automatic = true).first.single { it.uri.lastPathSegment == row }
            val receipts = db.lookups().rows(added.id)
            assertEquals(4, receipts.size)
            val revision = db.recordingDao().revision()
            val fingerprints = context.noBackupFilesDir.resolve("fingerprints")
            assertTrue(fingerprints.listFiles().orEmpty().none { it.name.startsWith("quality-") })
            val binding = checkNotNull(db.recordingDao().binding(added.id))
            LocalFingerprints.measure(context, db, binding)
            val cache = fingerprints.listFiles()!!.single { it.name.startsWith("quality-") }
            check(cache.setLastModified(100000L))
            repeat(2) {
                assertEquals(added, refresh().single { it.id == added.id })
                assertEquals(receipts, db.lookups().rows(added.id))
                assertEquals(revision, db.recordingDao().revision())
                assertEquals(100000L, cache.lastModified())
            }
            db.openHelper.writableDatabase.execSQL(
                "UPDATE personal_operations SET state='stale' WHERE kind='inventory' AND generation LIKE 'import%'")
            java.io.RandomAccessFile(checkNotNull(added.path), "rw").use { it.seek(16043); it.write(1) }
            val changed = refresh().single { it.uri.lastPathSegment == row }
            assertFalse(changed.id == added.id)
            assertEquals(changed, refresh().single { it.id == changed.id })
        }
        repeat(2) { assertTrue(refresh().none { it.path?.contains("incremental-${temp.root.name}") == true }) }
        assertEquals("synthetic", privateLyrics.readText())
        assertEquals(preserved, copies())
    }

    @Test fun deferredImportSurvivesRestartAndStillVerifiesTheTrack() = withAudio { db, session, _ ->
        val source = RestoreGeneration(context, temp.newFolder("snapshot"))
        source.filesDir.mkdirs()
        isolate(source)
        val file = source.read { library ->
            MediaScanEngine(source, library, AppSettings(source, setup = true)).performScan().single()
            ForkArchive.publish(temp.root, "synthetic") { SnapshotCapture(source, library).capture(it, null) { null } }.file
        }
        file.inputStream().use { session.restore(it, "synthetic") }
        val interrupted = runCatching {
            InitialSetup(context, db, session).start(false, budget = 1, deferAnalysis = true)
        }
        assertTrue(interrupted.exceptionOrNull() is chromahub.rhythm.app.core.domain.backup.SetupContinuation)
        assertNull(installedRun(context))
        val final = InitialSetup(context, db, session).start(false)
        assertEquals(final, installedRun(context))
        val jobs = session.catalog.setup().jobs()
        assertEquals(listOf("duplicates", "quality"), jobs.filter { it.outcome == "deferred" }
            .map { it.name.substringBefore('/') })
        for (step in listOf("history", "scan", "audio", "playlists", "queue", "verify"))
            assertEquals("verified", jobs.single { it.name.substringBefore('/') == step }.outcome)
    }

    @Test fun activeArchiveRebindsVerifiedBytesWithoutInheritingAuthority() = withAudio { db, session, _ ->
        val other = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = temp.root.resolve("other").apply { mkdirs() }
        }
        val source = RestoreGeneration(other, temp.newFolder("snapshot"))
        source.filesDir.mkdirs()
        isolate(source)
        lateinit var id: String
        val file = source.read { library ->
            val settings = AppSettings(source, setup = true)
            val song = MediaScanEngine(source, library, settings).performScan().single()
            id = song.id
            val target = checkNotNull(library.reviewTarget(source, id))
            check(library.decide(source, settings, target, target.review(fixtureEdition, listOf(fixtureEdition)), emptyMap()))
            val saved = SavedLibrary(source, settings, library)
            saved.favorites { it.add(id) }
            val queue = SavedQueue.import(listOf(id, id), listOf(id, id), 1, 123, "Test", false, 0)
            checkNotNull(saved.save(saved.load(), queue, emptyList()))
            ForkArchive.publish(temp.root, "synthetic") { SnapshotCapture(source, library).capture(it, null) { null } }.file
        }
        repeat(2) { file.inputStream().use { session.restore(it, "synthetic") } }
        assertNull(installedRun(context))
        val setup = InitialSetup(context, db, session)
        assertTrue(runCatching { setup.start(false) }.exceptionOrNull() is SearchBlocked)
        assertNull(installedRun(context))
        val final = setup.start(false, "accept/review/$id")
        val target = RestoreGeneration(context, RestoreSession.directory(context).resolve(final.id))
        target.read { live ->
            assertEquals(fixtureEdition.title, live.songDao().getSongById(id)?.title)
            assertEquals(id, CurrentAsset(target, live).resolve(id)?.id)
            assertEquals(listOf(id), live.savedStateDao().favorites())
            val queue = SavedQueue.decode(live.savedStateDao().checkpoint()!!.payload!!)
            assertEquals(listOf(id, id), queue.slots.map { it.id })
            assertEquals(123L, queue.position)
            assertNull(live.lookups().next())
        }
        assertEquals(final, installedRun(context))
    }

    @Test fun restoredProviderRowMayChangeOnlyAfterVerifyingTheSamePathAndBytes() = fixture { db, session ->
        val source = RestoreGeneration(object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = temp.root.resolve("source").apply { mkdirs() }
        }, temp.newFolder("source-library"))
        source.filesDir.mkdirs()
        lateinit var id: String
        lateinit var archive: java.io.File
        withClip("reinsert") {
            isolate(source)
            source.read { library ->
                val song = MediaScanEngine(source, library, AppSettings(source, setup = true)).performScan().single()
                id = song.id
                archive = ForkArchive.publish(temp.root, "synthetic") {
                    SnapshotCapture(source, library).capture(it, null) { null }
                }.file
            }
        }
        withClip("reinsert") { replacement ->
            archive.inputStream().use { session.restore(it, "synthetic") }
            val ready = InitialSetup(context, db, session).start(false)
            val target = RestoreGeneration(context, RestoreSession.directory(context).resolve(ready.id))
            target.read { live ->
                assertEquals(replacement, CurrentAsset(target, live).resolve(id)?.uri?.lastPathSegment)
                assertEquals(1, live.songDao().getCount())
            }
        }
    }

    @Test fun duplicateDecisionAndLastEffectBlockPublication() = withAudio { db, session, _ ->
        withClip("copy") {
            isolate(context)
            val setup = InitialSetup(context, db, session)
            assertTrue(runCatching { setup.start(false) }.exceptionOrNull() is SearchBlocked)
            val dao = session.catalog.setup()
            assertEquals("review", dao.jobs().single { it.name == "duplicates" }.outcome)
            assertNull(installedRun(context))
            val final = setup.start(false, "duplicates")
            assertEquals("kept", dao.jobs().single { it.name == "duplicates" }.outcome)
            assertEquals(2, db.songDao().getCount())
            assertEquals(final, installedRun(context))
        }
    }

    @Test fun staleOrPendingReaderCannotBeHiddenByLocalOnly() = withAudio { db, session, _ ->
        isolate(context)
        val setup = InitialSetup(context, db, session, progress = {
            if (it.job == "verify") db.openHelper.writableDatabase.execSQL(
                "UPDATE personal_lookups SET state='blocked' WHERE kind='cover'")
        })
        assertTrue(runCatching { setup.start(false) }.isFailure)
        assertNull(installedRun(context))
    }

    @Test fun lateStatisticsChangeBlocksEvenAfterRestart() = fixture { db, session ->
        isolate(context)
        val setup = InitialSetup(context, db, session, progress = {
            if (it.job == "verify") db.openHelper.writableDatabase.execSQL(
                "INSERT INTO song_engagements VALUES ('extra',7,77,1,0)")
        })
        assertTrue(runCatching { setup.start(false) }.isFailure)
        assertTrue(runCatching { InitialSetup(context, db, session).start(false) }.isFailure)
        assertNull(installedRun(context))
    }

    @Test fun verifyPendingCatalogChoiceWithinSetup() = withAudio { db, session, _ ->
        isolate(context)
        val settings = AppSettings(context, setup = true)
        val song = MediaScanEngine(context, db, settings).performScan().single()
        val target = checkNotNull(db.reviewTarget(context, song.id))
        val review = target.review(fixtureEdition, listOf(fixtureEdition))
        check(db.decide(context, settings, target, review, emptyMap()))
        val setup = InitialSetup(context, db, session)
        assertTrue(runCatching { setup.start(false) }.exceptionOrNull() is SearchBlocked)
        assertNull(installedRun(context))
        val job = session.catalog.setup().jobs().single { it.outcome == "review" }
        assertEquals("review/${song.id}", job.name)
        val ready = setup.start(false, "accept/${job.name}")
        assertEquals(fixtureEdition.title, db.songDao().getSongById(song.id)?.title)
        assertNull(db.reviewTarget(context, song.id)?.state?.pending)
        assertEquals(ready, installedRun(context))
    }

    @Test fun successfulEmptySearchIsANoMatch() = withAudio { db, session, id ->
        isolate(context)
        InitialSetup(context, db, session, revision = { "local" }, lookup = { false }).start(true)
        val key = db.songDao().getAllSongs().single { it.uri.endsWith("/$id") }.id
        assertTrue(key.startsWith("local_"))
        assertEquals("no-match", session.catalog.setup().jobs().single { it.name == "lyrics/$key" }.outcome)
    }

    @Test fun offlineRequiresRetryAndCandidateRequiresExplicitKeep() = withAudio { db, session, id ->
        isolate(context)
        var calls = 0
        val setup = InitialSetup(context, db, session, revision = { "local" }, lookup = {
            if (!it.uri.endsWith("/$id")) false else {
                calls++
                if (calls == 1) error("offline")
                true
            }
        })
        check(!(runCatching { setup.start(true) }.exceptionOrNull() as SearchBlocked).candidate)
        assertEquals(1, calls)
        assertNull(installedRun(context))
        check((runCatching { setup.start(true) }.exceptionOrNull() as SearchBlocked).candidate)
        val key = db.songDao().getAllSongs().single { it.uri.endsWith("/$id") }.id
        val job = "lyrics/$key"
        assertNull(installedRun(context))
        setup.start(true, keep = job)
        assertEquals("kept", session.catalog.setup().jobs().single { it.name == job }.outcome)
        assertEquals(2, calls)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun changedBytesAtSameLocatorCannotInheritHistory() = withAudio { db, _, row ->
        val engine = MediaScanEngine(context, db, AppSettings(context, setup = true))
        val before = engine.performScan().single { it.uri.lastPathSegment == row }
        db.openHelper.writableDatabase.execSQL("INSERT INTO song_engagements VALUES (?,7,77,1,0)", arrayOf(before.id))
        val assets = CurrentAsset(context, db)
        assertEquals(before.id, assets.preview(before)?.id)
        val item = db.resolveQueue(listOf(before.queueItem())).single()
        val factory = RhythmMediaDataSourceFactory.createResolvingDataSourceFactory(app, assets)
        fun readByte(): Int {
            val source = factory.createDataSource()
            try {
                source.open(androidx.media3.datasource.DataSpec.Builder().setUri(before.uri)
                    .setKey(checkNotNull(item.localConfiguration?.customCacheKey)).build())
                return source.read(ByteArray(1), 0, 1)
            } finally {
                source.close()
            }
        }
        assertEquals(1, readByte())
        val file = java.io.File(checkNotNull(before.path))
        val mtime = file.lastModified()
        java.io.RandomAccessFile(file, "rw").use { it.seek(16043); it.write(1) }
        check(file.setLastModified(mtime))
        assertThrows(java.io.IOException::class.java) { readByte() }
        assertNull(assets.forUri(before.uri))
        assertNull(assets.preview(before))
        val after = engine.performScan().single { it.uri.lastPathSegment == row }
        assertFalse(before.id == after.id)
        assertEquals(before.id, db.listeningStatsDao().getAllEngagements().single().songId)
    }

    @Test fun emptyWhitelistDoesNotDestroyOriginalDateOrEdits() = withAudio { db, _, row ->
        val settings = AppSettings(context, setup = true)
        val engine = MediaScanEngine(context, db, settings)
        val before = engine.performScan().single { it.uri.lastPathSegment == row }
        db.openHelper.writableDatabase.execSQL("UPDATE songs SET title='Edited' WHERE id=?", arrayOf(before.id))
        settings.setMediaScanMode(MediaScanMode.WHITELIST)
        assertTrue(engine.performScan(forceRefresh = true).isEmpty())
        settings.setMediaScanMode(MediaScanMode.BLACKLIST)
        val after = engine.performScan().single { it.uri.lastPathSegment == row }
        assertEquals("Edited", after.title)
        assertEquals(before.id, after.id)
        assertEquals(before.dateAdded, after.dateAdded)
    }

    @Test fun realMediaStoreMoveKeepsTheRecordingAndOriginalDate() = withAudio { db, _, row ->
        val settings = AppSettings(context, setup = true)
        val engine = MediaScanEngine(context, db, settings)
        val first = engine.performScan().single { it.uri.lastPathSegment == row }
        check(context.contentResolver.update(first.uri, ContentValues().apply {
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/step05/")
            put(MediaStore.Audio.Media.DISPLAY_NAME, "moved-${temp.root.name}.wav")
        }, null, null) == 1)
        val moved = engine.performScan().single { it.uri == first.uri }
        assertTrue(moved.path!!.contains("/Music/step05/moved-"))
        assertEquals(first.id, moved.id)
        assertEquals(first.dateAdded, moved.dateAdded)
        assertEquals(2, db.recordingDao().history().count { it.recordingId == first.id })
        assertEquals(moved.id, engine.performScan().single { it.uri == first.uri }.id)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun serviceRestoresExactPausedOccurrenceAndRebindsPreloadedQueue() = withAudio { db, _, row ->
        isolate(context)
        val settings = AppSettings(context, setup = true)
        val engine = MediaScanEngine(context, db, settings)
        val song = engine.performScan().single { it.uri.lastPathSegment == row }
        val library = SavedLibrary(context, settings, db)
        val original = checkNotNull(SavedQueue.import(listOf(song.id, song.id, song.id),
            listOf(song.id, song.id, song.id), 1, 313, "Synthetic", true, Player.REPEAT_MODE_ALL))
        val zone = java.time.ZoneId.of("UTC")
        val meter = ListeningMeter("test", zone)
        val current = ListeningItem(original.slots[1].token, "local", song.id, 1)
        db.listeningDao().commit(meter.sample(1, current, true, 1, 1))
        db.listeningDao().commit(meter.sample(1, current, false, 3001, 3001))
        val queue = original.copy(traversal = original.slots.reversed().map { it.token }, listenToken = meter.token)
        checkNotNull(library.save(library.load(), queue, emptyList()))
        withContext(Dispatchers.Main) {
            val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
            val assets = CurrentAsset(context, db)
            val factory = RhythmMediaDataSourceFactory.createMediaSourceFactory(app, assets)
            val player = ExoPlayer.Builder(app).setMediaSourceFactory(factory).build()
            var resets = 0
            val recorder = ListeningRecorder(db, scope, "test", zone) { error("Cannot save listen") }
            recorder.attach(player)
            val service = ServiceQueue(context, scope, { player }, db, settings, recorder) { resets++ }
            val command = SessionCommand(RESTORE_QUEUE, Bundle.EMPTY)
            val callback = object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo) =
                    MediaSession.ConnectionResult.accept(
                        MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(command).build(),
                        MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                    )

                override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand, args: Bundle) = service.restoreReply()
            }
            val session = MediaSession.Builder(app, player).setCallback(callback).setId("synthetic-rebind").build()
            val future = androidx.media3.session.MediaController.Builder(app, session.token).buildAsync()
            val controller = withContext(Dispatchers.IO) { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }
            val preload = PreloadController(app, settings)
            suspend fun requestQueue(): Bundle {
                val reply = controller.sendCustomCommand(command, Bundle.EMPTY)
                val result = withContext(Dispatchers.IO) { reply.get(10, java.util.concurrent.TimeUnit.SECONDS) }
                assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
                return result.extras
            }
            try {
                service.observe()
                val ack = requestQueue()
                assertTrue(ack.getBoolean("restored"))
                assertEquals(queue.slots[1].token, ack.getString(OCCURRENCE))
                assertEquals(1, player.currentMediaItemIndex)
                assertEquals(313L, player.currentPosition)
                assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
                assertTrue(player.shuffleModeEnabled)
                assertFalse(player.playWhenReady)
                assertFalse(player.isPlaying)
                withTimeout(6000) { while (controller.mediaItemCount != 3) delay(20) }
                assertEquals(queue.slots[1].token, controller.currentMediaItem?.occurrence)
                assertFalse(controller.playWhenReady)
                assertEquals(313L, controller.currentPosition)
                withTimeout(6000) { while (player.playbackState != Player.STATE_READY) delay(20) }
                assertNull(player.playerError)
                assertEquals(313L, player.currentPosition)
                val before = List(3) { player.getMediaItemAt(it) }
                preload.addOrUpdateQueue(before)
                preload.setPlayingIndex(1)
                assertTrue(preload.holdsQueueItem(before[2]))
                assertEquals(queue.listenToken, recorder.token)
                player.seekTo(2, 100)
                player.play()
                withTimeout(6000) { while (!player.isPlaying) delay(10) }
                delay(100)
                player.pause()
                player.seekTo(2, 427)
                check(recorder.cutoff())
                val paused = checkNotNull(db.listeningDao().latest())
                check(paused.slot == queue.slots[2].token && paused.durationMs > 0)
                service.capture()
                assertFalse(requestQueue().getBoolean("restored"))
                assertEquals(2, player.currentMediaItemIndex)
                assertEquals(427L, player.currentPosition)
                withContext(Dispatchers.IO) {
                    check(context.contentResolver.update(song.uri, ContentValues().apply {
                        put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/${temp.root.name}/step06/")
                        put(MediaStore.Audio.Media.DISPLAY_NAME, "moved-${temp.root.name}.wav")
                    }, null, null) == 1)
                    val moved = engine.performScan().single { it.id == song.id }
                    assertTrue(moved.path!!.contains("/Music/${temp.root.name}/step06/"))
                    assertNull(CurrentAsset(context, db).preview(song))
                    assertEquals(moved.id, CurrentAsset(context, db).preview(moved)?.id)
                }
                withTimeout(6000) { while (resets < 2) delay(20) }
                withTimeout(6000) { while (player.playbackState != Player.STATE_READY) delay(20) }
                assertNull(player.playerError)
                check(recorder.cutoff())
                assertEquals(paused.token, recorder.token)
                assertEquals(paused.durationMs, db.listeningDao().latest()?.durationMs)
                val rebound = db.listeningDao().deltas(paused.token).mapNotNull { it.rebind }
                assertTrue(rebound.size >= 2 && rebound.distinct().size == 1)
                val after = List(3) { player.getMediaItemAt(it) }
                preload.addOrUpdateQueue(after)
                assertFalse(preload.holdsQueueItem(before[2]))
                assertTrue(preload.holdsQueueItem(after[2]))
                assertEquals(before.map { it.occurrence }, after.map { it.occurrence })
                assertTrue(after.all { it.localConfiguration?.uri == song.uri })
                assertTrue(after.all { it.localConfiguration?.customCacheKey?.endsWith("/2/${song.id}") == true })
                assertFalse(player.playWhenReady)
                assertEquals(2, player.currentMediaItemIndex)
                assertEquals(427L, player.currentPosition)
                withTimeout(6000) { while (controller.currentMediaItemIndex != 2) delay(20) }
                assertEquals(queue.slots.map { it.token }, List(3) { controller.getMediaItemAt(it).occurrence })
                assertEquals(427L, controller.currentPosition)
                assertFalse(controller.playWhenReady)
                assertEquals(listOf(2, 1, 0), player.shuffleIndices()?.toList())
                player.shuffleModeEnabled = false
                val firstToken = queue.slots.first().token
                assertFalse(service.manualShuffle(firstToken, true, true))
                assertEquals(427L, player.currentPosition)
                player.seekTo(0, 123)
                assertTrue(service.manualShuffle(firstToken, true, true))
                assertEquals(firstToken, player.currentMediaItem?.occurrence)
                assertEquals(123L, player.currentPosition)
                assertTrue(service.manualShuffle(firstToken, false, true))
                assertEquals(queue.original, List(3) { player.getMediaItemAt(it).occurrence })
                assertEquals(123L, player.currentPosition)
                assertFalse(player.playWhenReady)
                player.seekTo(2, 427)
                service.capture()
                withTimeout(6000) {
                    while (SavedQueue.decode(checkNotNull(library.load().payload)).index != 2) delay(20)
                }
                settings.setQueuePersistenceEnabled(false)
                service.capture()
                assertNull(library.load().payload)
                service.restore()
                assertEquals(427L, player.currentPosition)
                assertFalse(player.isPlaying)
            } finally {
                recorder.release()
                ListeningRecorder.withCutoff(db) {}
                scope.cancel()
                controller.release()
                session.release()
                player.release()
                preload.release()
            }
        }
    }

    @Test fun realVolumeReportsItsUnfilteredCount() = fixture { db, _ ->
        val settings = AppSettings(context, setup = true)
        val engine = MediaScanEngine(context, db, settings)
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val count = checkNotNull(context.contentResolver.query(MediaStore.Audio.Media.getContentUri(volume),
            arrayOf("_id"), null, null, null)).use { it.count }
        engine.performScan()
        val report = checkNotNull(engine.report.value)
        assertTrue(report.complete)
        assertEquals(count, db.recordingDao().inventory().single { it.volume == volume }.rawCount)
        android.util.Log.i("RecordingTest", "Primary raw count=$count, complete=${report.complete}")
        if (count == 0) assertTrue(report.observations.none { it.volume == volume })
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun correctionsAndUndoOnlyPruneActiveAlbumAndGenreFilters() = withAudio { db, _, row ->
        withClip("companion") { other ->
            val settings = AppSettings(context, setup = true)
            val songs = MediaScanEngine(context, db, settings).performScan()
            val pair = listOf(row, other).mapIndexed { i, key ->
                songs.single { it.uri.lastPathSegment == key }.copy(album = "Studio", albumArtist = "Band",
                    albumId = "one", genre = "Blues", trackNumber = i + 1, year = 2017)
            }
            check(db.editCatalog(settings, db.recordingDao().revision(), pair.map { it.toEntity() }))
            val ids = pair.map { it.id }
            withContext(Dispatchers.Main) {
                val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
                val player = ExoPlayer.Builder(app).setMediaSourceFactory(
                    RhythmMediaDataSourceFactory.createMediaSourceFactory(app, CurrentAsset(context, db))).build()
                val recorder = ListeningRecorder(db, scope, "test", java.time.ZoneId.of("UTC")) { error("writer") }
                recorder.attach(player)
                val service = ServiceQueue(context, scope, { player }, db, settings, recorder) {}
                fun current() = List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
                suspend fun target() = checkNotNull(db.reviewTarget(context, ids.last()))
                suspend fun change(field: Field) {
                    val input = target()
                    val review = input.review(fixtureEdition, listOf(fixtureEdition))
                    assertTrue(db.decide(context, settings, input, review, mapOf(field to Decision.ACCEPT)))
                }
                suspend fun undo() = assertTrue(db.undoReview(context, settings, target()))
                suspend fun pruned() {
                    withTimeout(5000) { while (current() != ids.take(1)) delay(20) }
                }
                try {
                    service.observe()
                    for (field in listOf(Field.ALBUM, Field.GENRE)) {
                        val original = if (field == Field.ALBUM) QueueFilters(albums = listOf(Release.of(pair.first())))
                            else QueueFilters(genres = setOf("blues"))
                        assertTrue(service.generate(TemporaryQueue.Request(original, ids, false)))
                        player.pause()
                        assertEquals(ids, current())
                        change(field)
                        pruned()
                        undo()
                        delay(300)
                        assertEquals(ids.take(1), current())
                        assertTrue(service.generate(TemporaryQueue.Request(original, ids, null)))
                        assertEquals(ids, current())
                        change(field)
                        pruned()
                        val revised = if (field == Field.ALBUM)
                            QueueFilters(albums = listOf(Release.of(target().song.toSong())))
                            else QueueFilters(genres = setOf("hip-hop"))
                        assertTrue(service.generate(TemporaryQueue.Request(revised, ids, null)))
                        assertEquals(ids.takeLast(1), current())
                        undo()
                        withTimeout(5000) { while (current().isNotEmpty()) delay(20) }
                        assertNull(TemporaryQueue.active.value)
                    }
                } finally {
                    recorder.release()
                    ListeningRecorder.withCutoff(db) {}
                    scope.cancel()
                    player.release()
                    TemporaryQueue.active.value = null
                }
            }
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    @Test fun temporaryQueueRegeneratesWithoutRestartingOrAdmittingOutsiders() = withAudio { db, _, row ->
        withClip("next") { other ->
            isolate(context)
            val settings = AppSettings(context, setup = true)
            settings.setQueuePersistenceEnabled(true)
            val songs = MediaScanEngine(context, db, settings).performScan()
            assertEquals(2, songs.size)
            val a = songs.single { it.uri.lastPathSegment == row }
            val b = songs.single { it.uri.lastPathSegment == other }
            val library = SavedLibrary(context, settings, db)
            val filters = QueueFilters(favorites = true)
            library.favorites { it.add(a.id) }
            val ids = listOf(a.id, b.id)
            val playlists = db.playlistDao().getAllPlaylists()
            withContext(Dispatchers.Main) {
                suspend fun runPlayer(reopen: Boolean) {
                    val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
                    val player = ExoPlayer.Builder(app).setMediaSourceFactory(
                        RhythmMediaDataSourceFactory.createMediaSourceFactory(app, CurrentAsset(context, db))).build()
                    val recorder = ListeningRecorder(db, scope, "test", java.time.ZoneId.of("UTC")) { error("writer") }
                    recorder.attach(player)
                    val service = ServiceQueue(context, scope, { player }, db, settings, recorder) {}
                    val session = MediaSession.Builder(app, player).setId("temporary-test").build()
                    val future = androidx.media3.session.MediaController.Builder(app, session.token).buildAsync()
                    val controller = withContext(Dispatchers.IO) { future.get(10, java.util.concurrent.TimeUnit.SECONDS) }
                    fun current() = List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
                    suspend fun await(condition: suspend () -> Boolean) {
                        withTimeout(8000) { while (!condition()) delay(15) }
                    }
                    try {
                        service.observe()
                        if (reopen) {
                            assertTrue(service.restore().getBoolean("restored"))
                            assertEquals(filters, TemporaryQueue.active.value)
                            assertEquals(ids, current())
                            assertEquals(320L, player.currentPosition)
                            assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
                            assertTrue(player.shuffleModeEnabled)
                            assertFalse(player.playWhenReady)
                            await { controller.mediaItemCount == 2 }
                            controller.seekToNextMediaItem()
                            await { player.currentMediaItem?.mediaId == b.id }
                            controller.repeatMode = Player.REPEAT_MODE_ONE
                            await { player.repeatMode == Player.REPEAT_MODE_ONE }
                            library.favorites { it.remove(b.id) }
                            await { current() == listOf(a.id) }
                            assertFalse(player.playWhenReady)
                            assertEquals(0L, player.currentPosition)
                            library.favorites { it.clear() }
                            await { current().isEmpty() && library.load().payload == null }
                            assertFalse(player.playWhenReady)
                            assertNull(TemporaryQueue.active.value)
                            return
                        }
                        assertFalse(service.generate(TemporaryQueue.Request(QueueFilters(), ids, false)))
                        assertTrue(service.generate(TemporaryQueue.Request(filters, ids, false)))
                        assertEquals(listOf(a.id), current())
                        await { player.isPlaying }
                        val slot = player.currentMediaItem?.occurrence
                        val token = checkNotNull(recorder.token)
                        assertTrue(service.generate(TemporaryQueue.Request(filters, ids, null)))
                        await { player.isPlaying }
                        assertEquals(token, recorder.token)
                        player.pause()
                        player.seekTo(320)
                        check(recorder.cutoff())
                        val heard = db.listeningDao().latest()
                        library.favorites { it.add(b.id) }
                        delay(250)
                        assertEquals(listOf(a.id), current())
                        assertFalse(service.generate(TemporaryQueue.Request(QueueFilters(genres = setOf("none")), ids, null)))
                        assertEquals(320L, player.currentPosition)
                        assertTrue(service.generate(TemporaryQueue.Request(filters, ids, null)))
                        await { player.playbackState == Player.STATE_READY }
                        assertEquals(ids, current())
                        assertEquals(slot, player.currentMediaItem?.occurrence)
                        assertEquals(320L, player.currentPosition)
                        assertFalse(player.playWhenReady)
                        assertTrue(service.manualShuffle(slot, true, true))
                        assertEquals(ids.toSet(), current().toSet())
                        assertTrue(service.manualShuffle(slot, false, true))
                        assertEquals(ids, current())
                        assertEquals(slot, player.currentMediaItem?.occurrence)
                        player.shuffleModeEnabled = true
                        player.repeatMode = Player.REPEAT_MODE_ALL
                        check(recorder.cutoff())
                        assertEquals(heard?.durationMs, db.listeningDao().latest()?.durationMs)
                        assertEquals(token, recorder.token)
                        assertNull(db.listeningDao().latest()?.qualifiedMs)
                        service.capture()
                        await {
                            val saved = library.load().payload?.let(SavedQueue::decode)
                            saved?.filters == filters && saved.position == 320L && saved.traversal.size == 2
                        }
                        assertFalse(service.restore().getBoolean("restored"))
                    } finally {
                        recorder.release()
                        ListeningRecorder.withCutoff(db) {}
                        scope.cancel()
                        controller.release()
                        session.release()
                        player.release()
                        TemporaryQueue.active.value = null
                    }
                }
                runPlayer(false)
                runPlayer(true)
            }
            assertEquals(playlists, db.playlistDao().getAllPlaylists())
        }
    }

    private fun withAudio(block: suspend (RhythmDatabase, RestoreSession, String) -> Unit) = fixture { db, session ->
        withClip("setup") { block(db, session, it) }
    }

    private suspend fun withClip(name: String, block: suspend (String) -> Unit) {
        check(android.os.Build.MODEL.contains("SDK"))
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put("relative_path", "Music/${temp.root.name}/")
            put("_display_name", "$name-${temp.root.name}.wav")
            put("mime_type", "audio/wav")
            put("is_pending", 1)
        }))
        try {
            val data = ByteBuffer.allocate(16044).order(ByteOrder.LITTLE_ENDIAN)
            data.put("RIFF".toByteArray()).putInt(16036).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(16000)
            checkNotNull(resolver.openOutputStream(uri)).use { it.write(data.array()) }
            check(resolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
            block(checkNotNull(uri.lastPathSegment))
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
