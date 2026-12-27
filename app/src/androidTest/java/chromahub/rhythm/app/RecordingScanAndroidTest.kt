package chromahub.rhythm.app

import android.content.ContextWrapper
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.core.domain.backup.ForkArchive
import chromahub.rhythm.app.core.domain.backup.RestoreSession
import chromahub.rhythm.app.core.domain.backup.SnapshotCapture
import chromahub.rhythm.app.core.domain.scan.MediaInventory
import chromahub.rhythm.app.core.domain.scan.MediaScanEngine
import chromahub.rhythm.app.core.domain.scan.VolumeStamp
import chromahub.rhythm.app.core.domain.scan.editCatalog
import chromahub.rhythm.app.core.domain.scan.retireDeletedAsset
import chromahub.rhythm.app.shared.data.model.MediaScanMode
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.toEntity
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecordingScanAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    @get:Rule val temp = TemporaryFolder(app.cacheDir)
    private val prefs = mutableSetOf<String>()
    private val context = object : ContextWrapper(app) {
        override fun getApplicationContext() = this
        override fun getDatabasePath(name: String) = temp.root.resolve(name)
        override fun getFilesDir() = temp.root.resolve("files").apply { mkdirs() }
        override fun getCacheDir() = temp.root.resolve("cache").apply { mkdirs() }
        override fun getNoBackupFilesDir() = temp.root.resolve("private").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("${temp.root.name}_$name".also { prefs.add(it) }, mode)
    }

    private data class Row(
        val id: Long = 7, val path: String = "/Music/Aa.wav", val digest: String = "a",
        val key: String? = "dev:12", val added: Long? = 1600000000, val created: Long = 1,
        val volume: String = "external_primary"
    )

    private val provider = object : MediaInventory(context) {
        var rows = listOf(Row())
        var stamps = listOf(VolumeStamp("external_primary", "epoch", 3L))
        var fault = ""
        var onRead: suspend () -> Unit = {}
        override fun volumes(): List<VolumeStamp> {
            if (fault == "permission") throw SecurityException()
            return stamps
        }
        override fun query(volume: String, projection: Array<String>): Cursor? {
            if (fault == "null") return null
            val cursor = object : MatrixCursor(projection) {
                override fun getCount() = super.getCount() + if (fault == "partial") 1 else 0
            }
            for (item in rows.filter { it.volume == volume }) {
                val data = mapOf("_id" to item.id, "_data" to item.path, "_size" to 123,
                    "title" to "Example", "artist" to "Artist", "album" to "Album", "duration" to 5000,
                    "is_music" to 1, "mime_type" to "audio/wav", "date_added" to item.added,
                    "date_modified" to 1700000000, "generation_added" to item.created, "generation_modified" to 2)
                cursor.addRow(projection.map { data[it] })
            }
            return cursor
        }
        override suspend fun fingerprint(uri: Uri, expectedSize: Long): Pair<String, String?> {
            if (fault == "unavailable") error("unavailable media")
            if (fault == "revoked") fault = "permission"
            if (fault == "generation") stamps = stamps.map { it.copy(generation = 4) }
            onRead()
            val row = rows.single { it.id.toString() == uri.lastPathSegment && it.volume == uri.pathSegments.first() }
            return row.digest.repeat(64) to row.key
        }
    }

    private fun fixture(block: suspend (RhythmDatabase, AppSettings, MediaScanEngine) -> Unit) = runBlocking {
        val db = RhythmDatabase.openLibrary(context)
        try {
            val settings = AppSettings(context, setup = true)
            block(db, settings, MediaScanEngine(context, db, settings, provider))
        } finally {
            db.close()
            prefs.forEach(app::deleteSharedPreferences)
        }
    }

    @Test fun incompleteInventoriesNeverPublishOrAdvanceBaseline() = fixture { db, settings, engine ->
        val first = engine.performScan().single()
        val timestamp = settings.lastScanTimestamp.value
        val dao = db.recordingDao()
        val baseline = dao.inventory()
        val bindings = dao.latest()
        val volumes = provider.stamps
        for (fault in listOf("null", "partial", "permission", "revoked", "unavailable", "generation", "unmounted")) {
            provider.fault = fault
            if (fault == "unmounted") provider.stamps = listOf(VolumeStamp("other", "e", 0))
            assertTrue(fault, runCatching { engine.performScan(forceRefresh = true) }.isFailure)
            assertFalse(engine.report.value!!.complete)
            assertEquals(timestamp, settings.lastScanTimestamp.value)
            assertEquals(baseline, dao.inventory())
            assertEquals(bindings, dao.latest())
            assertEquals(first.id, db.songDao().searchSongsFts("Example").single().id)
            provider.stamps = volumes
        }
        provider.fault = ""
        provider.rows = emptyList()
        assertTrue(engine.performScan().isEmpty())
        assertTrue(engine.report.value!!.complete)
        assertEquals(0, dao.inventory().single().rawCount)
        assertEquals("missing", dao.recordings().single().status)
        assertEquals(null, dao.latest().single().active)
        assertTrue(db.songDao().searchSongsFts("Example").isEmpty())
        provider.rows = listOf(Row())
        assertEquals(first.id, engine.performScan().single().id)
    }

    @Test fun moveRebuildExclusionAndReplayKeepOneOwner() = fixture { db, settings, engine ->
        val first = engine.performScan().single()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("INSERT INTO playlists VALUES('p','Playlist',1,2,NULL)")
        sql.execSQL("INSERT INTO playlist_songs VALUES('p',?,4)", arrayOf(first.id))
        sql.execSQL("INSERT INTO song_engagements VALUES(?,42,123,1,0)", arrayOf(first.id))
        sql.execSQL("UPDATE songs SET title='Edited', artist='Solo'")
        provider.rows = listOf(Row(8, "/Elsewhere/BB.wav", added = 1700000000, created = 3))
        val moved = engine.performScan().single()
        assertEquals(first.id, moved.id)
        assertEquals(1600000000000L, moved.dateAdded)
        assertEquals("Edited", moved.title)
        assertEquals(moved.id, db.songDao().searchSongsFts("Edited").single().id)
        assertEquals("Solo", db.songArtistDao().getAllSongArtists(false).single().artistName)
        assertEquals("Solo", db.artistDao().getArtists(true).single().name)
        settings.addToBlacklist(first.id)
        assertTrue(engine.performScan().isEmpty())
        assertFalse(engine.report.value!!.observations.single().eligible)
        assertEquals("excluded", db.recordingDao().recordings().single().status)
        val inventory = db.recordingDao().inventory().single()
        assertEquals(1, inventory.rawCount)
        assertEquals(0, inventory.eligibleCount)
        settings.removeFromBlacklist(first.id)
        provider.stamps = listOf(VolumeStamp("external_primary", "rebuilt", 1))
        provider.rows = listOf(provider.rows.single().copy(id = 99, key = null, added = null))
        repeat(3) { assertEquals(first.id, engine.performScan(forceRefresh = true).single().id) }
        val dao = db.recordingDao()
        val active = dao.latest().single()
        assertEquals(3L, active.version)
        assertEquals("99", active.asset.alias)
        assertEquals("rebuilt", active.asset.epoch)
        assertEquals(true, active.active)
        assertTrue(runCatching { dao.bind(listOf(active.copy(version = 4))) }.isFailure)
        assertTrue(runCatching { dao.bind(listOf(active.copy(recordingId = "unknown"))) }.isFailure)
        sql.query("SELECT alias FROM personal_bindings WHERE validUntil IS NOT NULL ORDER BY version").use {
            assertEquals(listOf("7", "8"), buildList { while (it.moveToNext()) add(it.getString(0)) })
        }
        assertEquals(listOf(first.id), db.playlistDao().getSongIdsForPlaylist("p"))
        val copy = ForkArchive.publish(temp.root, "fixture") { SnapshotCapture(context, db).capture(it, null) { null } }
        val target = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String) = temp.root.resolve("other-$name")
            override fun getNoBackupFilesDir() = temp.root.resolve("other").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences("other-$name", mode)
        }
        check(RestoreSession.directory(target).mkdir())
        val blank = RhythmDatabase.openLibrary(target)
        try {
            RestoreSession(target, blank).use { session ->
                repeat(2) { copy.file.inputStream().use { session.restore(it, "fixture") } }
                session.selected { _, restored ->
                    assertEquals(dao.recordings(), restored.recordingDao().recordings())
                    assertEquals(dao.history(), restored.recordingDao().history())
                    assertEquals(dao.inventory(), restored.recordingDao().inventory())
                    assertEquals(db.listeningStatsDao().getAllEngagements(), restored.listeningStatsDao().getAllEngagements())
                    assertEquals(listOf(first.id), restored.playlistDao().getSongIdsForPlaylist("p"))
                }
            }
        } finally { blank.close() }
    }

    @Test fun playlistSnapshotsOnlyPersistStreamingMetadata() = fixture { db, _, engine ->
        val local = engine.performScan().single()
        val stream = local.copy(id = "server::7", title = "Remote", uri = Uri.parse("streaming://track/7"), path = null)
        val dao = db.songDao()
        dao.storeStreams(listOf(local.copy(title = "Stale"), stream, stream.copy(id = local.id)))
        assertEquals(local.title, dao.getSongById(local.id)?.title)
        assertEquals(local.id, engine.performScan().single().id)
        assertEquals(stream.title, dao.getSongById(stream.id)?.title)
        assertTrue(dao.searchSongsFts("Remote").isEmpty())
        assertEquals(listOf(local.id), db.recordingDao().recordings().map { it.song.id })
    }

    @Test fun duplicatePhysicalLocatorsCannotCreateTwoOwners() = fixture { db, _, engine ->
        provider.rows += Row(8, "/Music/link.wav")
        assertTrue(engine.performScan().isEmpty())
        assertEquals(2, engine.report.value!!.unresolved.size)
        assertTrue(db.recordingDao().recordings().isEmpty())
        provider.rows = listOf(Row(), Row(8, "/Music/copy.wav", key = "dev:13"))
        assertEquals(2, engine.performScan().size)
        val (one, two) = db.recordingDao().latest()
        db.recordingDao().close(two.recordingId, 42)
        val duplicate = two.copy(version = 2, asset = two.asset.copy(fileKey = one.asset.fileKey))
        assertTrue(runCatching { db.recordingDao().bind(listOf(duplicate)) }.isFailure)
    }

    @Test fun providerSecondsAreConvertedExactlyOnce() = fixture { db, _, engine ->
        provider.rows = listOf(Row(added = 42))
        val first = engine.performScan().single()
        assertEquals(42000L, first.dateAdded)
        assertEquals(42000L, first.toEntity().dateAdded)
        assertEquals(42L, db.recordingDao().recordings().single().originalRaw)
    }

    @Test fun unchangedProviderDateOnReplacedBytesIsOnlyRawEvidence() = fixture { db, _, engine ->
        val original = engine.performScan().single()
        provider.rows = listOf(Row(digest = "b"))
        val replacement = engine.performScan().single()
        assertNotEquals(original.id, replacement.id)
        assertEquals(0L, replacement.dateAdded)
        val records = db.recordingDao().recordings().associateBy { it.song.id }
        assertEquals(original.dateAdded, records.getValue(original.id).originalMs)
        val new = records.getValue(replacement.id)
        assertEquals(Row().added, new.originalRaw)
        assertEquals(null, new.originalMs)
        assertEquals(0L, engine.performScan().single().dateAdded)
    }

    @Test fun reusedAliasesDigestAloneAndAmbiguousMovesNeverTransfer() = fixture { db, _, engine ->
        val old = engine.performScan().single()
        provider.rows = listOf(Row(digest = "b", added = null))
        val reused = engine.performScan().single()
        assertNotEquals(old.id, reused.id)
        assertEquals(0L, reused.dateAdded)
        provider.rows = listOf(Row(8, "/Music/BB.wav", key = null, added = Long.MAX_VALUE))
        assertEquals(Row().path.hashCode(), provider.rows.single().path.hashCode())
        val sameHash = engine.performScan().single()
        assertNotEquals(old.id, sameHash.id)
        assertEquals(0L, sameHash.dateAdded)
        provider.rows = listOf(Row(9, "/Music/new.wav"), Row(10, "/Music/other.wav"))
        assertTrue(engine.performScan().isEmpty())
        assertEquals(2, engine.report.value!!.unresolved.size)
        assertTrue(db.recordingDao().latest().none { it.active == true })
        assertEquals(3, db.recordingDao().recordings().size)
    }

    @Test fun aliasesAreScopedAndConcurrentScansRejectLateEdits() = fixture { db, settings, engine ->
        provider.stamps += VolumeStamp("removable", "epoch", 3L)
        provider.rows += Row(volume = "removable", path = "/card/song.wav")
        val other = MediaScanEngine(context, db, settings, provider)
        val scans = coroutineScope { listOf(engine, other).map { async { it.performScan() } }.awaitAll() }
        assertEquals(scans.first(), scans.last())
        assertEquals(2, scans.first().map { it.id }.distinct().size)
        assertEquals(2, db.recordingDao().latest().count { it.active == true && it.asset.alias == "7" })
        val baseline = db.recordingDao().inventory()
        provider.onRead = { db.openHelper.writableDatabase.execSQL("UPDATE songs SET title='Manual'") }
        assertTrue(runCatching { engine.performScan() }.isFailure)
        assertEquals(baseline, db.recordingDao().inventory())
        assertEquals(2, db.songDao().searchSongsFts("Manual").size)
        provider.onRead = {}
        assertTrue(engine.performScan().all { it.title == "Manual" })
    }

    @Test fun staleEditsTombstonesAndFailedPublicationCannotStealAnAsset() = fixture { db, settings, engine ->
        val first = engine.performScan().single()
        val dao = db.recordingDao()
        val old = dao.recordings().single().song
        val revision = dao.revision()
        assertTrue(db.editCatalog(settings, revision, listOf(old.copy(title = "Saved", artist = "Artist2"))))
        assertFalse(db.editCatalog(settings, revision, listOf(old.copy(title = "Stale"))))
        assertFalse(db.editCatalog(settings, dao.revision(), listOf(old.copy(dateAdded = 44))))
        assertEquals("Artist2", db.artistDao().getArtists(false).single().name)
        val sql = db.openHelper.writableDatabase
        val baseline = dao.inventory()
        val bindings = dao.latest()
        sql.execSQL("""CREATE TRIGGER block_inventory BEFORE UPDATE ON personal_inventory
            BEGIN SELECT RAISE(ABORT,'synthetic full disk'); END""")
        provider.rows = listOf(Row(22, "/Music/next.wav"))
        assertTrue(runCatching { engine.performScan() }.isFailure)
        assertEquals(baseline, dao.inventory())
        assertEquals(bindings, dao.latest())
        assertEquals(old.uri, db.songDao().searchSongsFts("Saved").single().uri)
        sql.execSQL("DROP TRIGGER block_inventory")
        val moved = engine.performScan().single()
        assertFalse(db.retireDeletedAsset(settings, first.id, old.uri))
        assertTrue(db.retireDeletedAsset(settings, first.id, moved.uri.toString()))
        assertFalse(db.retireDeletedAsset(settings, first.id, moved.uri.toString()))
        assertEquals("deleted", dao.recordings().single().status)
        assertEquals("Saved", dao.recordings().single().song.title)
        assertNotEquals(first.id, engine.performScan().single().id)
        assertEquals(1, dao.latest().count { it.active == true })
    }

    @Test fun inclusionFollowsVerifiedOwnershipAndNeverAReusedRow() = fixture { db, settings, engine ->
        val first = engine.performScan().single()
        settings.setMediaScanMode(MediaScanMode.WHITELIST)
        settings.addToWhitelist(first.id)
        provider.rows = listOf(Row(id = 10, path = "/Music/moved.wav"))
        assertEquals(first.id, engine.performScan().single().id)
        provider.rows = listOf(provider.rows.single().copy(digest = "b"))
        assertTrue(engine.performScan().isEmpty())
        assertEquals(0, db.recordingDao().inventory().single().eligibleCount)
        assertEquals(1, db.recordingDao().recordings().size)
    }

    @Test fun legacyAndForeignAssignmentsCannotGrantAReusedAlias() = fixture { db, _, engine ->
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""INSERT INTO songs (id,title,artist,album,albumId,duration,uri,path,trackNumber,year,dateAdded,dateModified,discNumber)
            VALUES ('7','Example','Artist','Album','0',5000,'content://media/external_primary/audio/media/7','/Music/Aa.wav',0,0,99,1700000000000,1),
                ('remote::7','Stream','Artist','Album','0',5000,'streaming://host/7',NULL,0,0,0,0,1)""")
        sql.execSQL("INSERT INTO playlists VALUES ('p','Original',1,2,NULL)")
        sql.execSQL("INSERT INTO playlist_songs VALUES ('p','7',3),('p','remote::7',6)")
        RhythmDatabase.seedLegacyRecordings(sql)
        assertTrue(db.songDao().getAllSongs().isEmpty())
        val first = engine.performScan().single()
        val dao = db.recordingDao()
        assertNotEquals("7", first.id)
        val original = dao.recordings().single { it.song.id == "7" }
        assertEquals("unresolved", original.status)
        assertEquals(null, original.originalMs)
        assertEquals(99L, original.originalRaw)
        dao.update(listOf(original.copy(originalRaw = 44, originalMs = 44, dateSource = "invented")))
        assertEquals(original, dao.recordings().single { it.song.id == "7" })
        context.noBackupFilesDir.resolve("snapshot-source").writeText(java.util.UUID.randomUUID().toString())
        val second = engine.performScan().single()
        assertNotEquals(first.id, second.id)
        assertEquals(listOf("7", "remote::7"), db.playlistDao().getSongIdsForPlaylist("p"))
        assertEquals("streaming://host/7", db.songDao().getSongById("remote::7")?.uri)
        assertEquals(3, dao.recordings().size)
        val active = dao.latest().single { it.active == true }
        assertTrue(runCatching { dao.bind(listOf(active.copy(recordingId = first.id, version = 2))) }.isFailure)
        assertEquals(1, dao.latest().count { it.active == true })
    }
}
