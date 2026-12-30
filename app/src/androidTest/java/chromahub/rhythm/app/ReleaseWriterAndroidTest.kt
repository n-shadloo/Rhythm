package chromahub.rhythm.app

import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.core.domain.scan.Candidate
import chromahub.rhythm.app.core.domain.scan.MediaObservation
import chromahub.rhythm.app.core.domain.scan.ScanReport
import chromahub.rhythm.app.core.domain.scan.ScanScope
import chromahub.rhythm.app.core.domain.scan.VolumeStamp
import chromahub.rhythm.app.core.domain.scan.publishInventory
import chromahub.rhythm.app.core.domain.scan.retireDeletedAsset
import chromahub.rhythm.app.core.domain.scan.reviseCredits
import chromahub.rhythm.app.features.local.data.database.Credits
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.local.data.repository.PlaylistStore
import chromahub.rhythm.app.features.local.data.repository.SavedLibrary
import chromahub.rhythm.app.infrastructure.service.player.ListeningItem
import chromahub.rhythm.app.infrastructure.service.player.ListeningMeter
import chromahub.rhythm.app.infrastructure.service.player.QueueFilters
import chromahub.rhythm.app.infrastructure.service.player.QueueSlot
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.MediaScanMode
import chromahub.rhythm.app.shared.data.model.Playlist
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ReleaseWriterAndroidTest {
    // Interleave real transaction boundaries. Lane order is causal, with no wall-clock sleeps.
    private fun schedules(vararg lanes: String): List<String> {
        if (lanes.all { it.isEmpty() }) return listOf("")
        return lanes.indices.filter { lanes[it].isNotEmpty() }.flatMap { lane ->
            val next = lanes.copyOf().mapIndexed { i, steps -> if (i == lane) steps.drop(1) else steps }
            schedules(*next.toTypedArray()).map { lanes[lane].first() + it }
        }
    }

    @Test fun deletionFencesStaleQueuePlaylistAndFavoriteWriters() = runBlocking {
        writerFixture { db, library, settings ->
            val store = PlaylistStore(db)
            val cases = schedules("qs", "pr", "d", "f")
            assertEquals(180, cases.size)
            for ((i, steps) in cases.withIndex()) {
                val playhead = i % 2
                val id = "remove-$i-$playhead"
                val keep = "keep-$i-$playhead"
                val before = seed(db, id)
                val after = seed(db, keep)
                store.create(Playlist(id, "Before", listOf(before.song.toSong(), after.song.toSong())))
                library.favorites { it.clear(); it.addAll(listOf(id, keep)) }
                val slots = listOf(QueueSlot("gone", id), QueueSlot("kept", keep))
                val queue = SavedQueue(slots, listOf("gone", "kept"), listOf("kept", "gone"),
                    playhead, 217, "Fixture", true, 2, "listen", QueueFilters(favorites = true))
                assertNotNull(library.save(library.load(), queue, emptyList()))
                var loaded = library.load()
                var playlist = store.read(id).single()
                var renamed = false
                var deleted = false
                var position = 217L
                for (step in steps) when (step) {
                    'q' -> loaded = library.load()
                    's' -> {
                        val result = library.save(loaded, queue.copy(position = 931), emptyList())
                        assertEquals(steps, !deleted, result != null)
                        if (!deleted) position = 931
                    }
                    'p' -> playlist = store.read(id).single()
                    'r' -> {
                        val fresh = playlist.revision == store.revision(id)
                        val result = runCatching { store.update(playlist, "Renamed") }
                        assertEquals(steps, fresh, result.isSuccess)
                        renamed = fresh
                    }
                    'd' -> {
                        assertTrue(db.retireDeletedAsset(settings, id, before.song.uri, 1, id))
                        assertFalse(db.retireDeletedAsset(settings, id, before.song.uri, 1, id))
                        deleted = true
                    }
                    'f' -> assertEquals(if (deleted) setOf(keep) else setOf(id, keep), library.favorites { it.add(id) })
                }
                val restored = SavedQueue.decode(checkNotNull(library.load().payload))
                assertEquals(steps, queue.copy(slots = listOf(slots.last()), original = listOf("kept"),
                    traversal = listOf("kept"), index = 0, position = if (playhead == 0) 0 else position,
                    listenToken = if (playhead == 0) null else "listen"), restored)
                assertEquals(listOf(keep), db.playlistDao().getSongIdsForPlaylist(id))
                assertEquals(if (renamed) "Renamed" else "Before", store.read(id).single().name)
                assertEquals(listOf(keep), db.savedStateDao().favorites())
                assertEquals(before.originalMs, db.recordingDao().recording(id)?.originalMs)
            }
            println("180 queue, playlist, favorites and retirement schedules passed")
        }
    }

    @Test fun listeningReplayAndCreditEditsKeepExactMidnightFacts() = runBlocking {
        writerFixture { db, _, settings ->
            val midnight = 1735776000000L
            val dao = db.listeningDao()
            val cases = schedules("abc", "xy", "zr")
            assertEquals(210, cases.size)
            for ((i, steps) in cases.withIndex()) {
                val binding = i % 2 + 1L
                val id = "heard-$i-$binding"
                val record = seed(db, id)
                val meter = ListeningMeter("fixture", ZoneId.of("UTC"))
                val item = ListeningItem("slot", "local", id, binding, record.song.title, "Before", "Album")
                val start = meter.sample(1, item, true, 10, midnight - 3000)
                val playing = meter.sample(1, item, true, 5010, midnight + 2000)
                val stop = meter.sample(1, null, false, 6010, midnight + 3000)
                val token = start.single().listen.token
                val credits = Credits(record.song).copy(artist = "همکار Collaboration")
                for (step in steps) when (step) {
                    'a' -> dao.commit(start)
                    'b' -> dao.commit(playing)
                    'c' -> dao.commit(stop)
                    'x' -> assertTrue(db.reviseCredits(settings, id, 1, credits))
                    'y' -> assertFalse(db.reviseCredits(settings, id, 1, credits.copy(artist = "Stale")))
                    'z' -> dao.find(token)?.let { assertTrue(dao.commit(start).isEmpty()) }
                    'r' -> dao.find(token)?.let { prior ->
                        val prefix = (start + playing + stop).filter { it.listen.sequence <= prior.sequence }
                        assertTrue(dao.commit(prefix).isEmpty())
                        assertEquals(prior, dao.find(token))
                    }
                }
                assertTrue(dao.commit(start + playing + stop).isEmpty())
                val actual = checkNotNull(dao.find(token))
                assertEquals(listOf(id, "Before", "Album"), listOf(actual.mediaId, actual.artist, actual.album))
                assertEquals(midnight - 3000, actual.startedMs)
                assertEquals(midnight + 2000, actual.qualifiedMs)
                assertEquals("2025-01-02", actual.qualifiedDay)
                assertEquals(6000L, actual.durationMs)
                assertTrue(actual.ended)
                val facts = dao.deltas(token).filter { it.durationMs > 0 }
                assertEquals(listOf("2025-01-01", "2025-01-02", "2025-01-02"), facts.map { it.day })
                assertEquals(listOf(midnight - 3000, midnight, midnight + 2000), facts.map { it.startMs })
                assertEquals(listOf(3000L, 2000L, 1000L), facts.map { it.durationMs })
                assertEquals(listOf(binding, binding, binding), facts.map { it.binding })
                assertEquals(credits.artist, db.recordingDao().recording(id)?.song?.artist)
            }
            println("210 listening checkpoint, replay and credit revision schedules passed")
        }
    }

    @Test fun staleInventoryAndCompetingEditsKeepOneBindingAndOriginalDate() = runBlocking {
        writerFixture { db, _, settings ->
            val original = seed(db, "catalog")
            val id = original.song.id
            val dao = db.recordingDao()
            val binding = checkNotNull(dao.binding(id))
            val asset = binding.asset
            val report = ScanReport(
                ScanScope(MediaScanMode.BLACKLIST, emptyList(), emptySet(), emptyList(), emptySet(),
                    false, null, 0),
                listOf(VolumeStamp(asset.volume, asset.epoch, 1)),
                listOf(MediaObservation("media", asset.volume, asset.locator, asset.path, 40, 80,
                    asset.size, asset.modifiedMs, true)),
                true
            )
            val cases = schedules("sp", "ab", "cd", "v")
            assertEquals(630, cases.size)
            for ((i, steps) in cases.withIndex()) {
                val initial = checkNotNull(dao.recording(id))
                var title = initial.song.title
                var revision = initial.metadataRevision
                var firstEdit = revision
                var secondEdit = revision
                var scannedTitle = title
                var scan = emptyMap<String, chromahub.rhythm.app.features.local.data.database.entity.SongEntity>()
                for (step in steps) when (step) {
                    's' -> {
                        scan = db.songDao().storedSongs().associateBy { it.id }
                        scannedTitle = title
                    }
                    'p' -> {
                        val result = runCatching {
                            db.publishInventory(settings, scan, report, listOf(Candidate(original.song, asset)),
                                false, "qualification")
                        }
                        if (scannedTitle == title) assertEquals(title, result.getOrThrow().songs.single().title)
                        else assertEquals("Catalog changed during inventory", result.exceptionOrNull()?.message)
                    }
                    'a' -> firstEdit = revision
                    'b', 'd' -> {
                        val expected = if (step == 'b') firstEdit else secondEdit
                        val next = "Edition $i $step"
                        assertEquals(steps, expected == revision,
                            db.reviseCredits(settings, id, expected, Credits(original.song).copy(title = next)))
                        if (expected == revision) {
                            title = next
                            revision++
                        }
                    }
                    'c' -> secondEdit = revision
                    'v' -> assertEquals(binding, dao.binding(id))
                }
                val actual = checkNotNull(dao.recording(id))
                assertEquals(listOf(title, revision, 40L, 40L, "active"),
                    listOf(actual.song.title, actual.metadataRevision, actual.originalMs, actual.originalRaw, actual.status))
                assertEquals(binding, dao.binding(id))
            }
            println("630 inventory and competing metadata edit schedules passed")
        }
    }

    private suspend fun seed(db: RhythmDatabase, id: String): Recording {
        val uri = "content://fixture/$id"
        db.openHelper.writableDatabase.execSQL(
            """INSERT INTO songs (id,title,artist,album,albumId,duration,uri,trackNumber,year,dateAdded,dateModified,discNumber)
                VALUES (?,?,'Before','Album','album',12000,?,1,2025,40,80,1)""",
            arrayOf(id, id, uri)
        )
        val song = db.songDao().storedSongs().single { it.id == id }
        val record = Recording(song, 40, 40, "fixture", "active", 1, 1)
        db.recordingDao().insert(listOf(record))
        db.recordingDao().bind(listOf(AssetBinding(id, 1, AssetEvidence(
            "fixture", "media", "primary", "epoch", id, uri, null, 40, 80, 1024, 1, 1, id, "a".repeat(64)
        ), 100, null, true)))
        return record
    }

    private suspend fun writerFixture(block: suspend (RhythmDatabase, SavedLibrary, AppSettings) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        check(android.os.Build.VERSION.SDK_INT == 35)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val avd = android.os.ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("getprop ro.boot.qemu.avd_name")
        ).bufferedReader().use { it.readText().trim() }
        check(avd == "Rhythm_API_35")
        val root = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "writers").toFile()
        val context = object : android.content.ContextWrapper(app) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String) = root.resolve(name)
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences("${root.name}_$name", mode)
        }
        val settings = AppSettings(context, setup = true)
        settings.setQueuePersistenceEnabled(true)
        val db = RhythmDatabase.openLibrary(context)
        try {
            block(db, SavedLibrary(context, settings, db), settings)
        } finally {
            db.close()
            app.deleteSharedPreferences("${root.name}_rhythm_preferences")
            root.deleteRecursively()
        }
    }
}
