package chromahub.rhythm.app

import android.content.ContentValues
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
        helper.runMigrationsAndValidate(name, 2, true).apply {
            query("SELECT active,rescue,pending,checkpoint FROM personal_restore").use {
                check(it.moveToFirst())
                assertEquals(listOf("selected", "safe", "held", "overlap"), (0..3).map(it::getString))
            }
            query("SELECT * FROM setup_run").use { assertEquals(0, it.count) }
            close()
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

    @Test fun eachProducerAndItsFinalChildBlockPublication() = fixture { _, session ->
        val dao = session.catalog.setup()
        val start = SetupRun(installation = "here", source = null, cutoff = 10, revision = "one", search = false)
        dao.begin(start)
        assertThrows(IllegalStateException::class.java) { dao.publish(start, "one", null) }
        val children = listOf("audio", "art", "lyrics").map { SetupJob("$it/7", start.id, "one", "scan") }
        val run = dao.closeEnrollment(start, children)
        val jobs = dao.jobs()
        assertEquals(11, jobs.size)
        for (job in jobs) {
            assertNull(dao.admitted("here", null))
            assertThrows(IllegalStateException::class.java) { dao.publish(run, "one", null) }
            assertEquals(0, dao.settle(job.name, "other", "one", "verified"))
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

    @Test fun unavailableVolumeKeepsTheOriginalSourceChoiceAndRun() = fixture { db, session ->
        val unavailable = InitialSetup(context, db, session, revision = { error("missing volume") })
        check(runCatching { unavailable.start(false) }.isFailure)
        val waiting = checkNotNull(session.catalog.setup().run())
        assertNull(installedRun(context))
        val restored = InitialSetup(context, db, session, { "mounted" }).start(true)
        assertEquals(waiting.id, restored.id)
        assertFalse(restored.search)
    }

    @Test fun failedEffectAndLateRevisionResumeWithoutPublishingPartialWork() = fixture { db, session ->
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

    @Test fun sealedImportOpensOnlyItsVerifiedCopyAndReexportsWithoutAuthority() = fixture { db, session ->
        val source = RestoreGeneration(context, temp.newFolder("snapshot"))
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
        val history = context.filesDir.resolve("playback_history.json")
        history.writeText("""[{"songId":"gone","timestamp":20,"durationMs":10}]""")
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER block_insert BEFORE INSERT ON listening_spans
            BEGIN SELECT RAISE(ABORT, 'synthetic failure'); END""")
        val setup = InitialSetup(context, db, session, { "one" })
        check(runCatching { setup.start(false) }.isFailure)
        assertNull(installedRun(context))
        assertEquals(0, db.listeningStatsDao().getSpanCount())
        assertNull(session.catalog.setup().jobs().single { it.name == "history" }.outcome)
        sql.execSQL("DROP TRIGGER block_insert")
        repeat(2) { setup.start(false) }
        assertEquals(1, db.listeningStatsDao().getSpanCount())
    }

    @Test fun successfulEmptySearchIsANoMatch() = withAudio { db, session, id ->
        InitialSetup(context, db, session, revision = { "local" }, lookup = { false }).start(true)
        val key = db.songDao().getAllSongs().single { it.uri.endsWith("/$id") }.id
        assertTrue(key.startsWith("local_"))
        assertEquals("no-match", session.catalog.setup().jobs().single { it.name == "lyrics/$key" }.outcome)
    }

    @Test fun offlineRequiresRetryAndCandidateRequiresExplicitKeep() = withAudio { db, session, id ->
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

    @Test fun changedBytesAtSameLocatorCannotInheritHistory() = withAudio { db, _, row ->
        val engine = MediaScanEngine(context, db, AppSettings(context, setup = true))
        val before = engine.performScan().single { it.uri.lastPathSegment == row }
        db.openHelper.writableDatabase.execSQL("INSERT INTO song_engagements VALUES (?,7,77,1,0)", arrayOf(before.id))
        val file = java.io.File(checkNotNull(before.path))
        val mtime = file.lastModified()
        java.io.RandomAccessFile(file, "rw").use { it.seek(16043); it.write(1) }
        check(file.setLastModified(mtime))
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

    private fun withAudio(block: suspend (RhythmDatabase, RestoreSession, String) -> Unit) = fixture { db, session ->
        check(android.os.Build.MODEL.contains("SDK"))
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put("_display_name", "setup-${temp.root.name}.wav")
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
            block(db, session, checkNotNull(uri.lastPathSegment))
        } finally {
            resolver.delete(uri, null, null)
        }
    }
}
