package chromahub.rhythm.app

import android.content.ContextWrapper
import androidx.core.content.FileProvider
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.core.domain.backup.BackupArchive
import chromahub.rhythm.app.core.domain.backup.BackupInspection
import chromahub.rhythm.app.core.domain.backup.BackupRestoreManager
import chromahub.rhythm.app.core.domain.backup.ForkArchive
import chromahub.rhythm.app.core.domain.backup.RoomEvidence
import chromahub.rhythm.app.core.domain.backup.SnapshotStores
import chromahub.rhythm.app.core.domain.backup.RestoreSession
import chromahub.rhythm.app.infrastructure.service.player.ListeningItem
import chromahub.rhythm.app.infrastructure.service.player.ListeningMeter
import chromahub.rhythm.app.shared.data.repository.HistoryIndex
import chromahub.rhythm.app.shared.data.repository.HistoryTotal
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.core.domain.backup.checkHistory
import chromahub.rhythm.app.shared.presentation.screens.settings.inspectDocument
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class SnapshotAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    @get:Rule val temp = TemporaryFolder(app.cacheDir)
    private val preferenceNames = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val context = object : ContextWrapper(app) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = temp.root
        override fun getCacheDir() = File(temp.root, "cache")
        override fun getNoBackupFilesDir() = File(temp.root, "private").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
            val scoped = "${temp.root.name}_$name"
            preferenceNames.add(scoped)
            return super.getSharedPreferences(scoped, mode)
        }
    }

    private val settings = AppSettings.getInstance(app)
    private suspend fun fixture(block: suspend (RhythmDatabase) -> Unit) {
        val name = "fixture-${temp.root.name}"
        val db = Room.databaseBuilder(app, RhythmDatabase::class.java, name).build()
        try {
            block(db)
        } finally {
            db.close()
            app.deleteDatabase(name)
            preferenceNames.forEach(app::deleteSharedPreferences)
        }
    }

    private fun SupportSQLiteDatabase.seed(count: Int) {
        execSQL("INSERT INTO songs (id,title,artist,album,albumId,duration,uri,trackNumber,year,dateAdded,dateModified,discNumber,albumArtist,genre) VALUES ('42','ویرایش','الف و ب','Same','a',45000,'content://fixture/42',3,2020,1000000000,1700000000000,1,'گروه','Rock, Pop')")
        execSQL("INSERT INTO song_artists VALUES ('42','الف',0),('42','ب',0),('42','گروه',1)")
        execSQL("INSERT INTO artists VALUES ('A','الف',NULL,1,1,0)")
        execSQL("INSERT INTO playlists VALUES ('p','دستی',123,456,'content://old/art'),('smart','On Repeat',100,200,NULL)")
        execSQL("INSERT INTO playlist_songs VALUES ('p','42',2),('p','gone',0),('p','remote::9',1)")
        execSQL("INSERT INTO audio_bookmarks VALUES (9,'gone','Old',3141,'یادداشت',200)")
        execSQL("INSERT INTO transition_rules VALUES ('t','playlist','p','gone','42','fade',30,'a','b',0.5,0,1,333)")
        execSQL("INSERT INTO pending_scrobbles VALUES (8,'offline','gone','Y','Old','Same',7500,300,2,NULL,NULL)")
        execSQL("INSERT INTO offline_tracks VALUES ('remote::9','remote','https://example.invalid','missing','Other','B','Same',NULL,800,'offline',1.0,400,NULL)")
        execSQL("INSERT INTO song_engagements VALUES ('gone',7331,9007199254740993,12345,11)")
        execSQL("""
            WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i < $count)
            INSERT INTO listening_spans SELECT i, CASE WHEN i%2=0 THEN '42' ELSE 'gone' END,
            'Old', CASE WHEN i%2=0 THEN 'A' ELSE 'Y' END, 'Same', NULL, i*10000, i*10000+7500, 7500, 0
            FROM n WHERE i <= $count
        """.trimIndent())
    }

    private suspend fun blank(name: String, block: suspend (android.content.Context, RhythmDatabase) -> Unit) {
        val root = temp.newFolder(name)
        val target = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getFilesDir() = root.resolve("files").apply { mkdirs() }
            override fun getCacheDir() = root.resolve("cache").apply { mkdirs() }
            override fun getNoBackupFilesDir() = root.resolve("private").apply { mkdirs() }
            override fun getSharedPreferences(key: String, mode: Int) = super.getSharedPreferences("${name}_$key", mode)
        }
        check(RestoreSession.directory(target).mkdir())
        val db = Room.databaseBuilder(target, RhythmDatabase::class.java, root.resolve("original.db").absolutePath).build()
        try {
            block(target, db)
        } finally {
            db.close()
        }
    }

    @Test fun interruptedLongHistoryRebuildsDailyFromOriginalRows() = runBlocking {
        fixture { db ->
            val sql = db.openHelper.writableDatabase
            val original = (1..5001).joinToString(",", "[", "]") { n ->
                """{"songId":"deleted","timestamp":${1609459200000L + n * 3600000L},"durationMs":4000}"""
            }
            val historyFile = context.filesDir.resolve("playback_history.json")
            historyFile.writeText(original)
            val index = HistoryIndex(db)
            suspend fun freeze() = index.freeze(context, 1700000000000L, "UTC")
            sql.execSQL("""CREATE TRIGGER interrupt_index BEFORE INSERT ON personal_intervals
                WHEN new.token='json/501' BEGIN SELECT RAISE(ABORT, 'interrupted'); END""")
            assertTrue(runCatching { freeze() }.isFailure)
            assertTrue(db.historyDao().batches().isEmpty())
            assertTrue(db.historyDao().rows("library").isEmpty())
            sql.execSQL("DROP TRIGGER interrupt_index")
            freeze()
            historyFile.writeText("[]")
            freeze()
            val result = index.reports().single()
            assertEquals(5001, result.occurrences.size)
            assertEquals(5001, result.unresolved)
            assertEquals(HistoryTotal(5001, 20004000), result.baseline)
            assertTrue(result.daily().size > 90)
            assertEquals(result.baseline.ms, result.daily("deleted").values.sumOf { it.ms })
            assertEquals(0, db.listeningStatsDao().getSpanCount())
            assertEquals("[]", historyFile.readText())
            sql.execSQL("UPDATE personal_intervals SET declaredMs=10 WHERE token='json/5000'")
            assertTrue(runCatching { index.reports() }.isFailure)
            val rebuilt = chromahub.rhythm.app.shared.data.repository.compareHistory(
                result.batch, db.historyDao().rows("library"))
            assertEquals(result.intervals, rebuilt.intervals)
            assertEquals(result.daily(), rebuilt.daily())
        }
    }

    @Test fun unknownTimeDoesNotCreateAnEpochSpan() = runBlocking {
        fixture { db ->
            context.filesDir.resolve("playback_history.json").writeText(
                """[{"songId":"gone","timestamp":null,"durationMs":4000}]""")
            checkHistory(context, db)
            assertEquals(0, db.listeningStatsDao().getSpanCount())
            val report = HistoryIndex(db).reports().single()
            assertEquals(null, report.intervals.single().endMs)
            val copy = BackupRestoreManager(context, settings, db)
                .exportSnapshot(temp.newFolder("undated"), password, null) { null }
            blank("unknown") { target, previous ->
                RestoreSession(target, previous).use { session ->
                    copy.file.inputStream().use { session.restore(it, password) }
                    session.selected { _, restored ->
                        assertEquals(report, HistoryIndex(restored).reports().single())
                        assertEquals(0, restored.listeningStatsDao().getSpanCount())
                    }
                }
            }
            assertEquals(0L, report.baseline.plays)
            assertTrue(report.repairs.isEmpty())
        }
    }

    @Test fun aggregateOnlyHistoryIsNeverReplacedByAShorterBackfill() = runBlocking {
        fixture { db ->
            val sql = db.openHelper.writableDatabase
            sql.execSQL("INSERT INTO song_engagements VALUES ('gone',1000,9007199254740993,10000,5)")
            context.filesDir.resolve("playback_history.json").writeText(
                """[{"songId":"gone","timestamp":10000,"durationMs":4000}]""")
            checkHistory(context, db)
            assertEquals(1000L, db.listeningStatsDao().getEngagement("gone")!!.playCount)
            assertEquals(0, db.listeningStatsDao().getSpanCount())
        }
    }

    @Test fun partialMirrorKeepsBothSourcesAndOriginalCounters() = runBlocking {
        fixture { db ->
            val sql = db.openHelper.writableDatabase
            sql.execSQL("INSERT INTO listening_spans VALUES(5,'gone',NULL,NULL,NULL,NULL,6000,10000,4000,0)")
            sql.execSQL("INSERT INTO song_engagements VALUES('gone',1,4000,10000,0)")
            val raw = """[{"songId":"gone","timestamp":10000,"durationMs":4000},
                {"songId":"gone","timestamp":20000,"durationMs":4000,"extra":"kept"}]"""
            context.filesDir.resolve("playback_history.json").writeText(raw)
            checkHistory(context, db)
            assertEquals(1, db.listeningStatsDao().getSpanCount())
            assertEquals(1L, db.listeningStatsDao().getEngagement("gone")!!.playCount)
            assertEquals(raw, context.filesDir.resolve("playback_history.json").readText())
            val inventory = RoomEvidence.inspect(sql) { _, _ -> }
            assertEquals(2L, inventory.counts["personal_occurrences"])
            val index = HistoryIndex(db)
            val preview = index.reports().single().repairs.single()
            assertEquals(HistoryTotal(1, 4000), preview.before)
            assertEquals(HistoryTotal(2, 8000), preview.proposed)
            assertTrue(preview.missing.single().raw.contains("kept"))
            sql.execSQL("""CREATE TRIGGER interrupt_review AFTER INSERT ON personal_history_reviews
                BEGIN SELECT RAISE(ABORT, 'interrupted'); END""")
            assertTrue(runCatching { index.decide(preview, "approve") }.isFailure)
            assertEquals(preview, index.reports().single().repairs.single())
            sql.execSQL("DROP TRIGGER interrupt_review")
            index.decide(preview, "reject")
            val rejected = index.reports().single()
            assertEquals(1, rejected.reviewedMirror().size)
            assertTrue(runCatching { index.decide(preview, "approve") }.isFailure)
            index.decide(rejected.repairs.single(), "undo")
            val next = index.reports().single().repairs.single()
            repeat(2) { index.decide(next, "approve") }
            val approved = index.reports().single()
            assertEquals(2, approved.reviewedMirror().size)
            assertEquals(3, db.historyDao().decisions("library").size)
            assertEquals(1, db.listeningStatsDao().getSpanCount())
            val copy = BackupRestoreManager(context, settings, db)
                .exportSnapshot(temp.newFolder("review"), password, null) { null }
            blank("replay") { target, previous ->
                RestoreSession(target, previous).use { session ->
                    repeat(2) {
                        copy.file.inputStream().use { session.restore(it, password) }
                        session.selected { _, restored ->
                            assertEquals(approved, HistoryIndex(restored).reports().single())
                            assertEquals(1, restored.listeningStatsDao().getSpanCount())
                        }
                    }
                }
            }
            index.decide(approved.repairs.single(), "undo")
            assertEquals(1, index.reports().single().reviewedMirror().size)
            assertEquals(raw, context.filesDir.resolve("playback_history.json").readText())
        }
    }

    @Test fun coldRestoreReplayRollbackAndSecondInstallation() = runBlocking {
        fixture { db ->
            db.openHelper.writableDatabase.seed(5001)
            val meter = ListeningMeter("test", java.time.ZoneId.of("UTC"))
            val item = ListeningItem("slot", "local", "42", 1)
            db.listeningDao().commit(meter.sample(1, item, true, 100, 86397000))
            db.listeningDao().commit(meter.sample(1, item, true, 5100, 86402000))
            val listen = checkNotNull(db.listeningDao().latest())
            val facts = db.listeningDao().deltas(listen.token)
            assertEquals(listOf(0L, 3000L, 2000L), facts.map { it.durationMs })
            assertEquals("1970-01-02", listen.qualifiedDay)
            seedPrivateData()
            val prefs = context.getSharedPreferences("rhythm_preferences", 0)
            prefs.edit().putBoolean("auto_play_on_launch", true).commit()
            val copy = BackupRestoreManager(context, settings, db).exportSnapshot(temp.newFolder("out"), password, null) {
                JsonObject().apply { addProperty("playing", true) }
            }
            val destination = temp.newFile("restored.rhythm-personal")
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.provider", destination)
            suspend fun verify(session: RestoreSession) {
                session.selected { scope, room ->
                    assertEquals(listen, room.listeningDao().latest())
                    assertEquals(facts, room.listeningDao().deltas(listen.token))
                    assertEquals(5001, room.listeningStatsDao().getSpanCount())
                    assertEquals(listOf("gone", "remote::9", "42"), room.playlistDao().getSongIdsForPlaylist("p"))
                    assertEquals(listOf(9L), room.audioBookmarkDao().getAllBookmarks().map { it.id })
                    val sql = room.openHelper.readableDatabase
                    sql.query("SELECT rowid FROM songs_fts WHERE songs_fts MATCH 'Rock'").use { assertEquals(1, it.count) }
                    sql.query("SELECT * FROM pending_scrobbles").use { assertEquals(0, it.count) }
                    sql.query("SELECT * FROM offline_tracks").use { assertEquals(0, it.count) }
                    sql.query("SELECT payload FROM personal_evidence WHERE store='room/pending_scrobbles'").use {
                        assertEquals(1, it.count)
                        assertTrue(it.moveToFirst())
                        assertEquals(8, JSONObject(it.getString(0)).getInt("id"))
                    }
                    val restored = scope.getSharedPreferences("rhythm_preferences", 0)
                    assertFalse(restored.contains("auto_play_on_launch"))
                    assertEquals(9007199254740993L, restored.getLong("songs_played", -1))
                    assertEquals(setOf("ي", "ی"), restored.getStringSet("unknown", null))
                    for (key in listOf("saved_queue", "saved_original_queue", "favorite_songs")) {
                        assertEquals(prefs.getString(key, null), restored.getString(key, null))
                    }
                    assertEquals(history, scope.filesDir.resolve("playback_history.json").readText())
                    assertEquals(lyrics, scope.filesDir.resolve("lyrics/آواز.json").readText())
                }
            }
            blank("first") { target, empty ->
                // A fresh player initializes these even before the first import.
                empty.openHelper.writableDatabase.execSQL("INSERT INTO playlists VALUES ('2','Recently Added',1,2,NULL)")
                target.getSharedPreferences("rhythm_preferences", 0).edit().putString("favorite_songs", "[]").commit()
                val sourceUri = FileProvider.getUriForFile(app, "${app.packageName}.provider", copy.file)
                val active = RestoreSession(target, empty).use { session ->
                    session.restore(sourceUri, password)
                    session.state().active
                }
                RestoreSession(target, empty).use { session ->
                    verify(session)
                    session.restore(sourceUri, password)
                    assertEquals(active, session.state().active)
                    session.export(uri, password)
                    verify(session)
                    val again = replay(destination)
                    verifyEvents(again.rows("room/listening_spans"), 5001)
                    verifySlots(again.rows("room/playlist_songs"))
                    assertEquals(lyrics, again.getValue("files/lyrics/آواز.json").toString("UTF-8"))
                    session.restore(uri, password)
                    assertEquals("overlap", session.state().checkpoint)
                    assertEquals(active, session.state().active)
                    val root = RestoreSession.directory(target).resolve(active!!.substringBefore(':'))
                    root.resolve("files/lyrics/آواز.json").appendText("changed")
                    assertTrue(runCatching { session.selected { _, _ -> } }.isFailure)
                    session.rollback()
                    assertEquals(null, session.state().active)
                    assertEquals(0, empty.listeningStatsDao().getSpanCount())
                }
            }
            blank("second") { target, empty ->
                RestoreSession(target, empty).use { session ->
                    session.restore(uri, password)
                    verify(session)
                }
            }
        }
    }

    @Test fun everyCommitCanBeInterruptedAndReopened() = runBlocking {
        fixture { db ->
            db.openHelper.writableDatabase.seed(2)
            val copy = BackupRestoreManager(context, settings, db)
                .exportSnapshot(temp.newFolder("interrupt"), password, null) { null }
            val original = copy.file.readBytes()
            val checkpoints = mutableListOf<String>()
            blank("control") { target, empty ->
                RestoreSession(target, empty) { checkpoints.add(it) }.use { session ->
                    session.restore(original.inputStream(), password)
                    session.rollback()
                }
            }
            assertTrue(checkpoints.containsAll(listOf("copied", "decoded/room/listening_spans", "room/listening_spans",
                "verified", "protected", "active", "original")))
            android.util.Log.i("RestoreTest", "Exercising ${checkpoints.size} interruption points")
            for ((index, checkpoint) in checkpoints.withIndex()) {
                blank("interrupt-$index") { target, empty ->
                    var count = 0
                    val result = runCatching {
                        RestoreSession(target, empty) {
                            if (count++ == index) throw java.io.IOException("ENOSPC at $it")
                        }.use { session ->
                            session.restore(original.inputStream(), password)
                            session.rollback()
                        }
                    }
                    assertEquals("ENOSPC at $checkpoint", result.exceptionOrNull()?.message)
                    RestoreSession(target, empty).use { session ->
                        assertEquals(checkpoint == "active", session.state().active != null)
                        if (session.state().active != null) session.selected { _, room ->
                            assertEquals(2, room.listeningStatsDao().getSpanCount())
                        }
                        assertEquals(0, empty.listeningStatsDao().getSpanCount())
                        if (checkpoint == "verified" || checkpoint == "protected") {
                            session.restore(original.inputStream(), password)
                            assertEquals("active", session.state().checkpoint)
                        }
                    }
                }
            }
            assertTrue(original.contentEquals(copy.file.readBytes()))
        }
    }

    @Test fun missingPartialWrongSchemaDamagedAndEmptyAreDistinct() = runBlocking {
        fixture { db ->
            val manager = BackupRestoreManager(context, settings, db)
            val dir = temp.newFolder("empty")
            val empty = manager.exportSnapshot(dir, password, null) { null }
            val original = empty.file.readBytes()
            blank("errors") { target, previous ->
                RestoreSession(target, previous).use { session ->
                    val missing = android.net.Uri.parse("content://example.invalid/revoked")
                    assertTrue(runCatching { session.restore(missing, password) }.isFailure)
                    val revoked = object : java.io.ByteArrayInputStream(original) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (pos > 0) throw SecurityException("Synthetic permission revoked")
                            return super.read(b, off, minOf(len, 32))
                        }
                    }
                    assertTrue(runCatching { session.restore(revoked, password) }.exceptionOrNull() is SecurityException)
                    assertTrue(runCatching { session.restore(original.inputStream(), "wrong") }.isFailure)
                    val damaged = original.clone().apply { this[64] = (this[64].toInt() xor 1).toByte() }
                    for (bad in listOf(byteArrayOf(), original.copyOf(72), damaged)) {
                        assertTrue(runCatching { session.restore(bad.inputStream(), password) }.isFailure)
                        assertEquals(null, session.state().active)
                    }
                    val partial = """{"backup_version":5,"preferences":{},"selected_sections":{"library_data":false}}"""
                    session.restore(BackupArchive.createArchiveBytes(partial).inputStream(), "")
                    assertEquals("legacy", session.state().checkpoint)
                    assertEquals(null, session.state().active)
                    val rows = replay(empty.file)
                    for (fault in listOf("missing", "schema", "wrongType", "history", "grant", "keys", "fts")) {
                        val bytes = ByteArrayOutputStream()
                        val writer = ForkArchive.Writer(bytes, password)
                        val manifest = empty.report.manifest.deepCopy()
                        if (fault == "schema") manifest.addProperty("schema", "unknown")
                        for ((path, data) in rows) {
                            if (fault == "missing" && path == "room/artists") continue
                            val line = when {
                                fault == "wrongType" && path == "prefs/rhythm_preferences" ->
                                    """{"key":"flag","type":"Boolean","value":1}"""
                                fault == "grant" && path == "prefs/rhythm_preferences" ->
                                    """{"key":"personal_playlist_sync_uri","type":"String","value":"content://invalid/tree"}"""
                                fault == "keys" && path == "room/playlist_songs" ->
                                    """{"_rowid":1,"playlistId":"missing","songId":"gone","orderIndex":0}"""
                                fault == "fts" && path == "room/songs_fts" ->
                                    """{"_rowid":1,"title":"unlinked","artist":"A","album":"B","albumArtist":null,"genre":null}"""
                                else -> null
                            }
                            val mark = if (path.startsWith("prefs/")) manifest["cutoffMs"].asLong else 1L
                            if (line != null) writer.entry(path, mark) { it.write("$line\n".toByteArray()); 1L }
                            else writer.entry(path, empty.report.entries.getValue(path).highWater) {
                                it.write(data.toByteArray())
                                empty.report.entries.getValue(path).count
                            }
                        }
                        if (fault == "history") {
                            manifest["absent"].asJsonArray.remove(com.google.gson.JsonPrimitive("files/playback_history.json"))
                            writer.entry("files/playback_history.json", 1) { it.write("[broken".toByteArray()); -1L }
                        }
                        writer.finish(manifest)
                        assertTrue(fault, runCatching { session.restore(bytes.toByteArray().inputStream(), password) }.isFailure)
                        assertEquals(null, session.state().active)
                    }
                    session.restore(original.inputStream(), password)
                    session.selected { _, room -> assertEquals(0, room.listeningStatsDao().getSpanCount()) }
                    val active = session.state().active!!
                    val folder = RestoreSession.directory(target).resolve(active.substringBefore(':'))
                    check(folder.resolve("library.db").renameTo(folder.resolve("damaged")))
                    assertTrue(runCatching { session.selected { _, _ -> } }.isFailure)
                    assertFalse(folder.resolve("library.db").exists())
                    session.rollback()
                }
            }
            blank("overlap") { target, previous ->
                previous.openHelper.writableDatabase.seed(1)
                RestoreSession(target, previous).use { session ->
                    session.restore(original.inputStream(), password)
                    assertEquals("overlap", session.state().checkpoint)
                    assertEquals(null, session.state().active)
                    assertEquals(1, previous.listeningStatsDao().getSpanCount())
                    session.rollback()
                }
            }
        }
    }

    @Test fun changedPreferenceBeforeSelectionCannotBecomeTheVerifiedBaseline() = runBlocking {
        fixture { db ->
            val copy = BackupRestoreManager(context, settings, db)
                .exportSnapshot(temp.newFolder("cutoff"), password, null) { null }
            blank("changes") { target, previous ->
                var injected = false
                RestoreSession(target, previous) { stage ->
                    if (!injected && stage == "prefs/rhythm_preferences") {
                        val root = RestoreSession.directory(target).listFiles()!!.single { it.isDirectory }
                        val prefs = target.getSharedPreferences("restore_${root.name}_rhythm_preferences", 0)
                        assertTrue(prefs.edit().putBoolean("auto_play_on_launch", true).commit())
                        injected = true
                    }
                }.use { session ->
                    val result = runCatching { copy.file.inputStream().use { session.restore(it, password) } }
                    assertTrue(injected)
                    assertTrue(result.isFailure)
                    assertEquals(null, session.state().active)
                }
            }
        }
    }

    @Test fun step02ArchiveAndLegacySubsetsKeepTheirSourceIdentity() = runBlocking {
        fixture { db ->
            db.openHelper.writableDatabase.seed(1)
            val manager = BackupRestoreManager(context, settings, db)
            val snapshot = manager.exportSnapshot(temp.newFolder("compatibility"), password, null) { null }
            val bytes = ByteArrayOutputStream()
            val writer = ForkArchive.Writer(bytes, password)
            for ((path, data) in replay(snapshot.file)) {
                if (path.startsWith("room/personal_")) continue
                val entry = snapshot.report.entries.getValue(path)
                writer.entry(path, entry.highWater) { it.write(data.toByteArray()); entry.count }
            }
            writer.finish(snapshot.report.manifest.deepCopy().apply {
                addProperty("roomVersion", 10)
                addProperty("schema", "a04dce467dbde4c530973a377139b7e2")
            })
            blank("compat") { target, previous ->
                RestoreSession(target, previous).use { session ->
                    session.restore(bytes.toByteArray().inputStream(), password)
                    session.selected { _, restored ->
                        val sql = restored.openHelper.readableDatabase
                        assertEquals(16, sql.version)
                        assertEquals(1, restored.listeningStatsDao().getSpanCount())
                        sql.query("SELECT archive,payload FROM personal_evidence WHERE store='manifest'").use {
                            assertTrue(it.moveToFirst())
                            assertEquals(BackupArchive.sha256Hex(bytes.toByteArray()), it.getString(0))
                            assertEquals(10, JSONObject(it.getString(1)).getInt("roomVersion"))
                        }
                    }
                    val original = session.state().active
                    val partial = manager.createBackupPayload(AppSettings.BackupRestoreSections(false, false, true), password)
                    session.restore(BackupArchive.createArchiveBytes(partial).inputStream(), password)
                    assertEquals("legacy", session.state().checkpoint)
                    assertEquals(original, session.state().active)
                    assertEquals(1, session.legacyHistory().single().roomOnly)
                    val root = RestoreSession.directory(target).resolve(session.state().pending!!)
                    val review = JSONObject(root.resolve("legacy.json").readText())
                    assertTrue(review.getJSONArray("missing").toString().contains("library_data"))
                    assertEquals(1, review.getJSONObject("counts").getInt("listening_spans_data"))
                    assertEquals(1, review.getJSONObject("rows").getJSONArray("listening_spans_data").length())
                }
            }
        }
    }

    @Test fun fork11ReplayRetainsRawDatesAndHoldsUnverifiedBindings() = runBlocking {
        fixture { db ->
            val sql = db.openHelper.writableDatabase
            sql.seed(1)
            sql.execSQL("UPDATE songs SET uri='content://media/external/audio/media/42'")
            sql.execSQL("INSERT INTO personal_evidence VALUES ('earlier','songs','42','original')")
            val snapshot = BackupRestoreManager(context, settings, db)
                .exportSnapshot(temp.newFolder("fork11"), password, null) { null }
            val bytes = ByteArrayOutputStream()
            val writer = ForkArchive.Writer(bytes, password)
            for ((path, data) in replay(snapshot.file)) {
                if (path.startsWith("room/") && path.removePrefix("room/") !in SnapshotStores.tables(11)) continue
                val entry = snapshot.report.entries.getValue(path)
                writer.entry(path, entry.highWater) { it.write(data.toByteArray()); entry.count }
            }
            writer.finish(snapshot.report.manifest.deepCopy().apply {
                addProperty("roomVersion", 11)
                addProperty("schema", SnapshotStores.schemas.getValue(11))
            })
            blank("older") { target, previous ->
                RestoreSession(target, previous).use { session ->
                    repeat(2) { session.restore(bytes.toByteArray().inputStream(), password) }
                    session.selected { _, restored ->
                        val recording = restored.recordingDao().recordings().single()
                        assertEquals(1000000000L, recording.originalRaw)
                        assertEquals(null, recording.originalMs)
                        assertEquals("unresolved", recording.status)
                        assertTrue(restored.recordingDao().history().isEmpty())
                        assertTrue(restored.songDao().getAllSongs().isEmpty())
                        assertEquals(1, restored.listeningStatsDao().getSpanCount())
                        restored.openHelper.readableDatabase.query(
                            "SELECT payload FROM personal_evidence WHERE archive='earlier'").use {
                            check(it.moveToFirst())
                            assertEquals("original", it.getString(0))
                        }
                    }
                }
            }
        }
    }

    @Test fun repeatingLegacyImportCannotAppendBookmarksOrHistory() = runBlocking {
        fixture { db ->
            db.openHelper.writableDatabase.seed(2)
            val manager = BackupRestoreManager(context, settings, db)
            val payload = manager.createBackupPayload()
            repeat(2) { assertTrue(manager.restoreFromBackupPayload(payload)) }
            val report = HistoryIndex(db).reports().single()
            assertEquals(2, report.roomOnly)
            assertTrue(report.repairs.isEmpty())
            assertEquals(2, db.listeningStatsDao().getSpanCount())
            assertEquals(listOf(9L), db.audioBookmarkDao().getAllBookmarks().map { it.id })
        }
    }

    @Test fun damagedLegacySectionCannotReplaceHistory() = runBlocking {
        fixture { db ->
            val file = File(context.filesDir, "playback_history.json").apply { writeText(history) }
            val payload = """{"backup_version":5,"preferences":{},"playback_history":"[]","listening_spans_data":"[broken"}"""
            val manager = BackupRestoreManager(context, settings, db)
            val applied = manager.restoreFromBackupPayload(payload)
            assertEquals(history, file.readText())
            assertFalse(applied)
        }
    }

    @Test fun officialExportFiltersSectionsAndCapsNewestSpans() = runBlocking {
        fixture { db ->
            db.openHelper.writableDatabase.seed(5001)
            val manager = BackupRestoreManager(context, settings, db)
            val stats = AppSettings.BackupRestoreSections(false, false, true)
            assertTrue(settings.shouldIncludeKeyInBackupSections("songs_played", stats))
            assertFalse(settings.shouldIncludeKeyInBackupSections("favorite_songs", stats))
            assertFalse(settings.shouldIncludeKeyInBackupSections("saved_queue", stats))
            assertFalse(settings.shouldIncludeKeyInBackupSections("rhythm_guard_timeout_until_ms", stats))
            val raw = manager.createBackupPayload(stats)
            val report = BackupInspection.inspect(BackupArchive.createArchiveBytes(raw).inputStream())
            assertTrue("possible_5000_span_cap" in report.warnings)
            val data = JSONObject(raw)
            assertFalse(data.has("playlists_data"))
            val rows = JSONArray(data.getString("listening_spans_data"))
            assertEquals(5000, rows.length())
            assertEquals(5001L, rows.getJSONObject(0).getLong("id"))
            assertEquals(2L, rows.getJSONObject(4999).getLong("id"))
            assertEquals(5001, db.listeningStatsDao().getSpanCount())
            val library = AppSettings.BackupRestoreSections(false, true, false)
            assertTrue(settings.shouldIncludeKeyInBackupSections("favorite_songs", library))
            val partial = JSONObject(manager.createBackupPayload(library))
            assertTrue(partial.has("playlists_data"))
            assertFalse(partial.has("listening_spans_data"))
        }
    }

    @Test fun portableExportsExcludeProviderCredentials() {
        val all = AppSettings.BackupRestoreSections()
        for (key in listOf("spotify_client_secret", "scrobble_librefm_session_key",
            "scrobble_listenbrainz_token", "scrobble_maloja_token")) {
            assertFalse(key, settings.shouldIncludeKeyInBackupSections(key, all))
        }
    }

    private val password = "synthetic"
    private val history = """[{"songId":"gone","timestamp":1000,"startTimestamp":null,"durationMs":10,"future":42},{"songId":"gone","timestamp":1000,"startTimestamp":null,"durationMs":10,"future":42}]"""
    private val lyrics = """{"lyric":"آواز","offset":-120,"selection":"دستی"}"""

    private fun seedPrivateData() {
        val prefs = context.getSharedPreferences("rhythm_preferences", 0)
        assertTrue(prefs.edit().clear()
            .putLong("songs_played", 9007199254740993L)
            .putString("song_play_counts", """{"gone":42,"42":3}""")
            .putString("favorite_songs", """["42","gone"]""")
            .putString("saved_queue", """["42","gone","42"]""")
            .putString("saved_original_queue", """["42","42","gone"]""")
            .putInt("saved_queue_index", 2)
            .putString("recently_played_song_cache", """[{"id":"42","title":"Other"}]""")
            .putString("blacklisted_folders", """["content://invalid/old"]""")
            .putString("song_lyrics_preferences", """{"42":"دستی"}""")
            .putStringSet("unknown", setOf("ي", "ی"))
            .putBoolean("flag", true)
            .putFloat("level", -0.0f)
            .putString("spotify_client_secret", "must-not-travel")
            .putString("scrobble_librefm_session_key", "must-not-travel")
            .putBoolean("initial_media_scan_completed", true)
            .putBoolean("onboarding_completed", true)
            .putString("personal_playlist_sync_uri", "must-not-travel")
            .commit())
        for (store in listOf("song_date_added_cache", "genre_cache", "artwork_overrides",
            "library_scan_metadata", "rhythm_stats_db_bridge", "widget_prefs",
            "rhythm_user_preferences", "rhythm_viper_audio_settings")) {
            context.getSharedPreferences(store, 0).edit().clear().putString("42", "حذف").apply()
        }
        File(temp.root, "playback_history.json").writeText(history)
        File(temp.root, "playback_history.json.tmp").writeText("[broken")
        temp.newFolder("lyrics").resolve("آواز.json").writeText(lyrics)
        temp.newFolder("custom_artwork").resolve("art.bin").writeBytes(ByteArray(200000) { it.toByte() })
    }

    private fun replay(file: File): Map<String, ByteArrayOutputStream> {
        val result = mutableMapOf<String, ByteArrayOutputStream>()
        ForkArchive.replay(file, password) { name, data ->
            result.getOrPut(name) { ByteArrayOutputStream() }.write(data)
        }
        return result
    }

    private fun Map<String, ByteArrayOutputStream>.rows(name: String) =
        getValue(name).toString("UTF-8").lineSequence().filter { it.isNotEmpty() }.map { JSONObject(it) }

    private fun verifyEvents(rows: Sequence<JSONObject>, count: Int) {
        var seen = 0
        for (row in rows) {
            val i = ++seen
            assertEquals(i, row.getInt("id"))
            assertEquals(if (i % 2 == 0) "42" else "gone", row.getString("songId"))
            assertEquals(if (i % 2 == 0) "A" else "Y", row.getString("artist"))
            assertEquals("Same", row.getString("album"))
            assertEquals("Old", row.getString("songTitle"))
            assertEquals(10000L * i, row.getLong("startedAtMs"))
            assertEquals(10000L * i + 7500, row.getLong("endedAtMs"))
            assertEquals(7500L, row.getLong("durationMs"))
            assertEquals(0, row.getInt("completed"))
            assertTrue(row.isNull("genre"))
        }
        assertEquals(count, seen)
    }

    private fun verifySlots(rows: Sequence<JSONObject>) {
        assertEquals(listOf("gone", "remote::9", "42").withIndex().toList(),
            rows.map { IndexedValue(it.getInt("orderIndex"), it.getString("songId")) }.toList())
    }

    @Test fun checksDetectSwappedCreditsOneExtraPlayAndOneMovedSlot() = runBlocking {
        fixture { db ->
            db.openHelper.writableDatabase.seed(2)
            val manager = BackupRestoreManager(context, settings, db)
            val evidence = replay(manager.exportSnapshot(temp.newFolder("mutations"), password, null) { null }.file)
            val events = evidence.rows("room/listening_spans").toList()
            val slots = evidence.rows("room/playlist_songs").toList()
            verifyEvents(events.asSequence(), 2)
            verifySlots(slots.asSequence())
            assertThrows(AssertionError::class.java) { verifyEvents((events + events.last()).asSequence(), 2) }
            events.first().put("artist", "A")
            events.last().put("artist", "Y")
            assertThrows(AssertionError::class.java) { verifyEvents(events.asSequence(), 2) }
            slots.first().put("orderIndex", 3)
            assertThrows(AssertionError::class.java) { verifySlots(slots.asSequence()) }
        }
    }

    @Test fun encryptedSnapshotPreservesEveryStoreAndReplaysWithoutWrites() = runBlocking {
        fixture { db ->
            val sql = db.openHelper.writableDatabase
            sql.seed(25000)
            seedPrivateData()
            val manager = BackupRestoreManager(context, settings, db)
            val directory = temp.newFolder("exports")
            val copy = manager.exportSnapshot(directory, password, null) { null }
            val original = BackupArchive.sha256Hex(copy.file.readBytes())
            assertEquals(25000L, copy.report.entries.getValue("room/listening_spans").count)
            assertEquals(25000L, copy.report.entries.getValue("room/listening_spans").highWater)
            assertEquals(2L, copy.report.entries.getValue("files/playback_history.json").count)
            assertTrue(copy.report.manifest["gaps"].toString().contains("unparsed:files/playback_history.json.tmp"))
            assertFalse(copy.file.readBytes().decodeToString().contains("ویرایش"))
            val evidence = replay(copy.file)
            val second = replay(copy.file)
            assertEquals(evidence.mapValues { BackupArchive.sha256Hex(it.value.toByteArray()) },
                second.mapValues { BackupArchive.sha256Hex(it.value.toByteArray()) })
            verifyEvents(evidence.rows("room/listening_spans"), 25000)
            val song = evidence.rows("room/songs").single()
            assertEquals("ویرایش", song.getString("title"))
            assertEquals("گروه", song.getString("albumArtist"))
            assertEquals(1000000000L, song.getLong("dateAdded"))
            assertEquals(1700000000000L, song.getLong("dateModified"))
            assertEquals("Rock, Pop", song.getString("genre"))
            assertEquals(listOf("الف" to 0, "ب" to 0, "گروه" to 1),
                evidence.rows("room/song_artists").map { it.getString("artistName") to it.getInt("groupByAlbumArtist") }.toList())
            verifySlots(evidence.rows("room/playlist_songs"))
            assertEquals(listOf("دستی", "On Repeat"), evidence.rows("room/playlists").map { it.getString("name") }.toList())
            val totals = evidence.rows("room/song_engagements").single()
            assertEquals(7331, totals.getInt("playCount"))
            assertEquals(9007199254740993L, totals.getLong("totalPlayDurationMs"))
            assertEquals(12345, totals.getInt("lastPlayedAtMs"))
            assertEquals(11, totals.getInt("skipCount"))
            assertEquals(3141, evidence.rows("room/audio_bookmarks").single().getInt("positionMs"))
            assertEquals("یادداشت", evidence.rows("room/audio_bookmarks").single().getString("label"))
            val rule = evidence.rows("room/transition_rules").single()
            assertEquals("gone", rule.getString("fromSongId"))
            assertEquals("42", rule.getString("toSongId"))
            assertEquals("p", rule.getString("scopeId"))
            assertEquals(2, evidence.rows("room/pending_scrobbles").single().getInt("attemptCount"))
            assertEquals("missing", evidence.rows("room/offline_tracks").single().getString("localPath"))
            val prefs = evidence.rows("prefs/rhythm_preferences").associateBy { it.getString("key") }
            assertEquals("Long", prefs.getValue("songs_played").getString("type"))
            assertEquals(9007199254740993L, prefs.getValue("songs_played").getLong("value"))
            assertEquals((-0.0f).toRawBits(), prefs.getValue("level").getInt("value"))
            assertEquals(2, prefs.getValue("saved_queue_index").getInt("value"))
            for (key in listOf("saved_queue", "saved_original_queue", "song_play_counts", "song_lyrics_preferences",
                "recently_played_song_cache", "blacklisted_folders")) {
                assertEquals(context.getSharedPreferences("rhythm_preferences", 0).getString(key, null),
                    prefs.getValue(key).getString("value"))
            }
            val favorites = JSONArray(prefs.getValue("favorite_songs").getString("value"))
            assertEquals(setOf("42", "gone"), (0 until favorites.length()).map(favorites::getString).toSet())
            assertEquals("""["ي","ی"]""", prefs.getValue("unknown").getJSONArray("value").toString())
            assertFalse(prefs.keys.any { it.contains("completed") || it.contains("secret") || it.contains("session_key") })
            assertFalse(evidence.values.any { it.toString("UTF-8").contains("must-not-travel") })
            assertEquals(9, evidence.keys.count { it.startsWith("prefs/") })
            assertEquals("حذف", evidence.rows("prefs/artwork_overrides").single().getString("value"))
            assertEquals(history, evidence.getValue("files/playback_history.json").toString("UTF-8"))
            assertEquals("[broken", evidence.getValue("files/playback_history.json.tmp").toString("UTF-8"))
            assertEquals(lyrics, evidence.getValue("files/lyrics/آواز.json").toString("UTF-8"))
            assertTrue(ByteArray(200000) { it.toByte() }.contentEquals(evidence.getValue("files/custom_artwork/art.bin").toByteArray()))
            assertEquals(25000, db.listeningStatsDao().getSpanCount())
            assertEquals(history, File(temp.root, "playback_history.json").readText())
            assertEquals(original, BackupArchive.sha256Hex(copy.file.readBytes()))
            val name = checkNotNull(db.openHelper.databaseName)
            db.close()
            val reopened = Room.databaseBuilder(app, RhythmDatabase::class.java, name).build()
            try {
                assertEquals(25000, reopened.listeningStatsDao().getSpanCount())
                assertEquals(listOf("gone", "remote::9", "42"), reopened.playlistDao().getSongIdsForPlaylist("p"))
                assertEquals(copy.report, ForkArchive.inspect(copy.file, password))
            } finally {
                reopened.close()
            }
        }
    }

    @Test fun concurrentPlaybackStaysAfterCutoffAndFailedCapturePreservesPreviousCopy() = runBlocking {
        fixture { db ->
            val manager = BackupRestoreManager(context, settings, db)
            val directory = temp.newFolder("snapshots")
            val scope = CoroutineScope(Dispatchers.IO + Job())
            context.getSharedPreferences("rhythm_stats_db_bridge", 0).edit().clear().apply()
            val stats = PlaybackStatsRepository(context, coroutineScopeOverride = scope, mirror = db)
            try {
                fun play(id: String) = stats.recordPlayback(id, "Song", "X", "Album", null, 5000L, 10000L)
                play("before")
                val first = manager.exportSnapshot(directory, password, stats) {
                    play("after")
                    JsonObject().apply { addProperty("elapsedMs", 1234) }
                }
                val hash = BackupArchive.sha256Hex(first.file.readBytes())
                val firstCheckpoint = replay(first.file).getValue("recorder/boundary").toString("UTF-8")
                assertEquals(1234, JSONObject(firstCheckpoint).getInt("elapsedMs"))
                val next = manager.exportSnapshot(directory, password, stats) { null }
                fun ids(file: File): List<String> {
                    val contents = replay(file)
                    val array = JSONArray(contents.getValue("files/playback_history.json").toString("UTF-8"))
                    val ids = (0 until array.length()).map { array.getJSONObject(it).getString("songId") }
                    assertEquals(ids, contents.rows("room/listening_spans").map { it.getString("songId") }.toList())
                    assertEquals(ids.size, contents.rows("room/song_engagements").sumOf { it.getInt("playCount") })
                    return ids
                }
                assertEquals(listOf("before"), ids(first.file))
                assertEquals(listOf("before", "after"), ids(next.file))
                assertEquals(first.report.manifest["sourceId"], next.report.manifest["sourceId"])
                assertFalse(first.report.manifest["backupId"] == next.report.manifest["backupId"])
                val lyric = temp.newFolder("lyrics").resolve("test")
                lyric.writeText("original")
                assertTrue(runCatching {
                    manager.exportSnapshot(directory, password, stats) { lyric.writeText("changed"); null }
                }.isFailure)
                assertTrue(runCatching {
                    manager.exportSnapshot(directory, password, stats) {
                        context.getSharedPreferences("rhythm_preferences", 0).edit().putInt("saved_queue_index", 1).apply()
                        null
                    }
                }.isFailure)
                assertEquals(2, directory.listFiles()!!.size)
                assertEquals(hash, BackupArchive.sha256Hex(first.file.readBytes()))
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun pickerDestinationIsReopenedAndNeverOverwritten() = runBlocking {
        fixture { db ->
            val scope = CoroutineScope(Dispatchers.IO + Job())
            val original = """[{"songId":"gone","timestamp":10,"durationMs":1,"extra":"زبان"}]"""
            File(temp.root, "playback_history.json").writeText(original)
            val stats = PlaybackStatsRepository(context, coroutineScopeOverride = scope, mirror = db)
            stats.recordPlayback("new", "Song", "X", "Album", null, 8000L, 20000L)
            val manager = BackupRestoreManager(context, settings, db)
            val destination = temp.newFile("picker.rhythm-personal")
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.provider", destination)
            temp.newFolder("cache")
            try {
                val report = manager.exportSnapshot(uri, password, stats) { null }
                val bytes = destination.readBytes()
                val path = "files/history_evidence/${BackupArchive.sha256Hex(original.toByteArray())}.json"
                assertEquals(original, replay(destination).getValue(path).toString("UTF-8"))
                assertEquals(2L, report.entries.getValue("room/listening_spans").count)
                assertEquals(report, ForkArchive.inspect(destination, password))
                assertTrue(app.inspectDocument(uri, password).contains("Personal v1"))
                assertTrue(runCatching { app.inspectDocument(uri, "wrong") }.isFailure)
                assertTrue(runCatching { manager.exportSnapshot(uri, password, stats) { null } }.isFailure)
                assertTrue(destination.readBytes().contentEquals(bytes))
                assertTrue(context.cacheDir.listFiles()!!.isEmpty())
                val legacy = temp.newFile("input.rhythm")
                val raw = manager.createBackupPayload()
                legacy.writeBytes(BackupArchive.createArchiveBytes(raw))
                val oldUri = FileProvider.getUriForFile(app, "${app.packageName}.provider", legacy)
                assertTrue(app.inspectDocument(oldUri, "").contains("Legacy v5"))
                assertEquals(raw, BackupArchive.readPayload(legacy.readBytes()))
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun unsupportedSchemaMissingTableAndSymlinksNeverPublish() = runBlocking {
        fixture { db ->
            val sql = db.openHelper.writableDatabase
            val directory = temp.newFolder("blocked")
            val manager = BackupRestoreManager(context, settings, db)
            sql.seed(1)
            val before = RoomEvidence.inspect(sql) { _, _ -> }
            assertEquals(16, before.version)
            assertEquals(1L, before.counts["listening_spans"])
            val secret = temp.newFile("elsewhere").apply { writeText("unrelated") }
            val link = File(temp.newFolder("lyrics"), "link")
            java.nio.file.Files.createSymbolicLink(link.toPath(), secret.toPath())
            suspend fun reject() {
                assertTrue(runCatching { manager.exportSnapshot(directory, password, null) { null } }.isFailure)
                assertTrue(directory.listFiles()!!.isEmpty())
            }
            reject()
            assertEquals("unrelated", secret.readText())
            assertTrue(link.delete())
            assertEquals(before, RoomEvidence.inspect(sql) { _, _ -> })
            sql.execSQL("UPDATE room_master_table SET identity_hash = 'unknown'")
            reject()
            sql.execSQL("UPDATE room_master_table SET identity_hash = ?", arrayOf(before.identity))
            sql.execSQL("DROP TABLE pending_scrobbles")
            reject()
            assertEquals(1, db.listeningStatsDao().getSpanCount())
        }
    }
}
