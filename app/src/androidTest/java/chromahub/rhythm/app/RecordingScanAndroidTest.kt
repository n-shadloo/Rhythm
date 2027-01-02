package chromahub.rhythm.app

import chromahub.rhythm.app.features.local.data.repository.PlaylistDocument
import chromahub.rhythm.app.features.local.data.repository.PlaylistSync
import chromahub.rhythm.app.features.local.data.repository.PlaylistStore
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.core.domain.scan.DeviceDeletion
import chromahub.rhythm.app.core.domain.scan.DuplicateReview
import chromahub.rhythm.app.core.domain.scan.MergePreview
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder
import chromahub.rhythm.app.features.local.data.database.entity.AudioBookmarkEntity
import chromahub.rhythm.app.infrastructure.service.player.ListeningMeter
import chromahub.rhythm.app.infrastructure.service.player.ListeningItem
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.data.repository.StatsStore
import chromahub.rhythm.app.shared.data.repository.StatsTimeRange
import chromahub.rhythm.app.util.DecodedAudio
import android.content.ContextWrapper
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.core.domain.scan.RecordingJournal
import chromahub.rhythm.app.core.domain.scan.RecordingWorker
import chromahub.rhythm.app.core.domain.scan.LibraryLookups
import chromahub.rhythm.app.core.domain.scan.LookupResult
import chromahub.rhythm.app.core.domain.scan.enrollLookups
import chromahub.rhythm.app.features.local.data.database.LibraryLookup
import androidx.room.withTransaction
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject
import chromahub.rhythm.app.features.local.data.repository.MusicRepository
import chromahub.rhythm.app.shared.data.model.LyricsData
import chromahub.rhythm.app.shared.data.model.LyricsSourcePreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.flow.produceIn
import chromahub.rhythm.app.infrastructure.service.player.queueItem
import chromahub.rhythm.app.infrastructure.service.player.resolveQueue
import chromahub.rhythm.app.infrastructure.service.player.occurrence
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.infrastructure.service.player.QueueFilters
import chromahub.rhythm.app.infrastructure.service.player.queueCatalog
import chromahub.rhythm.app.infrastructure.service.player.Release
import chromahub.rhythm.app.features.local.data.repository.SavedLibrary
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.util.StoragePathUtils
import chromahub.rhythm.app.core.domain.scan.AudioFingerprint
import chromahub.rhythm.app.core.domain.scan.LocalFingerprints
import chromahub.rhythm.app.core.domain.scan.decide
import chromahub.rhythm.app.core.domain.scan.reviewTarget
import chromahub.rhythm.app.core.domain.scan.undoReview
import chromahub.rhythm.app.core.domain.scan.Decision
import chromahub.rhythm.app.network.Field
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.network.Front
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import chromahub.rhythm.app.shared.data.repository.historyHash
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
import chromahub.rhythm.app.features.local.data.database.entity.toSong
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
        val volume: String = "external_primary", val album: String = "Album"
    )

    private val provider = object : MediaInventory(context) {
        var rows = listOf(Row())
        var stamps = listOf(VolumeStamp("external_primary", "epoch", 3L))
        override var retags = emptyMap<String, String>()
        var fault = ""
        var stamp: String? = null
        override fun fileStamp(row: chromahub.rhythm.app.core.domain.scan.MediaObservation) = stamp
        var onRead: suspend () -> Unit = {}
        override suspend fun lost(asset: AssetEvidence) = fault.isEmpty() &&
            volumes().any { it.volume == asset.volume && it.epoch == asset.epoch } &&
            rows.none { it.id.toString() == asset.alias || it.digest.repeat(64) == asset.sha256 }
        override fun current(asset: AssetEvidence) = volumes().any { it.volume == asset.volume &&
            it.epoch == asset.epoch } && rows.any {
                it.id.toString() == asset.alias && it.path == asset.path && it.volume == asset.volume
            }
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
                    "title" to "Example", "artist" to "Artist", "album" to item.album, "duration" to 5000,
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

    @Test fun manualModeRejectsImportUntilExplicitRefresh() = fixture { db, settings, engine ->
        settings.setManualLibraryScanOnly(true)
        settings.requestFullMediaRescanOnNextLaunch()
        assertTrue(MusicRepository(context, db, settings).loadSongs().isEmpty())
        assertTrue(settings.consumePendingFullMediaRescanRequest())
        var reads = 0
        provider.onRead = { reads++ }
        assertTrue(runCatching { engine.performScan(generation = "import") }.isFailure)
        assertEquals(0, reads)
        assertTrue(db.lookups().pending(Long.MAX_VALUE).isEmpty())
        val id = engine.performScan().single().id
        assertEquals(4, db.lookups().rows(id).size)
        settings.setManualLibraryScanOnly(false)
        provider.rows += Row(8, "/Music/BB.wav", "b", "dev:13")
        engine.performScan(generation = "import")
        assertEquals(8, db.lookups().pending(Long.MAX_VALUE).size)
    }

    @Test fun completeScanCapturesDependentLookupsOnce() = fixture { db, _, engine ->
        repeat(2) { engine.performScan() }
        db.openHelper.readableDatabase.query("SELECT kind FROM personal_lookups ORDER BY kind").use { rows ->
            assertEquals(listOf("cover", "identify", "lyrics", "review"),
                buildList<String> { while (rows.moveToNext()) add(rows.getString(0)) })
        }
    }

    @Test fun setupRetriesHeldInventoryAfterTheSameAssetBecomesReadable() = fixture { db, _, engine ->
        val generation = "setup-retry/inventory"
        var reads = 0
        provider.onRead = {
            if (++reads == 2) throw java.io.IOException("Transient provider read failure")
        }
        assertTrue(runCatching { engine.performScan(setup = true, generation = generation) }.isFailure)
        assertEquals(1, db.workDao().unfinished(generation))
        val song = db.songDao().getAllSongs().single()
        val binding = checkNotNull(db.recordingDao().binding(song.id))

        assertEquals(song.id, engine.performScan(setup = true, generation = generation).single().id)
        assertEquals(binding, db.recordingDao().binding(song.id))
        assertEquals(0, db.workDao().unfinished(generation))
    }

    @Test fun receiptsSurviveWorkerExitReopenAndTenThousandRacingEntries() = fixture { db, settings, engine ->
        val original = engine.performScan().single()
        val record = checkNotNull(db.recordingDao().recording(original.id))
        val binding = checkNotNull(db.recordingDao().binding(original.id))
        val records = (1..10_000).map { record.copy(song = record.song.copy(id = "batch-$it")) }
        val songs = records.map { it.song }
        val assets = songs.associate { it.id to binding.copy(recordingId = it.id) }
        val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<Pair<String, String>>()
        suspend fun work(job: LibraryLookup): LookupResult {
            assertTrue(calls.add(job.recordingId to job.kind))
            return LookupResult("local")
        }
        db.recordingDao().insert(records)
        suspend fun publish(count: Int) = db.withTransaction {
            db.enrollLookups(settings, songs.take(count), assets, emptyMap(), true)
        }
        publish(9999)
        val worker = LibraryLookups(context, db, settings)
        // A stop after a committed batch must lose neither the tail nor its receipts.
        worker.drain(128, ::work)
        assertEquals(128, calls.size)
        db.close()
        withDatabase(context) { reopened ->
            val next = LibraryLookups(context, reopened, settings)
            suspend fun finish() {
                while (reopened.lookups().next() != null) next.drain(128, ::work)
            }
            coroutineScope {
                val draining = async(Dispatchers.IO) { finish() }
                val duplicate = async(Dispatchers.IO) {
                    reopened.withTransaction { reopened.enrollLookups(settings, songs, assets, emptyMap(), true) }
                    finish()
                }
                draining.await()
                duplicate.await()
            }
            assertEquals(40004, calls.size)
            assertEquals(null, reopened.lookups().next())
            reopened.withTransaction { reopened.enrollLookups(settings, songs, assets, emptyMap(), true) }
            assertEquals(null, reopened.lookups().next())
            val changed = songs.last().copy(title = "Retagged")
            reopened.enrollLookups(settings, listOf(changed), assets, emptyMap(), true)
            assertEquals(setOf("lyrics", "review"), reopened.lookups().pending(Long.MAX_VALUE).map { it.kind }.toSet())
            next.drain { LookupResult("local") }
            reopened.enrollLookups(settings, listOf(changed), assets, mapOf(changed.id to "new file"), true)
            assertEquals("lyrics", reopened.lookups().pending(Long.MAX_VALUE).single().kind)
        }
    }

    @Test fun lateReceiptAndTransientFailureNeverBecomeAMiss() = fixture { db, settings, engine ->
        val song = engine.performScan().single()
        val worker = LibraryLookups(context, db, settings)
        worker.drain(4) { job ->
            if (job.kind == "lyrics") db.lookups().put(listOf(job.copy(input = "new")))
            LookupResult("retry")
        }
        val rows = db.lookups().rows(song.id)
        assertEquals(0, rows.single { it.kind == "lyrics" }.attempts)
        assertTrue(rows.all { it.state == "queued" })
        assertTrue(rows.filter { it.kind != "lyrics" }.all { it.afterMs > System.currentTimeMillis() })
    }

    @Test fun publicationAsLastWorkerExitsCannotLoseAChild() = fixture { db, settings, engine ->
        val id = engine.performScan().single().id
        val worker = LibraryLookups(context, db, settings)
        worker.drain(3) { LookupResult("local") }
        val last = db.lookups().pending(Long.MAX_VALUE).single()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
        coroutineScope {
            val exiting = async {
                worker.drain(1) {
                    entered.complete(Unit)
                    resume.await()
                    LookupResult("miss")
                }
            }
            entered.await()
            MusicRepository(context, db, settings).saveLyrics(id, "آزمون", LyricsData("آزمون", null), 40)
            engine.performScan()
            val next = async { worker.drain { LookupResult("kept") } }
            resume.complete(Unit)
            exiting.await()
            next.await()
        }
        val lyrics = db.lookups().rows(id).single { it.kind == "lyrics" }
        assertNotEquals(last.input, lyrics.input)
        assertEquals("kept", lyrics.state)
        assertEquals(1, lyrics.attempts)
        assertEquals(null, db.lookups().next())
    }

    @Test fun reviewIsAtomicAcrossReadersScanReopenAndUndo() = fixture { db, settings, engine ->
        val song = engine.performScan().single()
        val dao = db.recordingDao()
        val before = checkNotNull(db.reviewTarget(context, song.id))
        db.artistDao().updateArtworkForArtist(song.artist, "file:///artist_images/manual.jpg")
        val front = fixtureFront()
        val review = before.review(fixtureEdition, listOf(fixtureEdition), front)
        val playlist = PlaylistStore(db)
        playlist.create(Playlist("p", "First", listOf(song)))
        val choices = mapOf(Field.TITLE to Decision.ACCEPT, Field.ARTIST to Decision.ACCEPT,
            Field.ALBUM to Decision.ACCEPT, Field.ALBUM_ARTIST to Decision.ACCEPT,
            Field.GENRE to Decision.REJECT, Field.DISC to Decision.KEEP,
            Field.DATE to Decision.ACCEPT, Field.FRONT to Decision.ACCEPT)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER block_review BEFORE UPDATE ON personal_recordings
            BEGIN SELECT RAISE(ABORT,'synthetic full disk'); END""")
        assertTrue(runCatching { db.decide(context, settings, before, review, choices, front) }.isFailure)
        assertEquals(null, dao.metadata(song.id))
        assertEquals(null, dao.front(review.offers.single { it.field == Field.FRONT }.proposed))
        sql.execSQL("DROP TRIGGER block_review")
        assertFalse(db.decide(context, settings, before, review, choices, Front("wrong", front.bytes, front.source)))
        assertTrue(db.decide(context, settings, before, review, choices, front))
        assertFalse(db.decide(context, settings, before, review, choices, front))
        val now = checkNotNull(db.reviewTarget(context, song.id))
        assertEquals("2018-05", now.state.date)
        assertFalse(db.editCatalog(settings, dao.revision(), listOf(now.song.copy(artworkUri = null))))
        assertFalse(db.editCatalog(settings, dao.revision(), listOf(now.song.copy(albumId = "wrong"))))
        assertEquals(2018, now.song.year)
        assertEquals(1, now.song.discNumber)
        assertEquals(null, now.song.genre)
        assertEquals(Field.TRACK, now.state.pending!!.offers.single().field)
        assertEquals(now.song, db.songDao().searchSongsFts("پیوند").single())
        assertEquals(setOf("A", "ب"), db.artistDao().getArtists(false).map { it.name }.toSet())
        assertEquals("Various Artists", db.artistDao().getArtists(true).single().name)
        assertEquals(now.song.toSong(), playlist.read("p").single().songs.single())
        val repository = MusicRepository(context, db, settings)
        assertEquals(now.song.toSong(), repository.loadSongs().single())
        assertEquals(now.song.toSong(), repository.loadAlbums().single().songs.single())
        val widget = context.getSharedPreferences("widget_prefs", 0)
        widget.edit().putString("song_id", song.id).commit()
        fun verifyWidget(value: chromahub.rhythm.app.shared.data.model.Song) {
            chromahub.rhythm.app.infrastructure.widget.glance.GlanceWidgetUpdater.refreshMetadata(context, mapOf(value.id to value))
            assertEquals(value.title, widget.getString("song_title", null))
            assertEquals(value.artist, widget.getString("artist_name", null))
            assertEquals(value.artworkUri?.toString(), widget.getString("artwork_uri", null))
        }
        verifyWidget(now.song.toSong())
        assertTrue(dao.front(now.song.artworkUri!!.substringAfterLast('/'))!!.bytes().contentEquals(front.bytes))
        assertEquals(now.song, engine.performScan().single().toEntity())
        val saved = db.resolveQueue(listOf(song.queueItem())).single()
        assertEquals(now.song.title, saved.mediaMetadata.title)
        assertEquals(now.song.toSong().artworkUri, saved.mediaMetadata.artworkUri)
        withDatabase(context) { reopened ->
            val pending = checkNotNull(reopened.reviewTarget(context, song.id))
            assertEquals(now, pending)
            assertEquals(listOf(Field.TRACK), pending.review(fixtureEdition, listOf(fixtureEdition), front).offers.map { it.field })
            assertTrue(reopened.decide(context, settings, pending, pending.state.pending!!,
                mapOf(Field.TRACK to Decision.ACCEPT)))
            val final = checkNotNull(reopened.reviewTarget(context, song.id))
            assertEquals(3, final.song.trackNumber)
            assertFalse(reopened.undoReview(context, settings, pending))
            assertTrue(reopened.undoReview(context, settings, final))
            val again = checkNotNull(reopened.reviewTarget(context, song.id))
            assertEquals(now.state, again.state)
            assertTrue(reopened.undoReview(context, settings, again))
        }
        assertEquals(before.song, db.songDao().getSongById(song.id))
        assertEquals(before.state, db.reviewTarget(context, song.id)!!.state)
        assertEquals("file:///artist_images/manual.jpg", db.artistDao().getArtists(false).single().artworkUri)
        assertTrue(db.songDao().searchSongsFts("پیوند").isEmpty())
        assertEquals(before.song, engine.performScan().single().toEntity())
        verifyWidget(song)
    }

    @Test fun lateLookupCannotReplaceManualBlanksOrLockedFields() = fixture { db, settings, engine ->
        val song = engine.performScan().single()
        val before = checkNotNull(db.reviewTarget(context, song.id))
        val review = before.review(fixtureEdition, listOf(fixtureEdition))
        val blank = before.song.copy(title = "", albumArtist = "دستی", artworkUri = null)
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(), listOf(blank), chromahub.rhythm.app.core.domain.scan.CatalogEdit.MANUAL))
        assertFalse(db.decide(context, settings, before, review, mapOf(Field.TITLE to Decision.ACCEPT)))
        assertEquals(blank, engine.performScan().single().toEntity())
        val repository = MusicRepository(context, db, settings)
        assertEquals(null, repository.loadSongs().single().artworkUri)
        assertEquals(null, repository.extractEmbeddedArtworkForSongs(listOf(blank.toSong())).single().artworkUri)
        val late = review.copy(offers = review.offers.filter { it.field == Field.GENRE })
        assertFalse(db.decide(context, settings, checkNotNull(db.reviewTarget(context, song.id)), late,
            mapOf(Field.GENRE to Decision.ACCEPT)))
        assertFalse(db.editCatalog(settings, db.recordingDao().revision(), listOf(blank.copy(title = "automatic"))))
        val locked = checkNotNull(db.reviewTarget(context, song.id))
        val next = locked.review(fixtureEdition, listOf(fixtureEdition), fixtureFront())
        assertTrue(next.offers.none { it.field in setOf(Field.FRONT, Field.TITLE, Field.ALBUM_ARTIST) })
        assertFalse(db.decide(context, settings, locked, next, mapOf(Field.TITLE to Decision.ACCEPT)))
        assertTrue(db.decide(context, settings, locked, next, mapOf(Field.GENRE to Decision.ACCEPT)))
        assertEquals(blank.copy(genre = "Hip-Hop"), engine.performScan().single().toEntity())
        val fresh = checkNotNull(db.reviewTarget(context, song.id))
        val prefs = context.getSharedPreferences("artwork_overrides", 0)
        prefs.edit().putString("uri_${song.id}", "file:///manual").commit()
        assertFalse(db.undoReview(context, settings, fresh))
        assertTrue(db.reviewTarget(context, song.id)!!.manualArt)
    }

    @Test fun rescanKeepsReviewedEdition() = fixture { db, settings, engine ->
        val song = engine.performScan().single().toEntity()
        val edited = song.copy(album = "پیوند", albumId = "mb_release")
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(), listOf(edited)))
        assertEquals(edited, engine.performScan().single().toEntity())
    }

    @Test fun collidingArtistTileIdsNeverMergeCredits() = fixture { db, settings, engine ->
        provider.rows += Row(8, "/Music/b.wav", "b", "dev:13")
        val songs = engine.performScan()
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(), listOf(
            songs.first().copy(artist = "Aa").toEntity(), songs.last().copy(artist = "BB").toEntity())))
        val catalog = db.queueCatalog(settings)
        assertEquals(songs.first().id, catalog.match(QueueFilters(setOf("aa"))).songs.single().id)
        assertEquals(songs.last().id, catalog.match(QueueFilters(setOf("bb"))).songs.single().id)
    }

    @Test fun temporarySelectionUsesCurrentCreditsBindingsAndFavorites() = fixture { db, settings, engine ->
        provider.rows += listOf(Row(8, "/Music/b.wav", "b", "dev:13"), Row(9, "/Music/c.wav", "c", "dev:14"))
        val (a, b, c) = engine.performScan().sortedBy { it.path }
        val tags = listOf(a.copy(artist = "The Weeknd"), b.copy(artist = "NF"),
            c.copy(artist = "The Weeknd;NF", albumArtist = "Various Artists"))
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(), tags.map { it.toEntity() }))
        val artists = (1..1400).mapTo(mutableSetOf()) { "other$it" } + setOf("the weeknd", "nf")
        val filter = QueueFilters(artists)
        suspend fun match(criteria: QueueFilters) = db.queueCatalog(settings).match(criteria)
        assertEquals(tags.map { it.id }.toSet(), match(filter).songs.map { it.id }.toSet())
        assertEquals(listOf(b.id), match(QueueFilters(setOf("nf"), true)).songs.map { it.id })
        val store = SavedLibrary(context, settings, db)
        store.favorites { it.add(c.id) }
        assertEquals(c.id, match(filter.copy(favorites = true)).songs.single().id)
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(),
            listOf(tags[2].copy(artist = "Former", genre = "Classic Rock").toEntity())))
        assertTrue(match(filter.copy(favorites = true)).songs.isEmpty())
        val release = Release.of(tags[0])
        provider.rows = listOf(provider.rows.first().copy(path = "/Music/New/a.wav"), provider.rows.last())
        engine.performScan()
        assertEquals(a.id, match(QueueFilters(albums = listOf(release))).songs.single().id)
        assertEquals(1, match(filter).unavailable)
        assertEquals(a.id, match(filter).songs.single().id)
        provider.rows += Row(8, "/Music/new.wav", "f", "dev:111", created = 2)
        engine.performScan()
        assertEquals(a.id, match(filter).songs.single().id)
        assertEquals(1, match(filter).unavailable)
    }

    @Test fun refreshKeepsLongerSnapshotAfterDeletion() = resurrection(waiting = false)
    @Test fun waitingSaveAfterDeletion() = resurrection(waiting = true)
    @Test fun refreshWithDocumentAfterDeletion() = resurrection(waiting = false, managed = true)
    @Test fun waitingSaveWithDocumentAfterDeletion() = resurrection(waiting = true, managed = true)

    private fun resurrection(waiting: Boolean, managed: Boolean = false) = fixture { db, settings, engine ->
        val song = engine.performScan().single()
        val dao = db.playlistDao()
        val store = PlaylistStore(db)
        store.create(Playlist("p", "Example", listOf(song)))
        val snapshot = store.read("p").single()
        val sync = PlaylistSync(db, CurrentAsset(context, db, provider))
        val doc = Document()
        if (managed) assertTrue(sync.sync(doc, "p", true))
        coroutineScope {
            val lock = kotlinx.coroutines.sync.Mutex(locked = true)
            val save = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                lock.lock()
                try {
                    if (waiting) {
                        assertTrue(runCatching {
                            store.replace("p", snapshot.revision, snapshot.songs.map { it.id })
                        }.isFailure)
                    } else {
                        val current = store.read("p").single()
                        assertTrue(current.songs.isEmpty())
                        assertTrue(current.revision > snapshot.revision)
                    }
                } finally {
                    lock.unlock()
                }
            }
            provider.rows = emptyList()
            assertTrue(db.retireDeletedAsset(settings, song.id, song.uri.toString(), 1))
            assertTrue(dao.members("p").isEmpty())
            lock.unlock()
            save.await()
        }
        repeat(2) {
            assertTrue(engine.performScan().isEmpty())
            if (managed) {
                assertTrue(sync.sync(doc, "p", false))
                assertEquals("#EXTM3U\n", String(doc.bytes))
            }
        }
        assertTrue("Deleted membership returned", dao.members("p").isEmpty())
        val reopened = RhythmDatabase.openLibrary(context)
        try {
            assertTrue(PlaylistStore(reopened).read("p").single().songs.isEmpty())
            assertTrue(reopened.playlistDao().members("p").isEmpty())
        } finally { reopened.close() }
    }

    private val decodedCopy = DecodedAudio("audio/raw", 8000, 1, 96000, 128000, true, "fp",
            "pcm", "12", "8", List(12) { DecodedAudio.Region(800, 0, 1100, 100) }, 16, false, false)

    @Test fun refreshAfterPreferredBindingTransferNeverResurrectsEitherCopy() = fixture { db, settings, engine ->
        provider.rows += Row(8, "/Music/b.wav", "b", "dev:13", 1600000001)
        val (a, b) = engine.performScan().sortedBy { it.path }
        val dao = db.recordingDao()
        val review = DuplicateReview(context, db, settings, java.time.ZoneId.of("UTC"), provider)
        val group = DuplicateFinder.index(listOf(a.id, b.id).map { id ->
            val row = checkNotNull(dao.recording(id))
            DuplicateFinder.Copy(row.song.toSong(), row.revision, dao.binding(id), audio = decodedCopy)
        }).single()
        review.approve(review.preview(group), b.id, emptyMap(), true)
        val preferred = checkNotNull(dao.lastBinding(b.id))
        val before = checkNotNull(dao.recording(a.id))
        val switched = before.song.copy(uri = b.uri.toString(), path = b.path)
        db.withTransaction {
            val now = System.currentTimeMillis()
            dao.close(a.id, now)
            dao.bind(listOf(preferred.copy(recordingId = a.id, version = 2, validFrom = now,
                validUntil = null, active = true)))
            dao.update(listOf(before.copy(song = switched, revision = before.revision + 1)))
            db.songDao().upsertAll(listOf(switched))
        }
        repeat(2) {
            assertEquals(listOf(a.id to b.uri), engine.performScan().map { it.id to it.uri })
        }
    }

    @Test fun donorCreditsFollowTheIncumbentWithoutChangingTimeOrDates() = fixture { db, settings, engine ->
        provider.rows += Row(8, "/Music/b.wav", "b", "dev:13", 1600000001)
        val (a, b) = engine.performScan().sortedBy { it.path }
        val zone = java.time.ZoneId.of("UTC")
        val repo = PlaybackStatsRepository(StatsStore(context, db, zone))
        repo.activate()
        val meter = ListeningMeter(snapshotSourceId(context), zone)
        val base = System.currentTimeMillis() - 86400000
        val plays = (0 until 40).flatMap { index ->
            val time = base + index * 181000L
            meter.sample(1, ListeningItem("slot-$index", "local", b.id, 1), true, time, time) +
                meter.sample(1, null, false, time + 180000, time + 180000)
        }
        db.listeningDao().commit(plays)
        val history = repo.history(b.id)
        suspend fun verify(genre: String, id: String) {
            val result = repo.loadSummary(StatsTimeRange.ALL_TIME)
            assertEquals(40L, result.totalPlayCount)
            assertEquals(7200000L, result.totalDurationMs)
            assertEquals(genre, result.topGenres.single().genre)
            assertEquals(40L, result.topGenres.single().playCount)
            assertEquals(7200000L, result.topGenres.single().totalDurationMs)
            assertEquals(history.map { it.token to it.start }, repo.history(id).map { it.token to it.start })
        }
        verify("Unknown Genre", b.id)
        val dao = db.recordingDao()
        assertTrue(db.editCatalog(settings, dao.revision(), listOf(a.toEntity().copy(genre = "Hip-Hop",
            artist = "Artist B", title = "Correction", album = "Release", albumArtist = "Group", year = 2020))))
        val review = DuplicateReview(context, db, settings, zone, provider)
        repeat(2) {
            val group = DuplicateFinder.index(listOf(a.id, b.id).map { id ->
                val row = checkNotNull(dao.recording(id))
                DuplicateFinder.Copy(row.song.toSong(), row.revision, dao.binding(id), audio = decodedCopy)
            }).single()
            val op = review.approve(review.preview(group), a.id, emptyMap(), true)
            verify("Hip-Hop", a.id)
            val result = repo.loadSummary(StatsTimeRange.ALL_TIME)
            assertEquals("Correction", result.topSongs.single().title)
            assertEquals("Artist B", result.topArtists.single().artist)
            assertEquals("Release", result.topAlbums.single().album)
            assertEquals("Group", result.topAlbumArtists.single().artist)
            assertEquals(7200000L, result.releaseYears[2020])
            review.undo(op)
            verify("Unknown Genre", b.id)
        }
    }

    @Test fun ambiguousBalanceNeverConsumesHistory() = fixture { db, settings, engine ->
        provider.rows += Row(8, "/Music/b.wav", "b", "dev:13", 1600000001)
        val (a, b) = engine.performScan().sortedBy { it.path }
        val store = PlaylistStore(db)
        store.create(Playlist("p", "Both", listOf(a, b)))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("INSERT INTO song_engagements VALUES(?,40,7200000,1,0)", arrayOf(a.id))
        val before = db.listeningStatsDao().getAllEngagements()
        val review = DuplicateReview(context, db, settings, java.time.ZoneId.of("UTC"), provider)
        val group = DuplicateFinder.index(listOf(a.id, b.id).map { id ->
            val row = checkNotNull(db.recordingDao().recording(id))
            DuplicateFinder.Copy(row.song.toSong(), row.revision, db.recordingDao().binding(id), audio = decodedCopy)
        }).single()
        val preview = review.preview(group)
        assertTrue(preview.impact.conflict != null)
        assertTrue(runCatching { review.approve(preview, a.id, mapOf("p" to a.id), true) }.isFailure)
        assertEquals(before, db.listeningStatsDao().getAllEngagements())
        assertEquals(listOf(a.id, b.id), db.playlistDao().getSongIdsForPlaylist("p"))
        assertTrue(review.applied().isEmpty())
    }

    @Test fun combineIndependentHistoriesAtIncumbentSlot() = combineHistories(false)

    @Test fun combineIndependentHistoriesAtDonorSlot() = combineHistories(true)

    private fun combineHistories(keepDonor: Boolean) = fixture { db, settings, engine ->
        provider.rows += listOf(
            Row(8, "/Music/b.wav", "b", "dev:13", 1600000001),
            Row(9, "/Music/c.wav", "c", "dev:14", 1600000002),
            Row(10, "/Music/remaster.wav", "d", "dev:15", 1600000003)
        )
        val (a, b, c, other) = engine.performScan().sortedBy { it.path }
        val keys = listOf(a.id, b.id, c.id)
        val original = db.recordingDao().recordings().associateBy { it.song.id }
        val zone = java.time.ZoneId.of("UTC")
        val stats = PlaybackStatsRepository(StatsStore(context, db, zone))
        stats.activate()
        val meter = ListeningMeter(snapshotSourceId(context), zone)
        val start = System.currentTimeMillis() - 3 * 86400000L
        var index = 0
        suspend fun play(id: String, times: Int) {
            val batch = (1..times).flatMap {
                val time = start + 6000L * index++
                val item = ListeningItem("slot-$index", "local", id, 1)
                meter.sample(1, item, true, time, time) + meter.sample(1, null, false, time + 5000, time + 5000)
            }
            db.listeningDao().commit(batch)
            assertTrue(db.listeningDao().commit(batch).isEmpty())
        }
        play(a.id, 100)
        play(b.id, 30)
        play(c.id, 19)
        val store = PlaylistStore(db)
        store.create(Playlist("p", "Both", listOf(a, other, b)))
        store.create(Playlist("q", "Donor only", listOf(other, c)))
        store.create(Playlist("1", "Liked"))
        val library = SavedLibrary(context, settings, db)
        library.favorites { it.add(b.id) }
        settings.setSongLyricsPreference(b.id, "embedded")
        val bookmark = AudioBookmarkEntity(9, b.id, b.title, 3100, "cue", 500)
        db.audioBookmarkDao().upsert(bookmark)
        val order = listOf(a.id, b.id, c.id, b.id, other.id)
        val queue = checkNotNull(SavedQueue.import(order, order.reversed(), 1, 42, "p", true, 2))
        val previous = checkNotNull(library.save(library.load(), queue, emptyList()))
        suspend fun candidates() = DuplicateFinder.index(keys.map { id ->
            val row = checkNotNull(db.recordingDao().recording(id))
            DuplicateFinder.Copy(row.song.toSong(), row.revision, db.recordingDao().binding(id), audio = decodedCopy)
        }).single()
        var clock = 10L
        val review = DuplicateReview(context, db, settings, zone, provider) { clock }
        val group = candidates()
        val choices = mapOf("p" to if (keepDonor) b.id else a.id)
        suspend fun reject(preview: MergePreview, slots: Map<String, String> = choices, accept: Boolean = true) {
            assertTrue(runCatching { review.approve(preview, a.id, slots, accept) }.isFailure)
            assertTrue(review.applied().isEmpty())
            assertEquals(listOf(a.id, other.id, b.id), db.playlistDao().getSongIdsForPlaylist("p"))
        }
        reject(review.preview(group).also { it.cancel() })
        reject(review.preview(group), emptyMap())
        reject(review.preview(group), mapOf("p" to c.id))
        reject(review.preview(group), accept = false)
        val expired = review.preview(group)
        clock = expired.expires
        reject(expired)
        val moved = review.preview(group)
        store.replace("p", store.revision("p"), listOf(other.id, b.id, a.id))
        store.replace("p", store.revision("p"), listOf(a.id, other.id, b.id))
        reject(moved)
        val stale = review.preview(group)
        play(c.id, 1)
        reject(stale)
        val fileChanged = review.preview(group)
        val rows = provider.rows
        provider.rows = rows.map { if (it.id == 8L) it.copy(digest = "e") else it }
        reject(fileChanged)
        provider.rows = rows
        val before = stats.loadSummary(StatsTimeRange.ALL_TIME)
        val dates = keys.flatMap { stats.history(it) }.associate { it.token to it.start }
        assertEquals(150L, before.totalPlayCount)
        val preview = review.preview(group)
        assertEquals(listOf(100L, 30L, 20L), preview.impact.counts.values.map { it.first })
        assertTrue(preview.impact.details.getValue(b.id).contains("3100"))
        val catalog = MusicRepository(context, db, settings)
        val initial = catalog.loadSongs()
        assertEquals(4, initial.size)
        val op = coroutineScope {
            val changes = catalog.catalogChanges.produceIn(this)
            try {
                assertTrue(changes.receive().second.isEmpty())
                val operation = review.approve(preview, a.id, choices, true)
                val merges = withTimeout(5000) { changes.receive().second }
                assertEquals(keys.toSet(), merges.map { it.subject }.toSet())
                assertEquals(setOf(a.id, other.id), catalog.loadSongs().map { it.id }.toSet())
                operation
            } finally { changes.cancel() }
        }
        assertTrue(runCatching { review.approve(preview, a.id, choices, true) }.isFailure)
        assertEquals(null, library.save(previous, queue, emptyList()))
        assertEquals(if (keepDonor) listOf(other.id, a.id) else listOf(a.id, other.id),
            db.playlistDao().getSongIdsForPlaylist("p"))
        assertEquals(listOf(other.id, a.id), db.playlistDao().getSongIdsForPlaylist("q"))
        assertEquals(listOf(a.id), library.favorites().toList())
        assertEquals(queue.copy(slots = queue.slots.map { if (it.id in keys) it.copy(id = a.id) else it }),
            SavedQueue.decode(checkNotNull(library.load().payload)))
        repeat(2) { assertEquals(setOf(a.id, other.id), engine.performScan().map { it.id }.toSet()) }
        suspend fun verify(reader: PlaybackStatsRepository) {
            val combined = reader.loadSummary(StatsTimeRange.ALL_TIME)
            assertEquals(before.totalDurationMs, combined.totalDurationMs)
            assertEquals(before.totalPlayCount, combined.totalPlayCount)
            assertEquals(150L, combined.topSongs.single().playCount)
            assertEquals(dates, reader.history(a.id).associate { it.token to it.start })
            assertTrue(reader.history(b.id).isEmpty())
        }
        verify(stats)
        for (id in keys) {
            val record = checkNotNull(db.recordingDao().recording(id))
            assertEquals(original.getValue(id).originalMs, record.originalMs)
            assertEquals(original.getValue(id).song, record.song)
        }
        assertEquals(listOf(bookmark), db.audioBookmarkDao().getBookmarksForSong(b.id))
        assertEquals("embedded", settings.getSongLyricsPreference(b.id))
        if (keepDonor) {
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
                    session.selected { scope, restored ->
                        verify(PlaybackStatsRepository(StatsStore(scope, restored, zone)))
                        assertEquals(db.workDao().merges(), restored.workDao().merges())
                        assertEquals(db.savedStateDao().parts(op), restored.savedStateDao().parts(op))
                        assertEquals(db.savedStateDao().checkpoint(), restored.savedStateDao().checkpoint())
                    }
                }
            } finally { blank.close() }
            val sql = db.openHelper.writableDatabase
            val part = db.savedStateDao().parts(op).first()
            sql.execSQL("UPDATE personal_links SET original='damaged' WHERE source=? AND ordinal=0", arrayOf(op))
            assertTrue(runCatching { review.undo(op) }.isFailure)
            assertTrue(runCatching {
                ForkArchive.publish(temp.root, "fixture") { SnapshotCapture(context, db).capture(it, null) { null } }
            }.isFailure)
            sql.execSQL("UPDATE personal_links SET original=? WHERE source=? AND ordinal=0", arrayOf(part, op))
        }
        play(b.id, 1)
        play(a.id, 1)
        assertEquals(152L, stats.getSongPlaybackStats(a.id)?.playCount)
        val reopened = RhythmDatabase.openLibrary(context)
        try {
            DuplicateReview(context, reopened, settings, zone, provider).undo(op)
        } finally { reopened.close() }
        assertEquals(initial.map { it.id }.toSet(), catalog.loadSongs().map { it.id }.toSet())
        assertEquals(listOf(101L, 31L, 20L), keys.map { stats.getSongPlaybackStats(it)?.playCount })
        assertEquals(queue, SavedQueue.decode(checkNotNull(library.load().payload)))
        assertEquals(listOf(a.id, other.id, b.id), db.playlistDao().getSongIdsForPlaylist("p"))
        assertEquals(listOf(other.id, c.id), db.playlistDao().getSongIdsForPlaylist("q"))
        assertEquals(listOf(b.id), library.favorites().toList())
        assertTrue(review.applied().isEmpty())
        val reapply = review.approve(review.preview(candidates()), a.id, choices, true)
        assertEquals(152L, stats.getSongPlaybackStats(a.id)?.playCount)
        store.remove("q", setOf(other.id))
        assertTrue(runCatching { review.undo(reapply) }.isFailure)
        assertEquals(listOf(a.id), db.playlistDao().getSongIdsForPlaylist("q"))
        assertEquals(152L, stats.getSongPlaybackStats(a.id)?.playCount)
    }

    @Test fun providerSuccessThenDeathCompactsAllListsAndPreservesHistory() = fixture { db, settings, engine ->
        provider.rows += listOf(Row(8, "/Music/b.wav", "b", "dev:13"), Row(9, "/Music/c.wav", "c", "dev:14"))
        val (a, b, c) = engine.performScan().sortedBy { it.path }
        val store = PlaylistStore(db)
        store.create(Playlist("p", "First", listOf(b, a, c)))
        store.create(Playlist("q", "Another", listOf(a, b)))
        store.create(Playlist("1", "Liked"))
        val saved = SavedLibrary(context, settings, db)
        saved.favorites { it.addAll(listOf(a.id, b.id)) }
        val ids = listOf(a.id, b.id, a.id, c.id)
        val queue = checkNotNull(SavedQueue.import(ids, ids.reversed(), 1, 427, "p", true, 1))
        val previous = checkNotNull(saved.save(saved.load(), queue, emptyList()))
        val sql = db.openHelper.writableDatabase
        sql.execSQL("INSERT INTO song_engagements VALUES(?,40,7200000,1,0)", arrayOf(a.id))
        val evidence = db.listeningStatsDao().getAllEngagements()
        val deletion = DeviceDeletion(context, db, settings, provider)
        val denied = deletion.begin(b)
        check(db.playlistState().advance(denied.operation, "intent", "consent") == 1)
        assertFalse(deletion.result(denied.operation, false))
        assertEquals(previous, saved.load())
        val row = deletion.begin(a)
        check(db.playlistState().advance(row.operation, "intent", "consent") == 1)
        provider.rows = provider.rows.drop(1)
        engine.performScan()
        assertEquals("missing", db.recordingDao().recording(a.id)?.status)
        deletion.effect(row.copy(stage = "consent"), 35) { error("second delete") }
        assertEquals(ids.take(2), db.playlistDao().getSongIdsForPlaylist("q"))
        val reopened = RhythmDatabase.openLibrary(context)
        try {
            val scan = MediaScanEngine(context, reopened, settings, provider)
            repeat(2) { scan.performScan() }
            assertEquals("committed", reopened.playlistState().operation(row.operation)?.stage)
            val lists = reopened.playlistDao()
            assertEquals(listOf(b.id, c.id), lists.getSongIdsForPlaylist("p"))
            assertEquals(listOf(0, 1), lists.members("p").map { it.orderIndex })
            assertEquals(listOf(b.id), lists.getSongIdsForPlaylist("q"))
            assertEquals(listOf(b.id), lists.getSongIdsForPlaylist("1"))
            assertEquals(evidence, reopened.listeningStatsDao().getAllEngagements())
            val archived = reopened.savedStateDao().links().filter { it.source == "removed/${row.operation}" }
            assertEquals(5, archived.size)
            assertTrue(archived.any { it.original.contains("favorite") })
            val remaining = SavedQueue.decode(checkNotNull(reopened.savedStateDao().checkpoint()?.payload))
            assertEquals(listOf(queue.slots[1], queue.slots[3]), remaining.slots)
            assertEquals(listOf(c.id, b.id), remaining.originalIds())
            assertEquals(427L, remaining.position)
            assertEquals(0, remaining.index)
        } finally { reopened.close() }
        assertEquals(null, saved.save(previous, queue, emptyList()))
        assertTrue(runCatching { store.add("q", listOf(a)) }.isFailure)
        assertFalse(deletion.finish(row.operation))
        provider.rows += Row(digest = "x", key = "dev:17")
        assertFalse(engine.performScan().any { it.id == a.id })
        val entries = listOf(chromahub.rhythm.app.util.PlaylistSerializer.ParsedTrackEntry(checkNotNull(a.path)))
        val sync = PlaylistSync(db, CurrentAsset(context, db, provider))
        assertTrue(runCatching { sync.resolve(entries, null) }.isFailure)
        assertEquals(listOf(b.id, c.id), db.playlistDao().getSongIdsForPlaylist("p"))
    }

    @Test fun legacyDeleteRetryZeroTrashAndReusedIdNeverRetireTheWrongSong() = fixture { db, settings, engine ->
        val song = engine.performScan().single()
        val store = PlaylistStore(db)
        store.create(Playlist("p", "First", listOf(song)))
        val deletion = DeviceDeletion(context, db, settings, provider)
        val row = deletion.begin(song)
        db.playlistState().advance(row.operation, "intent", "consent")
        var calls = 0
        deletion.effect(row.copy(stage = "consent"), 29) { calls++; 0 }
        assertEquals(1, calls)
        assertFalse(deletion.finish(row.operation))
        val reused = deletion.begin(song)
        db.playlistState().advance(reused.operation, "intent", "consent")
        provider.rows = listOf(Row(digest = "z"))
        assertTrue(runCatching {
            deletion.effect(reused.copy(stage = "consent"), 29) { calls++; 1 }
        }.isFailure)
        assertEquals(1, calls)
        provider.rows = listOf(Row())
        val direct = deletion.begin(song)
        deletion.effect(direct, 28) { calls++; 1 }
        assertEquals(2, calls)
        provider.fault = "trash"
        provider.rows = emptyList()
        assertFalse(deletion.finish(direct.operation))
        provider.fault = ""
        provider.rows = listOf(Row(27, "/Music/moved.wav"))
        assertFalse(deletion.finish(direct.operation))
        assertEquals(song.id, engine.performScan().single().id)
        assertFalse(deletion.finish(direct.operation))
        assertEquals(listOf(song.id), db.playlistDao().getSongIdsForPlaylist("p"))
        val last = deletion.begin(engine.performScan().single())
        db.playlistState().advance(last.operation, "intent", "consent")
        deletion.effect(last.copy(stage = "consent"), 29) { provider.rows = emptyList(); 1 }
        assertTrue(deletion.finish(last.operation))
        assertTrue(store.read("p").single().songs.isEmpty())
    }

    @Test fun unavailableSlotsSurviveReorderReviewAndRemount() = fixture { db, _, engine ->
        provider.rows += listOf(Row(8, "/Music/b.wav", "b", "dev:13"), Row(9, "/Music/c.wav", "c", "dev:14"))
        val (a, b, c) = engine.performScan().sortedBy { it.path }
        val store = PlaylistStore(db)
        store.create(Playlist("p", "First", listOf(a, b, c)))
        val original = provider.rows
        val stamps = provider.stamps
        provider.stamps = emptyList()
        assertTrue(runCatching { engine.performScan() }.isFailure)
        assertEquals(3, store.read("p", emptySet()).single().unavailableCount)
        provider.stamps = stamps
        provider.rows = original.filter { it.id != 8L }
        engine.performScan()
        assertTrue(store.read().single().reviewIds.isEmpty())
        engine.performScan()
        val before = store.read().single()
        val sync = PlaylistSync(db, CurrentAsset(context, db, provider))
        assertFalse(sync.canCreate("p"))
        assertEquals(listOf(b.id), before.reviewIds)
        assertEquals(listOf(a.id, c.id), before.songs.map { it.id })
        store.reorder(before, listOf(c.id, a.id))
        assertTrue(runCatching { store.reorder(before, listOf(a.id, c.id)) }.isFailure)
        assertEquals(listOf(c.id, b.id, a.id), db.playlistDao().getSongIdsForPlaylist("p"))
        provider.rows = original
        repeat(2) { engine.performScan() }
        val after = store.read().single()
        assertTrue(after.reviewIds.isEmpty())
        assertTrue(sync.canCreate("p"))
        assertEquals(listOf(c.id, b.id, a.id), after.songs.map { it.id })
    }

    @Test fun reviewedExternalLossRejectsTrashAndStaleConfirmation() = fixture { db, settings, engine ->
        val song = engine.performScan().single()
        val store = PlaylistStore(db)
        store.create(Playlist("p", "First", listOf(song)))
        store.create(Playlist("q", "Second", listOf(song)))
        val deletion = DeviceDeletion(context, db, settings, provider)
        provider.rows = emptyList()
        repeat(2) { engine.performScan() }
        val before = store.read("p").single()
        val selected = deletion.review(before).toSet()
        assertEquals(1, selected.size)
        provider.fault = "trash"
        assertTrue(runCatching { deletion.confirmMissing(before, selected) }.isFailure)
        provider.fault = ""
        provider.rows = listOf(Row())
        engine.performScan()
        assertTrue(runCatching { deletion.confirmMissing(before, selected) }.isFailure)
        provider.rows = emptyList()
        repeat(2) { engine.performScan() }
        val again = store.read("p").single()
        assertTrue(runCatching { deletion.confirmMissing(again, selected) }.isFailure)
        deletion.confirmMissing(again, deletion.review(again).toSet())
        repeat(2) { engine.performScan() }
        assertTrue(db.playlistDao().linksTo(song.id).isEmpty())
        assertEquals("deleted", db.recordingDao().recording(song.id)?.status)
    }

    private class Document : PlaylistDocument {
        override val uri = "content://example.invalid/managed"
        override val directory = "/Music"
        var allowed = true
        var corrupt = false
        var bytes = byteArrayOf()
        override fun granted() = allowed
        override fun read() = bytes
        override fun write(bytes: ByteArray) {
            check(allowed)
            this.bytes = if (corrupt) bytes.copyOf(4) else bytes
        }
    }

    @Test fun documentImportCannotCommitAcrossAReorder() = fixture { db, _, engine ->
        provider.rows += Row(8, "/Music/b.wav", "b", "dev:13")
        val (a, b) = engine.performScan().sortedBy { it.path }
        val store = PlaylistStore(db)
        store.create(Playlist("p", "First", listOf(a, b)))
        val sync = PlaylistSync(db, CurrentAsset(context, db, provider))
        val doc = Document()
        assertTrue(sync.sync(doc, "p", true))
        val remote = "#EXTM3U\nAa.wav\n".toByteArray()
        doc.bytes = remote
        val before = store.read("p").single()
        provider.onRead = {
            provider.onRead = {}
            store.reorder(before, listOf(b.id, a.id))
        }
        assertTrue(runCatching { sync.sync(doc, "p", false) }.isFailure)
        assertFalse(sync.sync(doc, "p", false))
        assertEquals(listOf(b.id, a.id), db.playlistDao().getSongIdsForPlaylist("p"))
        assertTrue(doc.bytes.contentEquals(remote))
    }

    @Test fun sameTimeDocumentChangesStaleImportsAndReadbackAreFenced() = fixture { db, settings, engine ->
        provider.rows += Row(8, "/Music/b.wav", "b", "dev:13")
        val (a, b) = engine.performScan().sortedBy { it.path }
        val stream = a.copy(id = "remote::7", uri = Uri.parse("https://example.invalid/r"), path = null)
        val store = PlaylistStore(db)
        store.create(Playlist("p", "First", listOf(a, b, stream)))
        val sync = PlaylistSync(db, CurrentAsset(context, db, provider))
        val doc = Document()
        assertFalse(sync.sync(doc, "p", false))
        assertTrue(sync.sync(doc, "p", true))
        val key = "m3u/" + PlaylistSync.digest(doc.uri.toByteArray()) + "/"
        val original = doc.bytes
        doc.bytes = "\uFEFF#EXTM3U\r\n#KEEP:آبی\r\n./b.wav\r\nAa.wav\r\nhttps://example.invalid/r\r\n"
            .toByteArray(Charsets.UTF_16LE)
        assertTrue(sync.sync(doc, "p", false))
        assertEquals(listOf(b.id, a.id, stream.id), db.playlistDao().getSongIdsForPlaylist("p"))
        val before = doc.bytes
        val deletion = DeviceDeletion(context, db, settings, provider)
        val row = deletion.begin(a)
        deletion.effect(row, 26) { provider.rows = provider.rows.drop(1); 1 }
        assertTrue(deletion.finish(row.operation))
        doc.bytes = original
        assertFalse(sync.sync(doc, "p", false))
        assertTrue(doc.bytes.contentEquals(original))
        doc.bytes = before
        assertTrue(sync.sync(doc, "p", false))
        val clean = doc.bytes
        assertEquals(String(before, Charsets.UTF_16LE).replace("Aa.wav\r\n", ""), String(clean, Charsets.UTF_16LE))
        doc.bytes = before
        assertFalse(sync.sync(doc, "p", false))
        doc.bytes = clean
        repeat(2) {
            engine.performScan()
            assertTrue(sync.sync(doc, "p", false))
        }
        val reopened = RhythmDatabase.openLibrary(context)
        try {
            assertEquals(listOf(b.id, stream.id), reopened.playlistDao().getSongIdsForPlaylist("p"))
            assertEquals(PlaylistSync.digest(clean), reopened.playlistState().document(doc.uri)?.digest)
            assertTrue(reopened.savedStateDao().parts(key + PlaylistSync.digest(before)).isNotEmpty())
        } finally { reopened.close() }
        store.remove("p", setOf(stream.id))
        doc.allowed = false
        assertTrue(runCatching { sync.sync(doc, "p", false) }.isFailure)
        assertTrue(doc.bytes.contentEquals(clean))
        doc.allowed = true
        doc.corrupt = true
        assertTrue(runCatching { sync.sync(doc, "p", false) }.isFailure)
        assertEquals(PlaylistSync.digest(clean), db.playlistState().document(doc.uri)?.digest)
        assertEquals("writing", db.playlistState().document(doc.uri)?.state)
        assertFalse(sync.sync(doc, "p", false))
        assertTrue(db.savedStateDao().parts(key + PlaylistSync.digest(clean)).isNotEmpty())
    }

    @Test
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun liveQueueRemovesRepeatedOccurrencesAndKeepsThePlayhead() = fixture { db, settings, engine ->
        provider.rows += listOf(Row(8, "/Music/b.wav", "b", "dev:13"), Row(9, "/Music/c.wav", "c", "dev:14"))
        val (a, b, c) = engine.performScan().sortedBy { it.path }
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            val player = androidx.media3.exoplayer.ExoPlayer.Builder(app).build()
            val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Main)
            val recorder = chromahub.rhythm.app.infrastructure.service.player.ListeningRecorder(
                db, scope, "test", java.time.ZoneId.of("UTC")) { check(it) }
            val service = chromahub.rhythm.app.infrastructure.service.player.ServiceQueue(
                context, scope, { player }, db, settings, recorder) {}
            try {
                val queue = db.resolveQueue(listOf(a, b, a, c).map { it.queueItem() })
                recorder.attach(player)
                player.setMediaItems(queue, 1, 1245)
                service.observe()
                assertTrue(db.editCatalog(settings, db.recordingDao().revision(),
                    listOf(b.copy(title = "پیوند").toEntity())))
                withTimeout(5000) {
                    while (player.currentMediaItem?.mediaMetadata?.title != "پیوند") kotlinx.coroutines.delay(10)
                }
                assertTrue(db.retireDeletedAsset(settings, a.id, a.uri.toString(), 1))
                withTimeout(5000) { while (player.mediaItemCount != 2) kotlinx.coroutines.delay(10) }
                assertEquals(queue[1].occurrence, player.currentMediaItem?.occurrence)
                assertEquals(1245L, player.currentPosition)
                assertTrue(db.retireDeletedAsset(settings, b.id, b.uri.toString(), 1))
                withTimeout(5000) { while (player.mediaItemCount != 1) kotlinx.coroutines.delay(10) }
                assertEquals(queue[3].occurrence, player.currentMediaItem?.occurrence)
                assertEquals(0L, player.currentPosition)
                assertTrue(db.retireDeletedAsset(settings, c.id, c.uri.toString(), 1))
                withTimeout(5000) { while (player.mediaItemCount != 0) kotlinx.coroutines.delay(10) }
            } finally {
                recorder.release()
                player.release()
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            }
        }
    }

    @Test fun persianCollisionSurvivesRetagPartialScanReopenAndReplay() = fixture { db, settings, engine ->
        val pairs = listOf("باران" to "آبی", "بهارم" to "سبز")
        val name = pairs.map { (artist, title) ->
            "${artist}_${title}.json".replace(Regex("[^a-zA-Z0-9._-]"), "_")
        }.distinct().single()
        val legacy = context.filesDir.resolve("lyrics/$name")
        check(legacy.parentFile!!.mkdir())
        val original = """{"plainLyrics":"ambiguous"}""".toByteArray()
        legacy.writeBytes(original)
        provider.rows += Row(8, "/Music/BB.wav", "b", "dev:13")
        provider.fault = "partial"
        assertTrue(runCatching { engine.performScan() }.isFailure)
        val review = legacy.parentFile!!.resolve("review-v1").listFiles()!!.single()
        assertTrue(review.readBytes().contentEquals(original))
        provider.fault = ""
        val ids = engine.performScan().map { it.id }
        val records = db.recordingDao().recordings()
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(), records.mapIndexed { i, record ->
            record.song.copy(artist = pairs[i].first, title = pairs[i].second)
        }))
        val repos = List(2) { MusicRepository(context, db, settings) }
        ids.forEach { assertTrue(repos.first().fetchLyrics("", "", it)!!.isErrorMessage()) }
        coroutineScope {
            ids.mapIndexed { i, id -> async(Dispatchers.IO) {
                val text = pairs[i].first + "‌" + pairs[i].second
                repos[i].saveLyrics(id, text, LyricsData(text, "[00:01.00]$text"), 175 - i * 400)
                repos[i].clearLyricsCacheForSong(id)
                repos[i].clearLyricsCache()
            } }.awaitAll()
        }
        check(settings.setSongLyricsPreference(ids.first(), "embedded"))
        check(settings.setSongCustomLrcFile(ids.last(), "انتخاب.lrc"))
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(), records.map {
            it.song.copy(artist = "New", title = "Identical")
        }))
        provider.fault = "partial"
        assertTrue(runCatching { engine.performScan() }.isFailure)
        provider.fault = ""
        repeat(2) { engine.performScan() }
        assertTrue(legacy.readBytes().contentEquals(original))
        assertEquals(1, review.parentFile!!.listFiles()!!.size)
        suspend fun verify(scope: android.content.Context, library: RhythmDatabase) {
            val choices = AppSettings(scope, setup = true)
            assertEquals("embedded", choices.getSongLyricsPreference(ids.first()))
            assertEquals("انتخاب.lrc", choices.getSongCustomLrcFile(ids.last()))
            val repo = MusicRepository(scope, library, choices)
            ids.forEachIndexed { i, id ->
                val result = checkNotNull(repo.fetchLyrics("New", "Identical", id, forceRefresh = true))
                assertEquals(pairs[i].first + "‌" + pairs[i].second, result.plainLyrics)
                assertEquals(175 - i * 400, result.editOffsetMs)
                assertEquals("[00:01.00]${result.plainLyrics}", result.syncedLyrics)
                assertEquals(1L, library.workDao().lyricRevision(id))
            }
            assertTrue(scope.filesDir.resolve("lyrics/$name").readBytes().contentEquals(original))
        }
        withDatabase(context) { verify(context, it) }
        val saved = SavedLibrary(context, settings, db)
        val filters = QueueFilters(setOf("new"), albums = listOf(Release.of(records.first().song.toSong())))
        val filtered = checkNotNull(SavedQueue.import(ids, ids.reversed(), 1, 343, null, true, 2)).copy(filters = filters)
        checkNotNull(saved.save(saved.load(), filtered, emptyList()))
        val work = enqueue(db, "interrupted", ids, consent = true)
        val journal = RecordingJournal(db, snapshotSourceId(context))
        check(journal.approve(work, "synthetic"))
        check(runCatching { journal.execute(work.id, { null }, { error("pause") }) }.isFailure)
        val archive = ForkArchive.publish(temp.root, "fixture") { SnapshotCapture(context, db).capture(it, null) { null } }
        val target = object : ContextWrapper(context) {
            override fun getApplicationContext() = this
            override fun getFilesDir() = temp.root.resolve("other-files").apply { mkdirs() }
            override fun getDatabasePath(name: String) = temp.root.resolve("other-$name")
            override fun getNoBackupFilesDir() = temp.root.resolve("other").apply { mkdirs() }
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences("other-$name", mode)
        }
        check(RestoreSession.directory(target).mkdir())
        withDatabase(target) { blank ->
            RestoreSession(target, blank).use { session ->
                repeat(2) { archive.file.inputStream().use { session.restore(it, "fixture") } }
                session.selected { scope, restored ->
                    verify(scope, restored)
                    for (id in ids) {
                        val expected = db.lookups().rows(id).map { it.copy(state = "held") }
                        assertEquals(4, expected.size)
                        assertEquals(expected.toSet(), restored.lookups().rows(id).toSet())
                    }
                    assertEquals(filtered, SavedQueue.decode(checkNotNull(restored.savedStateDao().checkpoint()?.payload)))
                    val held = checkNotNull(restored.workDao().work(work.id))
                    assertEquals("held", held.state)
                    assertEquals(null, held.consent)
                    assertTrue(restored.workDao().children(work.id).all { it.state == "held" })
                    assertTrue(restored.workDao().subjects(work.id).all { it.reserved == null })
                    assertFalse(RecordingJournal(restored, work.installation).execute(work.id,
                        { error("untrusted") }, { error("untrusted") }))
                }
            }
        }
    }

    private suspend fun withDatabase(scope: android.content.Context, block: suspend (RhythmDatabase) -> Unit) {
        val handle = RhythmDatabase.openLibrary(scope)
        try { block(handle) } finally { handle.close() }
    }

    private suspend fun enqueue(db: RhythmDatabase, id: String, ids: List<String>, consent: Boolean): RecordingWork {
        val source = snapshotSourceId(context)
        val work = RecordingWork(id, "fixture", source, "generation", if (consent) "consent" else "queued")
        val subjects = ids.map { key ->
            val row = db.recordingDao().active(listOf(key)).single()
            WorkSubject(id, key, row.revision, row.metadataRevision, db.recordingDao().binding(key)!!.version)
        }
        RecordingJournal(db, source).enqueue(work, subjects, listOf("first", "last").map { WorkEffect(id, it, it) })
        return work
    }

    @Test fun reviewCopySurvivesDeathBeforeReceiptAndChangedInput() = fixture { db, _, engine ->
        val root = context.filesDir.resolve("lyrics").apply { mkdirs() }
        val source = root.resolve("legacy.json")
        val bytes = byteArrayOf(0, 1, -1, -2)
        source.writeBytes(bytes)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("""CREATE TRIGGER interrupt BEFORE UPDATE ON personal_effects
            WHEN NEW.state='verified' BEGIN SELECT RAISE(ABORT,'interrupt'); END""")
        check(runCatching { engine.performScan() }.isFailure)
        val copy = root.resolve("review-v1").listFiles()!!.single()
        assertTrue(copy.readBytes().contentEquals(bytes))
        val pending = db.workDao().pending(snapshotSourceId(context), "review").single()
        assertEquals("intent", db.workDao().children(pending.id).single().state)
        sql.execSQL("DROP TRIGGER interrupt")
        source.writeText("second")
        engine.performScan()
        assertEquals(2, copy.parentFile!!.listFiles()!!.size)
        val receipt = db.workDao().children(pending.id).single()
        assertEquals("verified", receipt.state)
        assertEquals(1, receipt.attempts)
        assertTrue(copy.readBytes().contentEquals(bytes))
        assertTrue(db.workDao().subjects(pending.id).all { it.reserved == null })
    }

    @Test fun twoDrainersAndTwoRepositoriesSerializeOneRecording() = fixture { db, settings, engine ->
        val id = engine.performScan().single().id
        val source = snapshotSourceId(context)
        val work = RecordingWork("inventory-retry", "inventory", source, "fixture")
        val observation = WorkEffect(work.id, "audio", "a".repeat(64))
        repeat(2) {
            RecordingJournal(db, source).enqueue(work, listOf(WorkSubject(work.id, id, 1, 1, 1)), listOf(observation))
        }
        val reads = java.util.concurrent.atomic.AtomicInteger()
        provider.onRead = { reads.incrementAndGet(); kotlinx.coroutines.delay(50) }
        withDatabase(context) { other ->
            withTimeout(10000) {
                val consumers = listOf(db, other).map { async(Dispatchers.IO) {
                    RecordingWorker.drain(context, it, provider)
                } }
                val writers = listOf(db, other).mapIndexed { i, handle -> async(Dispatchers.IO) {
                    val repository = MusicRepository(context, handle, settings)
                    val text = "متن $i".repeat(10000)
                    repository.saveLyrics(id, text, LyricsData(text, null), i)
                } }
                consumers.awaitAll()
                assertEquals(setOf(0, 1), writers.awaitAll().map { it.editOffsetMs }.toSet())
            }
        }
        assertEquals(1, reads.get())
        assertEquals("verified", db.workDao().work(work.id)?.state)
        assertEquals(2L, db.workDao().lyricRevision(id))
        assertTrue(db.workDao().lyrics(id).size > 1)
        assertEquals(null, db.workDao().owner(id))
        for (revision in 1..2) {
            assertEquals("verified", db.workDao().work("edit/$id/$revision")?.state)
        }
    }

    @Test fun competingExecutorsObserveIntentAndRecoverEveryChild() = fixture { db, settings, engine ->
        provider.rows += Row(8, "/Music/BB.wav", "b", "dev:13")
        val ids = engine.performScan().map { it.id }
        val source = snapshotSourceId(context)
        val journal = RecordingJournal(db, source)
        val work = enqueue(db, "request", ids, true)
        assertFalse(journal.execute(work.id, { error("before consent") }, { error("before consent") }))
        assertTrue(journal.approve(work, "approved"))
        assertFalse(journal.approve(work, "again"))
        val writes = java.util.concurrent.atomic.AtomicInteger()
        fun file(child: WorkEffect) = temp.root.resolve(child.name)
        suspend fun run(handle: RhythmDatabase, fault: String = "") =
            RecordingJournal(handle, source).execute(work.id, observe = {
                check(!handle.inTransaction())
                file(it).takeIf { path -> path.exists() }?.readText()
            }, apply = {
                check(!handle.inTransaction() && it.state == "intent")
                if (fault == "before") error("before")
                writes.incrementAndGet()
                file(it).writeText(it.expected)
                if (fault == "after") error("after")
            })
        for (fault in listOf("before", "after")) {
            assertEquals(fault, runCatching { run(db, fault) }.exceptionOrNull()?.message)
            assertTrue(ids.all { db.workDao().owner(it) == work.id })
            val row = db.recordingDao().recordings().first()
            assertFalse(db.editCatalog(settings, db.recordingDao().revision(), listOf(row.song.copy(title = "race"))))
        }
        enqueue(db, "request", ids.reversed(), true)
        val second = enqueue(db, "reverse", ids.reversed(), false)
        withDatabase(context) { other ->
            withTimeout(10000) {
                val competitors = listOf(db, other).map { async(Dispatchers.IO) { run(it) } }
                val competing = async(Dispatchers.IO) {
                    journal.execute(second.id, { it.expected }, { error("already done") })
                }
                assertTrue(competitors.awaitAll().all { it })
                if (!competing.await()) assertTrue(journal.execute(second.id, { it.expected }, { error("duplicate") }))
            }
        }
        assertEquals(2, writes.get())
        assertTrue(db.workDao().children(work.id).all { it.state == "verified" && it.observed == it.expected })
        assertEquals(listOf(2, 1), db.workDao().children(work.id).map { it.attempts })
        assertTrue(ids.all { db.workDao().owner(it) == null })
        val pending = enqueue(db, "question", ids, true)
        val record = db.recordingDao().recordings().first()
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(), listOf(record.song.copy(title = "new"))))
        assertFalse(journal.approve(pending, "late"))
        assertEquals("stale", db.workDao().work(pending.id)?.state)
        val cancelled = enqueue(db, "cancel", ids, false)
        assertFalse(journal.execute(cancelled.id, { if (it.name == "first" && it.attempts > 0) it.expected else null },
            { journal.cancel(cancelled.id) }))
        assertEquals(listOf("verified", "cancelled"), db.workDao().children(cancelled.id).map { it.state })
        assertTrue(db.workDao().work(cancelled.id)!!.cancelled)
        assertTrue(ids.all { db.workDao().owner(it) == null })
    }

    @Test fun blankTagsStillLoadAdjacentAndEmbeddedPersian() = fixture { db, settings, _ ->
        val repo = MusicRepository(context, db, settings)
        val file = temp.root.resolve("blank.mp3")
        val text = "[00:01.00]آزمون یک\n[00:02.00]آزمون دو"
        val payload = byteArrayOf(3) + "fas".toByteArray() + byteArrayOf(0) + text.toByteArray()
        val frame = "USLT".toByteArray() + byteArrayOf(0, 0, 0, payload.size.toByte(), 0, 0) + payload
        file.writeBytes("ID3".toByteArray() + byteArrayOf(3, 0, 0, 0, 0, 0, frame.size.toByte()) + frame)
        val uri = Uri.fromFile(file)
        val embedded = repo.fetchLyrics("", "", "external_blank", uri, LyricsSourcePreference.EMBEDDED_FIRST)
        assertTrue(embedded?.syncedLyrics?.contains("آزمون") == true)
        temp.root.resolve("blank.lrc").writeText("[00:01.00]نمونه\n[00:02.00]تست")
        val local = repo.fetchLyrics("", "", "external_blank", uri, LyricsSourcePreference.LOCAL_FIRST)
        assertTrue(local?.syncedLyrics?.contains("نمونه") == true)
    }

    @Test fun artworkUsesRecordingKeyAndNeverBareRow() = fixture { _, settings, engine ->
        settings.setPreferSongArtwork(true)
        val song = engine.performScan().single()
        assertEquals(song.id, song.artworkUri?.lastPathSegment)
    }

    @Test fun disablingPersistenceAlsoDisablesOriginalQueueWrites() = fixture { _, settings, engine ->
        settings.setQueuePersistenceEnabled(false)
        val holder = chromahub.rhythm.app.features.local.presentation.viewmodel.QueueStateHolder()
        holder.saveOriginalQueueState(engine.performScan(), "source")
        assertTrue(settings.savedOriginalQueue.value.isEmpty())
        assertEquals(null, settings.savedOriginalQueueSource.value)
    }

    @Test fun staleAndCrossVolumePreviewsCannotRedirectOrMutate() = fixture { db, _, engine ->
        val assets = CurrentAsset(context, db, provider)
        val first = engine.performScan().single()
        assertEquals(first, assets.preview(first))
        assertEquals(null, assets.preview(first.copy(uri = Uri.parse("content://media/other/audio/media/7"))))
        assertEquals(null, assets.preview(first.copy(id = "7")))
        val stream = first.copy(id = "provider::7", uri = Uri.parse("streaming://server/7"))
        val queue = listOf(first.queueItem(), first.queueItem(), stream.queueItem())
        assertNotEquals(queue[0].occurrence, queue[1].occurrence)
        provider.rows = listOf(Row(digest = "b"))
        assertEquals(null, assets.preview(first))
        provider.rows = listOf(Row(id = 8))
        val moved = engine.performScan().single()
        assertEquals(null, assets.preview(first))
        assertEquals(moved.uri, assets.resolve(first.id)?.uri)
        val resolved = db.resolveQueue(queue)
        assertEquals(queue.map { it.occurrence }, resolved.map { it.occurrence })
        assertEquals(listOf(moved.uri, moved.uri, stream.uri), resolved.map { it.localConfiguration?.uri })
        provider.rows = listOf(Row(id = 8, digest = "b"))
        engine.performScan()
        assertTrue(runCatching { db.resolveQueue(resolved) }.isFailure)
        assertEquals(null, assets.resolve(first.id))
        assertEquals(null, assets.forUri(first.uri))
    }

    @Test fun rejectsUngrantableOrCrossVolumeTrees() {
        for (document in listOf("primary:Music", "home:Music", "primary:../Music", "missing:Music")) {
            val tree = android.provider.DocumentsContract.buildTreeDocumentUri(
                "com.android.externalstorage.documents", document)
            assertEquals(null, StoragePathUtils.getPathFromTreeUri(context, tree))
        }
        assertEquals(null, StoragePathUtils.getPathFromTreeUri(context,
            android.provider.DocumentsContract.buildTreeDocumentUri(
                "com.android.providers.downloads.documents", "raw:/storage/other/Music")))
    }

    @Test fun importAndWritersSurviveInterruptionStaleFilesAndReopen() = fixture { db, settings, engine ->
        val song = engine.performScan().single()
        val sql = db.openHelper.writableDatabase
        sql.execSQL("INSERT INTO playlists VALUES('1','Liked',1,2,NULL)")
        sql.execSQL("INSERT INTO playlist_songs VALUES('1','gone',9)")
        sql.execSQL("INSERT INTO audio_bookmarks VALUES (1,?,'Original',246,'Label',5)", arrayOf(song.id))
        sql.execSQL("INSERT INTO transition_rules VALUES ('p','PAIR',NULL,?,'gone','fade',3,'a','b',0,0,0,4)", arrayOf(song.id))
        settings.prefs.edit().putString("favorite_songs", """["gone","provider::7"]""")
            .putString("saved_queue", """["provider::7","gone","${song.id}","${song.id}"]""")
            .putString("saved_original_queue", """["${song.id}","provider::7","${song.id}","gone"]""")
            .putInt("saved_queue_index", 3).putLong("saved_playback_position", 233)
            .putString("saved_original_queue_source", "Original list").putInt("saved_repeat_mode", 2)
            .putBoolean("saved_shuffle_state", true)
            .putString("recently_played", """["7","gone"]""")
            .putString("blacklisted_songs", """["7"]""")
            .putString("time_based_preferences", """{"12":["7","gone","provider::7"]}""")
            .putString("mood_preferences", """{"morning":["gone","7"]}""")
            .putString("song_lyrics_preferences", """{"${song.id}":"lrc"}""").commit()
        context.getSharedPreferences("artwork_overrides", 0).edit().putBoolean("removed_${song.id}", true).commit()
        fun store() = SavedLibrary(context, AppSettings(context, setup = true), db)
        sql.execSQL("CREATE TRIGGER stop BEFORE INSERT ON personal_checkpoint BEGIN SELECT RAISE(ABORT,'full'); END")
        assertTrue(runCatching { store().load() }.isFailure)
        assertTrue(db.savedStateDao().links().isEmpty())
        assertEquals(9, db.playlistDao().members("1").single().orderIndex)
        sql.execSQL("DROP TRIGGER stop")
        val initial = store().load()
        val queue = SavedQueue.decode(checkNotNull(initial.payload))
        assertEquals(3, queue.index)
        assertEquals("Original list", queue.source)
        assertEquals(233L, queue.position)
        assertEquals(2, queue.repeat)
        assertTrue(queue.shuffle)
        val links = db.savedStateDao().links()
        assertTrue(links.any { it.source == "bookmark" && it.original.contains("Original") })
        assertTrue(links.any { it.source == "transition/to" && it.songId == "gone" })
        assertTrue(links.any { it.source == "artwork_overrides" && it.songId == song.id })
        assertTrue(links.any { it.source == "blacklisted_songs" && it.songId == "7" })
        assertTrue(links.any { it.source == "song_lyrics_preferences" && it.songId == song.id })
        assertEquals(listOf("7", "gone", "provider::7"), links.filter { it.source == "time_based_preferences/12" }.map { it.songId })
        assertEquals(listOf("gone", "7"), links.filter { it.source == "mood_preferences/morning" }.map { it.songId })
        val writers = List(3) { store() }
        coroutineScope {
            (0..20).map { i ->
                async(kotlinx.coroutines.Dispatchers.IO) {
                    writers[i % writers.size].favorites { ids ->
                        if (!ids.add(song.id)) ids.remove(song.id)
                        ids.add("other-$i")
                    }
                }
            }.awaitAll()
        }
        val ids = db.savedStateDao().favorites()
        assertEquals(24, ids.size)
        assertEquals(listOf("gone", "provider::7"), ids.take(2))
        assertTrue(song.id in ids)
        assertEquals(ids, db.playlistDao().getSongIdsForPlaylist("1"))
        val saved = checkNotNull(store().save(initial, queue.copy(position = 333), emptyList()))
        assertEquals(null, store().save(initial, queue, emptyList()))
        settings.prefs.edit().putString("saved_queue", """["stale"]""").putString("favorite_songs", "[]").commit()
        val reopened = RhythmDatabase.openLibrary(context)
        try {
            val fresh = SavedLibrary(context, AppSettings(context, setup = true), reopened)
            assertEquals(saved, fresh.load())
            assertEquals(333L, settings.prefs.getLong("saved_playback_position", -1))
            assertEquals(queue.slots.map { it.id }, AppSettings(context, setup = true).savedQueue.value)
            assertEquals(null, fresh.save(saved.copy(epoch = saved.epoch + 1), queue, emptyList()))
            assertEquals(ids, fresh.favorites().toList())
            assertEquals(links, reopened.savedStateDao().links())
        } finally { reopened.close() }
        settings.setQueuePersistenceEnabled(false)
        assertEquals(null, store().save(saved, queue, emptyList()))
        settings.setQueuePersistenceEnabled(true)
        assertEquals(null, store().load().payload)
        assertEquals(null, store().save(saved, queue, emptyList()))
        settings.setQueuePersistenceEnabled(false)
        assertEquals(null, store().load().payload)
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
        val saved = SavedLibrary(context, settings, db)
        saved.favorites { it.add(first.id) }
        val queue = SavedQueue.import(listOf(first.id, first.id), emptyList(), 1, 427, "source", false, 1)
        checkNotNull(saved.save(saved.load(), queue, emptyList()))
        val deletion = DeviceDeletion(context, db, settings, provider)
        assertTrue(runCatching { deletion.begin(moved) }.isFailure)
        val pending = deletion.begin(checkNotNull(CurrentAsset(context, db, provider).resolve(first.id)))
        val document = Document()
        assertTrue(PlaylistSync(db, CurrentAsset(context, db, provider)).sync(document, "p", true))
        val baseline = checkNotNull(db.playlistState().document(document.uri))
        db.playlistState().track(listOf(chromahub.rhythm.app.features.local.data.database.Missing("gone", 2)))
        db.playlistState().save(chromahub.rhythm.app.features.local.data.database.PlaylistVersion("p", 8))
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
                    assertEquals(pending.copy(stage = "held"), restored.playlistState().operation(pending.operation))
                    assertEquals(baseline.copy(state = "held"), restored.playlistState().document(document.uri))
                    assertEquals(db.playlistState().missing(), restored.playlistState().missing())
                    assertEquals(8L, restored.playlistState().revision("p"))
                    assertEquals(dao.recordings(), restored.recordingDao().recordings())
                    assertEquals(dao.history(), restored.recordingDao().history())
                    assertEquals(db.savedStateDao().links(), restored.savedStateDao().links())
                    assertEquals(listOf(first.id), restored.savedStateDao().favorites())
                    assertEquals(db.savedStateDao().checkpoint(), restored.savedStateDao().checkpoint())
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

    @Test fun fingerprintCacheRechecksBytesBeforeReuseAndAfterDecode() = fixture { db, _, engine ->
        val original = engine.performScan().single()
        val current = CurrentAsset(context, db, provider)
        val binding = db.recordingDao().binding(original.id)!!
        val fingerprint = AudioFingerprint("synthetic", 12000)
        suspend fun read() = LocalFingerprints.read(original, binding, current) { error("unexpected decode") }
        assertEquals(fingerprint, LocalFingerprints.read(original, binding, current) { fingerprint })
        assertEquals(fingerprint, read())
        provider.rows = listOf(Row(digest = "b"))
        assertEquals(null, read())
        val replacement = engine.performScan().single()
        assertEquals(original.uri, replacement.uri)
        val latest = db.recordingDao().binding(replacement.id)!!
        assertEquals(null, LocalFingerprints.read(replacement, latest, current) {
            provider.rows = listOf(Row(digest = "c"))
            fingerprint
        })
        provider.rows = listOf(Row(digest = "b"))
        val updated = AudioFingerprint("replacement", 13000)
        assertEquals(updated, LocalFingerprints.read(replacement, latest, current) { updated })
        assertEquals(null, read())
    }

    @Test fun verifiedTagOnlyUpdatePreservesIdentityPlaylistAndManualTitle() = fixture { db, settings, engine ->
        val original = engine.performScan().single()
        val manual = db.songDao().getSongById(original.id)!!.copy(title = "My choice")
        assertTrue(db.editCatalog(settings, db.recordingDao().revision(), listOf(manual),
            chromahub.rhythm.app.core.domain.scan.CatalogEdit.MANUAL))
        val store = PlaylistStore(db)
        store.create(Playlist("p", "Ordered", listOf(original)))
        provider.retags = mapOf(("a".repeat(64) + "b".repeat(64)).historyHash() to "tb")
        provider.rows = listOf(Row(digest = "b", key = "dev:77", album = "Restored"))
        repeat(2) {
            val current = engine.performScan().single()
            assertEquals(original.id, current.id)
            assertEquals("My choice", current.title)
            assertEquals("Restored", current.album)
            assertEquals(original.dateAdded, current.dateAdded)
            assertEquals(original.id, store.read("p").single().songs.single().id)
        }
        provider.retags = mapOf(("b".repeat(64) + "a".repeat(64)).historyHash() to "tb")
        provider.rows = listOf(Row())
        val restored = engine.performScan().single()
        assertEquals(original.id, restored.id)
        assertEquals("My choice", restored.title)
        assertEquals(original.album, restored.album)
        assertEquals(original.id, store.read("p").single().songs.single().id)
        provider.retags = mapOf(("a".repeat(64) + "c".repeat(64)).historyHash() to "b")
        provider.rows = listOf(Row(digest = "c", path = "/Music/another.wav"))
        assertNotEquals(original.id, engine.performScan().single().id)
    }

    @Test fun repeatedRefreshSkipsOnlyVerifiedUnchangedFiles() = fixture { db, _, engine ->
        var reads = 0
        provider.stamp = "dev:12/1"
        provider.onRead = { reads++ }
        val a = engine.performScan().single()
        reads = 0
        assertEquals(a.id, engine.performScan().single().id)
        assertEquals(0, reads)
        provider.rows = listOf(Row(digest = "b"))
        provider.stamp = "dev:12/2"
        val b = engine.performScan().single()
        assertNotEquals(a.id, b.id)
        assertTrue(reads > 0)
        reads = 0
        provider.stamp = null
        assertEquals(b.id, engine.performScan().single().id)
        assertTrue(reads > 0)
        assertEquals("b".repeat(64), db.recordingDao().binding(b.id)!!.asset.sha256)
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
        assertFalse(db.retireDeletedAsset(settings, first.id, old.uri, 1))
        assertFalse(db.retireDeletedAsset(settings, first.id, moved.uri.toString(), 1))
        assertTrue(db.retireDeletedAsset(settings, first.id, moved.uri.toString(), 2))
        assertFalse(db.retireDeletedAsset(settings, first.id, moved.uri.toString(), 2))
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
