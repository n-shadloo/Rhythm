package chromahub.rhythm.app

import android.content.ContentValues
import android.content.ContextWrapper
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ActivityScenario
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.core.domain.backup.*
import chromahub.rhythm.app.core.domain.scan.*
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.data.database.entity.AudioBookmarkEntity
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.local.data.repository.*
import chromahub.rhythm.app.infrastructure.service.player.*
import chromahub.rhythm.app.network.Field
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.LyricsData
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.data.repository.StatsStore
import chromahub.rhythm.app.shared.data.repository.StatsTimeRange
import chromahub.rhythm.app.shared.data.repository.Window
import chromahub.rhythm.app.util.PlaylistSerializer
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.sin

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AudioUpgradeAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    @get:Rule val temp = TemporaryFolder(app.cacheDir)
    private val prefs = mutableSetOf<String>()
    private fun scope(name: String) = object : ContextWrapper(app) {
        override fun getApplicationContext() = this
        override fun getDatabasePath(db: String) = if (File(db).isAbsolute) File(db) else temp.root.resolve(name + db)
        override fun getFilesDir() = temp.root.resolve(name + "files").apply { mkdirs() }
        override fun getCacheDir() = temp.root.resolve(name + "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir() = temp.root.resolve(name + "private").apply { mkdirs() }
        override fun getSharedPreferences(key: String, mode: Int) =
            super.getSharedPreferences("${temp.root.name}_${name}_$key".also { prefs.add(it) }, mode)
    }
    private val folder = "RhythmUpgrade${System.nanoTime()}"
    private val zone = ZoneId.of("UTC")
    private val uris = mutableListOf<Uri>()
    private val tree = Uri.parse("content://fixture/folder")
    private lateinit var db: RhythmDatabase
    private lateinit var settings: AppSettings
    private lateinit var context: ContextWrapper
    private lateinit var a: Song
    private lateinit var b: Song
    private lateinit var choice: AudioChoice
    private lateinit var files: Target
    private val resolver get() = context.contentResolver
    private val document = object : PlaylistDocument {
        override val uri = "content://fixture/managed.m3u8"
        override val directory: String? = null
        var bytes = byteArrayOf()
        override fun granted() = true
        override fun read() = bytes
        override fun write(bytes: ByteArray) {
            this.bytes = bytes
        }
    }
    private inner class Target : UpgradeFiles(context, settings) {
        var requests = 0
        var accessible = true
        var space = Long.MAX_VALUE
        var wrong: AssetEvidence? = null
        override fun freeSpace() = space
        override fun request(asset: AssetEvidence): android.content.IntentSender {
            requests++
            return super.request(asset)
        }
        override fun open(asset: AssetEvidence, mode: String) = super.open(wrong ?: asset, mode)
        override fun document(uri: String) = document
        override fun sidecars(asset: AssetEvidence, tree: Uri, custom: String?, directory: File?): Map<String, String> {
            check(accessible && tree == this@AudioUpgradeAndroidTest.tree)
            val bytes = "[offset:217]".toByteArray()
            directory?.resolve("side-0")?.writeBytes(bytes)
            return mapOf("a.lrc" to PlaylistSync.digest(bytes))
        }
        override suspend fun restored(before: AssetEvidence, uri: Uri): AssetEvidence {
            uris.add(uri)
            return super.restored(before, uri)
        }
    }

    private fun wave(frequency: Int = 162): ByteArray {
        val size = 44100 * 12 * 4
        val data = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
        data.putShort(1).putShort(2).putInt(44100).putInt(176400).putShort(4).putShort(16)
        data.put("data".toByteArray()).putInt(size)
        repeat(size / 2) { i ->
            val t = i / 2.0 / 44100
            val band = (5000 * sin(2 * PI * (18000 * t + 90 * t * t))).toInt()
            data.putShort(((16000 * sin(2 * PI * (frequency * t + 45 * t * t))).toInt() + band).toShort())
        }
        return data.array()
    }

    private fun insert(name: String, bytes: ByteArray): Uri {
        val uri = checkNotNull(resolver.insert(MediaStore.Audio.Media.getContentUri("external_primary"), ContentValues().apply {
            put("_display_name", "$name.wav")
            put("mime_type", "audio/wav")
            put("relative_path", "Music/$folder/")
            put("is_pending", 1)
        }))
        uris.add(uri)
        resolver.openOutputStream(uri)!!.use { it.write(bytes) }
        check(resolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
        return uri
    }

    private fun upgrades(hook: suspend (String) -> Unit = {}) =
        AudioUpgrades(context, db, settings, files = files, checkpoint = hook)

    private fun fixture(importFirst: Boolean = false, block: suspend () -> Unit) = runBlocking {
        fun property(key: String) = ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand("getprop $key")).bufferedReader().use { it.readText().trim() }
        check(property("ro.boot.qemu") == "1" && property("ro.boot.qemu.avd_name") == "Rhythm_API_35")
        context = scope("test")
        db = RhythmDatabase.openLibrary(context)
        try {
            settings = AppSettings(context, setup = true)
            files = Target()
            val full = wave()
            if (importFirst) full[128] = 79
            val low = full.clone()
            for (i in 44 until low.size step 2) low[i] = (low[i].toInt() and 0xf0).toByte()
            val first = insert("a", low)
            settings.setMediaScanMode(chromahub.rhythm.app.shared.data.model.MediaScanMode.WHITELIST)
            settings.addFolderToWhitelist(android.os.Environment.getExternalStorageDirectory().resolve("Music/$folder").path)
            MediaScanEngine(context, db, settings).performScan()
            if (importFirst) {
                val target = importCopy("first")
                db.close()
                context = target
                db = target.database()
                settings = AppSettings(context, setup = true)
                files = Target()
            }
            val engine = MediaScanEngine(context, db, settings)
            val second = insert("b", full)
            val songs = engine.performScan()
            val ids = songs.filter { it.uri in listOf(first, second) }.map { it.id }.toSet()
            assertEquals(2, ids.size)
            for (id in ids) {
                val target = checkNotNull(db.reviewTarget(context, id))
                val edition = fixtureEdition.copy(duration = 12000)
                val review = target.review(edition, listOf(edition))
                check(db.decide(context, settings, target, review,
                    listOf(Field.TITLE, Field.ARTIST, Field.ALBUM, Field.GENRE).associateWith { Decision.ACCEPT }))
            }
            val group = DuplicateScan(context, db).scan(ids) {}.single()
            check(group.recommendedKeepId != null) { group.comparison.reason }
            choice = AudioChoice.arrival(group)
            a = group.songs.first()
            b = group.songs.last()
            assertEquals(first, a.uri)
            assertEquals(second, b.uri)
            PlaybackStatsRepository(StatsStore(context, db, zone)).activate()
            block()
        } finally {
            db.close()
            uris.distinct().forEach { resolver.delete(it, null, null) }
            prefs.forEach(app::deleteSharedPreferences)
        }
    }

    private suspend fun play(id: String, count: Int, base: Long, version: Long = 1) {
        val meter = ListeningMeter(snapshotSourceId(context), zone)
        db.listeningDao().commit((0 until count).flatMap { n ->
            val at = base + n * 181000L
            meter.sample(1, ListeningItem("slot-$n", "local", id, version), true, at, at) +
                meter.sample(1, null, false, at + 180000, at + 180000)
        })
    }

    private fun reopen() {
        db.close()
        db = (context as? RestoreGeneration)?.database() ?: RhythmDatabase.openLibrary(context)
    }

    private suspend fun importCopy(name: String, keepReviews: Set<String> = emptySet()): RestoreGeneration {
        val archive = ForkArchive.publish(temp.root, "fixture") {
            SnapshotCapture(context, db).capture(it, null) { null }
        }.file
        val destination = scope(name)
        RestoreSession.directory(destination).mkdirs()
        val original = RhythmDatabase.openLibrary(destination)
        return try {
            RestoreSession(destination, original).use { session ->
                repeat(2) { archive.inputStream().use { session.restore(it, "fixture") } }
                assertNull(installedRun(destination))
                val setup = InitialSetup(destination, original, session)
                val choices = keepReviews.mapTo(mutableSetOf()) { "review/$it" }
                var keep: String? = null
                var ready: SetupRun? = null
                while (ready == null) {
                    try {
                        ready = setup.start(false, keep)
                    } catch (blocked: SearchBlocked) {
                        assertNull(installedRun(destination))
                        keep = session.catalog.setup().jobs().single { it.outcome == "review" }.name
                        if (!blocked.candidate || !choices.remove(keep)) throw blocked
                    }
                }
                assertNotNull(ready.source)
                assertEquals(ready, installedRun(destination))
                RestoreGeneration(destination, RestoreSession.directory(destination).resolve(ready.id))
            }
        } finally { original.close() }
    }

    @Test fun integratedImportMidnightSwitchRetirementDeletionAndSecondRestore() = fixture(importFirst = true) {
        val midnight = java.time.LocalDate.now(zone).minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        play(a.id, 1, midnight - 90000, checkNotNull(db.recordingDao().binding(a.id)).version)
        val history = PlaybackStatsRepository(StatsStore(context, db, zone))
        val before = history.history(a.id).single()
        val midnightDay = java.time.Instant.ofEpochMilli(midnight).atZone(zone).toLocalDate()
        val priorDay = history.calendar(midnightDay.minusDays(1), midnightDay)
        val nextDay = history.calendar(midnightDay, midnightDay.plusDays(1))
        assertEquals(listOf(90000L, 90000L), listOf(priorDay.totalDurationMs, nextDay.totalDurationMs))
        assertEquals(listOf(1L, 0L), listOf(priorDay.totalPlayCount, nextDay.totalPlayCount))
        assertEquals("پیوند", a.title)
        val date = db.recordingDao().recording(a.id)?.originalMs
        assertNotNull(date)
        val lyrics = LyricsRepositoryDelegate(context, db)
        val privateText = "تمرین آزمایشی · Lab verse"
        lyrics.save(a.id, privateText, LyricsData(plainLyrics = privateText, syncedLyrics = "[00:00.50]$privateText"), 217)
        val bookmark = AudioBookmarkEntity(24, a.id, a.title, 327, "نشان · Cue", midnight)
        db.audioBookmarkDao().upsert(bookmark)
        val saved = SavedLibrary(context, settings, db)
        settings.setQueuePersistenceEnabled(true)
        saved.favorites { it.add(a.id) }
        val engine = MediaScanEngine(context, db, settings, upgradeFiles = files)
        val secondAlbumUri = insert("second-album", wave(211))
        val otherGenreUri = insert("other-genre", wave(257))
        val scanned = engine.performScan()
        suspend fun retag(uri: Uri, title: String, album: String, genre: String): Song {
            val id = scanned.single { it.uri == uri }.id
            val input = checkNotNull(db.reviewTarget(context, id))
            val edition = fixtureEdition.copy(title = title, album = album, genres = listOf(genre), duration = 12000)
            val accepted = listOf(Field.TITLE, Field.ARTIST, Field.ALBUM, Field.GENRE)
                .associateWith { Decision.ACCEPT }
            check(db.decide(context, settings, input, input.review(edition, listOf(edition)), accepted))
            return checkNotNull(db.songDao().getSongById(id)).toSong()
        }
        val secondAlbum = retag(secondAlbumUri, "Second · دوم", "Second collection", "Hip-Hop")
        val otherGenre = retag(otherGenreUri, "Outside", a.album, "Ambient")
        saved.favorites { it.add(otherGenre.id) }
        val artist = db.songArtistDao().getAllSongArtists(false).first { it.songId == a.id }.artistName
        val filters = QueueFilters(artists = setOf(artist.lowercase()), albums = listOf(Release.of(a), Release.of(secondAlbum)),
            genres = setOf("hip-hop"), favorites = true)
        assertEquals(a.id, db.queueCatalog(settings).match(filters).songs.single().id)
        val store = PlaylistStore(db)
        store.create(Playlist("p", "Before", listOf(secondAlbum, a, otherGenre)))
        val all = listOf(otherGenre.id, secondAlbum.id, b.id, a.id)
        val op = withContext(Dispatchers.Main) {
            val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
            val player = ExoPlayer.Builder(app).build()
            val recorder = ListeningRecorder(db, scope, snapshotSourceId(context), zone) { error("Writer failed") }
            lateinit var service: ServiceQueue
            service = ServiceQueue(context, scope, { player }, db, settings, recorder, drainPreloads = {
                // The switch holds ServiceQueue's writer lock while the capture is queued.
                assertTrue(player.isPlaying)
                assertEquals(a.id, player.currentMediaItem?.mediaId)
                player.seekTo(2077)
                service.capture()
            }) {}
            try {
                recorder.attach(player)
                player.volume = 0f
                player.pauseAtEndOfMediaItems = true
                fun playingOrder() = List(player.mediaItemCount) { player.getMediaItemAt(it).mediaId }
                assertTrue(service.generate(TemporaryQueue.Request(filters, all, false)))
                withTimeout(6000) { while (!player.isPlaying) delay(10) }
                val firstSlot = player.currentMediaItem?.occurrence
                assertNotNull(firstSlot)
                saved.favorites { it.add(secondAlbum.id) }
                ServiceQueue.refresh(db)
                assertEquals(listOf(a.id), playingOrder())
                assertTrue(service.generate(TemporaryQueue.Request(filters, all, null)))
                assertEquals(listOf(a.id, secondAlbum.id), playingOrder())
                assertEquals(firstSlot, player.currentMediaItem?.occurrence)
                lateinit var scan: Deferred<List<Song>>
                val operation = upgrades { step ->
                    if (step == "reserved") {
                        scan = async { engine.performScan() }
                        store.update(store.read("p").single(), name = "Edited")
                    }
                    if (step == "rescued") withContext(Dispatchers.Main) {
                        // Test the handoff while playing even if staging outlasts this short clip.
                        assertEquals(firstSlot, player.currentMediaItem?.occurrence)
                        player.seekTo(0)
                        player.play()
                        withTimeout(6000) { while (!player.isPlaying) delay(10) }
                    }
                }.activate(choice, tree)
                assertEquals(b.uri, player.currentMediaItem?.localConfiguration?.uri)
                player.pause()
                assertEquals(b.uri, scan.await().single { it.id == a.id }.uri)
                ServiceQueue.refresh(db)
                assertEquals(b.uri, player.currentMediaItem?.localConfiguration?.uri)
                assertEquals(listOf(a.id, secondAlbum.id), playingOrder())
                assertEquals(firstSlot, player.currentMediaItem?.occurrence)
                assertEquals(a.title, player.currentMediaItem?.mediaMetadata?.title)
                player.seekTo(2317)
                check(recorder.cutoff())
                service.capture()
                ServiceQueue.refresh(db)
                operation
            } finally {
                withContext(NonCancellable) {
                    try {
                        recorder.release()
                        ListeningRecorder.withCutoff(db) {}
                    } finally {
                        player.release()
                        scope.cancel()
                        TemporaryQueue.active.value = null
                    }
                }
            }
        }
        val switchedQueue = SavedQueue.decode(checkNotNull(saved.load().payload))
        assertEquals(filters, switchedQueue.filters)
        assertEquals(2317L, switchedQueue.position)
        assertEquals(listOf(a.id, secondAlbum.id), switchedQueue.originalIds())
        assertEquals(setOf(a.id, secondAlbum.id, otherGenre.id), saved.favorites())
        assertEquals(date, db.recordingDao().recording(a.id)?.originalMs)
        assertEquals(217, lyrics.read(a.id)?.editOffsetMs)
        assertEquals(listOf(bookmark), db.audioBookmarkDao().getBookmarksForSong(a.id))
        val expected = history.loadSummary(StatsTimeRange.ALL_TIME)
        assertTrue(expected.totalDurationMs > 180000)
        val reject = upgrades().request(op, a.id)
        upgrades().result(op, a.id, reject.attempt, false)
        val facts = history.history(a.id)
        assertTrue(facts.contains(before))
        reopen()
        upgrades().recover()
        assertEquals(1, files.requests)
        assertEquals("Edited", PlaylistStore(db).read("p").single().name)
        assertEquals(listOf(secondAlbum.id, a.id, otherGenre.id), db.playlistDao().getSongIdsForPlaylist("p"))
        assertEquals(switchedQueue, SavedQueue.decode(checkNotNull(SavedLibrary(context, settings, db).load().payload)))
        assertEquals(facts, PlaybackStatsRepository(StatsStore(context, db, zone)).history(a.id))
        val approval = upgrades().request(op, a.id)
        assertEquals(1, resolver.delete(a.uri, null, null))
        check(uris.remove(a.uri))
        upgrades().result(op, a.id, approval.attempt, true)
        val deletion = DeviceDeletion(context, db, settings)
        val survivor = checkNotNull(CurrentAsset(context, db).resolve(a.id))
        val intent = deletion.begin(survivor)
        checkNotNull(deletion.request(intent))
        assertEquals(1, resolver.delete(survivor.uri, null, null))
        check(uris.remove(survivor.uri))
        assertTrue(deletion.result(intent.operation, true))
        repeat(2) { MediaScanEngine(context, db, settings, upgradeFiles = files).performScan() }
        val remainingFavorites = listOf(otherGenre.id, secondAlbum.id)
        fun favoriteOrdinals(library: RhythmDatabase) = library.openHelper.readableDatabase.query(
            "SELECT ordinal FROM personal_favorites ORDER BY ordinal"
        ).use { rows -> buildList { while (rows.moveToNext()) add(rows.getInt(0)) } }
        assertEquals(remainingFavorites, db.savedStateDao().favorites())
        assertEquals(listOf(1, 2), favoriteOrdinals(db))
        importCopy("replayed", setOf(secondAlbum.id, otherGenre.id)).let { copy ->
            copy.read { library ->
                val stats = PlaybackStatsRepository(StatsStore(copy, library, zone))
                val actual = stats.loadSummary(StatsTimeRange.ALL_TIME)
                assertEquals(expected.totalDurationMs, actual.totalDurationMs)
                assertEquals(expected.totalPlayCount, actual.totalPlayCount)
                assertEquals(expected.daily, actual.daily)
                assertEquals(facts, stats.history(a.id))
                assertEquals(a.title, library.recordingDao().recording(a.id)?.song?.title)
                assertEquals(date, library.recordingDao().recording(a.id)?.originalMs)
                assertEquals("deleted", library.recordingDao().recording(a.id)?.status)
                assertNull(library.recordingDao().binding(a.id))
                assertEquals(listOf(secondAlbum.id, otherGenre.id), library.playlistDao().getSongIdsForPlaylist("p"))
                assertEquals(remainingFavorites, library.savedStateDao().favorites())
                assertEquals(listOf(1, 2), favoriteOrdinals(library))
                assertEquals(listOf(bookmark), library.audioBookmarkDao().getBookmarksForSong(a.id))
                val privateLyric = library.workDao().lyrics(a.id).single()
                assertEquals(217, privateLyric.offsetMs)
                assertEquals(privateText, LyricsRepositoryDelegate(copy, library).read(a.id)?.plainLyrics)
                val queue = SavedQueue.decode(checkNotNull(library.savedStateDao().checkpoint()?.payload))
                val secondSlot = switchedQueue.slots.single { it.id == secondAlbum.id }
                assertEquals(switchedQueue.copy(slots = listOf(secondSlot), original = listOf(secondSlot.token),
                    index = 0, position = 0, listenToken = null), queue)
                val restoredSettings = AppSettings(copy, setup = true)
                assertEquals(listOf(secondAlbum.id), library.queueCatalog(restoredSettings).match(filters).songs.map { it.id })
            }
        }
    }

    @Test fun realMediaRefreshReusesHighResolutionUnchangedFiles() = fixture {
        var reads = 0
        val inventory = object : MediaInventory(context) {
            override suspend fun fingerprint(uri: Uri, expectedSize: Long): Pair<String, String?> {
                if (uri == a.uri || uri == b.uri) reads++
                return super.fingerprint(uri, expectedSize)
            }
        }
        val engine = MediaScanEngine(context, db, settings, inventory)
        val ids = setOf(a.id, b.id)
        assertEquals(ids, engine.performScan().map { it.id }.toSet())
        reads = 0
        assertEquals(ids, MediaScanEngine(context, db, settings, inventory).performScan().map { it.id }.toSet())
        assertEquals(0, reads)
        resolver.openOutputStream(b.uri, "wt")!!.use { it.write(wave(221)) }
        val indexed = CompletableDeferred<Uri?>()
        android.media.MediaScannerConnection.scanFile(context, arrayOf(checkNotNull(b.path)), null) { _, uri ->
            indexed.complete(uri)
        }
        assertEquals(b.uri.lastPathSegment, withTimeout(15000) { indexed.await() }?.lastPathSegment)
        assertFalse(engine.performScan().any { it.id == b.id })
        assertTrue(reads > 0)
    }

    @Test fun restoredAudioRetriesOnlyAnUnstableTimestampAndStillRequiresTheOriginalDigest() = fixture {
        val asset = checkNotNull(db.recordingDao().binding(a.id)).asset
        var attempts = 0
        var changes = 1
        val inventory = object : MediaInventory(context) {
            override suspend fun fingerprint(uri: Uri, expectedSize: Long): Pair<String, String?> {
                if (++attempts <= changes) throw UnstableFileTimestamp()
                return super.fingerprint(uri, expectedSize)
            }
        }
        val target = UpgradeFiles(context, settings, inventory)
        assertEquals(asset.sha256, target.restored(asset, a.uri).sha256)
        assertEquals(2, attempts)
        attempts = 0
        changes = 2
        assertTrue(runCatching { target.restored(asset, a.uri) }.exceptionOrNull() is UnstableFileTimestamp)
        assertEquals(2, attempts)
        attempts = 0
        changes = 0
        val wrong = asset.copy(sha256 = "0".repeat(64))
        assertTrue(runCatching { target.restored(wrong, a.uri) }.exceptionOrNull() is IllegalStateException)
        assertEquals(1, attempts)
    }

    @Test fun preserveBothListsEveryTimestampAndFiltersAcrossRestartDenialAndExternalSuccess() = fixture {
        val base = System.currentTimeMillis() - 86400000
        play(a.id, 40, base)
        val stats = PlaybackStatsRepository(StatsStore(context, db, zone))
        val before = stats.history(a.id).map { it.token to it.start }
        val (x, y, z) = listOf("X", "Y", "Z").map { a.copy(id = "remote::$it", uri = Uri.parse("https://example.invalid/$it"), path = null) }
        val store = PlaylistStore(db)
        store.create(Playlist("p", "First", listOf(x, a, y)))
        store.create(Playlist("q", "Second", listOf(a, z)))
        val sync = PlaylistSync(db, CurrentAsset(context, db))
        check(sync.sync(document, "p", true))
        val saved = SavedLibrary(context, settings, db)
        saved.favorites { it.add(a.id) }
        val filters = QueueFilters(albums = listOf(Release.of(a)), genres = setOf("hip-hop"), favorites = true)
        val queue = SavedQueue.import(listOf(a.id), listOf(a.id), 0, 675, "Album", true, 2)!!.copy(filters = filters)
        val stale = checkNotNull(saved.save(saved.load(), queue, emptyList()))
        val lyrics = LyricsRepositoryDelegate(context, db)
        val edited = lyrics.save(a.id, "edit", LyricsData("text", "[00:02]text"), 217)
        val plan = upgrades()
        val op = plan.authorize(choice, tree)
        MediaScanEngine(context, db, settings, upgradeFiles = files).performScan()
        assertEquals("active", db.workDao().work(op)?.state)
        assertEquals(choice.revisions[a.id], db.recordingDao().recording(a.id)?.metadataRevision)
        assertEquals(b.uri.toString(), db.recordingDao().recording(a.id)?.song?.artworkUri?.let {
            Uri.parse(it).getQueryParameter("source")
        })
        assertNull(saved.save(stale, queue, emptyList()))
        assertEquals(edited, lyrics.read(a.id))
        val digest = checkNotNull(db.recordingDao().binding(a.id)).asset.sha256
        assertEquals("[offset:217]", lyrics.original(a.id, digest, null, false)?.first?.readText())
        suspend fun exact() {
            val lists = PlaylistStore(db)
            assertEquals(listOf(x.id, a.id, y.id), db.playlistDao().getSongIdsForPlaylist("p"))
            assertEquals(listOf(a.id, z.id), db.playlistDao().getSongIdsForPlaylist("q"))
            assertEquals(b.uri, lists.read("p").single().songs[1].uri)
            assertEquals(b.uri, lists.read("q").single().songs.first().uri)
            assertEquals(a.dateAdded, db.recordingDao().recording(a.id)?.originalMs)
            assertEquals(listOf(a.id), db.savedStateDao().favorites())
            assertEquals(queue, SavedQueue.decode(db.savedStateDao().checkpoint()!!.payload!!))
            assertEquals(b.uri, db.queueCatalog(settings).match(filters).songs.single().uri)
            val current = PlaybackStatsRepository(StatsStore(context, db, zone))
            val summary = current.loadSummary(StatsTimeRange.ALL_TIME)
            assertEquals(40L, summary.totalPlayCount)
            assertEquals(7200000L, summary.totalDurationMs)
            assertEquals(before, current.history(a.id).map { it.token to it.start })
            assertTrue(document.bytes.decodeToString().contains(checkNotNull(b.path)))
            assertFalse(document.bytes.decodeToString().contains(checkNotNull(a.path)))
        }
        exact()
        val denied = plan.request(op, a.id)
        plan.result(op, a.id, denied.attempt, false)
        reopen()
        repeat(2) { upgrades().recover() }
        assertEquals(1, files.requests)
        exact()
        val retry = upgrades().request(op, a.id)
        assertEquals(2, retry.attempt)
        assertEquals(1, resolver.delete(a.uri, null, null))
        check(uris.remove(a.uri))
        reopen()
        repeat(2) { upgrades().recover() }
        assertEquals(2, files.requests)
        assertEquals("retired", db.workDao().children(op).single { it.name.startsWith("retire/") }.state)
        exact()
        play(a.id, 1, System.currentTimeMillis(), 2)
        val late = db.listeningDao().latest()
        upgrades().undo(op)
        assertEquals(late, db.listeningDao().latest())
        val range = Window(null, System.currentTimeMillis() + 181000)
        val after = StatsStore(context, db, zone).read(range, raw = true).reduce(range, range.until)
        assertEquals(41L, after.totalPlayCount)
        assertEquals(7380000L, after.totalDurationMs)
        assertEquals(a.path, CurrentAsset(context, db).resolve(a.id)?.path)
        assertTrue(context.filesDir.resolve("tag_rescue/$op/0/audio").isFile)
        upgrades().dispose(op)
        assertFalse(context.filesDir.resolve("tag_rescue/$op").exists())
    }

    @Test fun realPlayerRebindsEveryOccurrenceAndContinuesTheSameListen() = fixture {
        withContext(Dispatchers.Main) {
            val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
            val player = ExoPlayer.Builder(app).setMediaSourceFactory(
                RhythmMediaDataSourceFactory.createMediaSourceFactory(app, CurrentAsset(context, db))).build()
            val recorder = ListeningRecorder(db, scope, snapshotSourceId(context), zone) { error("Writer failed") }
            val preload = PreloadController(app, settings)
            var fading = true
            val service = ServiceQueue(context, scope, { player }, db, settings, recorder,
                fading = { fading }, drainPreloads = { preload.addOrUpdateQueue(emptyList()) }) {}
            try {
                recorder.attach(player)
                val items = db.resolveQueue(List(3) { a.queueItem(original = it) })
                player.setMediaItems(items, 1, 325)
                player.shuffleModeEnabled = true
                player.repeatMode = Player.REPEAT_MODE_ALL
                player.volume = 0f
                player.prepare()
                player.play()
                withTimeout(6000) { while (!player.isPlaying) delay(10) }
                delay(250)
                service.capture()
                val token = checkNotNull(recorder.token)
                val traversal = player.shuffleIndices()
                preload.addOrUpdateQueue(items)
                val op = upgrades { step ->
                    if (step == "rescued") scope.launch { delay(100); fading = false }
                    if (step == "switched") check(!fading)
                }.activate(choice, tree)
                withTimeout(6000) { while (!player.isPlaying) delay(10) }
                assertEquals(1, player.currentMediaItemIndex)
                assertTrue(player.currentPosition >= 575)
                assertEquals(items[1].occurrence, player.currentMediaItem?.occurrence)
                assertArrayEquals(traversal, player.shuffleIndices())
                for (i in items.indices) {
                    assertEquals(items[i].occurrence, player.getMediaItemAt(i).occurrence)
                    assertEquals(b.uri, player.getMediaItemAt(i).localConfiguration?.uri)
                }
                delay(200)
                player.pause()
                check(recorder.cutoff())
                assertEquals(token, recorder.token)
                val deltas = db.listeningDao().deltas(token)
                assertTrue(deltas.any { it.rebind == op })
                assertEquals(setOf(1L, 2L), deltas.map { it.binding }.toSet())
                assertTrue(deltas.filter { it.binding == 2L }.sumOf { it.durationMs } > 0)
                upgrades().undo(op)
                assertEquals(token, recorder.token)
                assertEquals(a.uri, player.currentMediaItem?.localConfiguration?.uri)
            } finally {
                recorder.release()
                preload.release()
                player.release()
                scope.cancel()
            }
        }
    }

    @Test fun filteredPlayerKeepsTheAlbumGenreFavoriteAndCurrentOccurrence() = fixture {
        val filters = QueueFilters(albums = listOf(Release.of(a)), genres = setOf("hip-hop"), favorites = true)
        val saved = SavedLibrary(context, settings, db)
        saved.favorites { it.add(a.id) }
        val queue = SavedQueue.import(listOf(a.id), listOf(a.id), 0, 813, "Album", false, 2)!!.copy(filters = filters)
        checkNotNull(saved.save(saved.load(), queue, emptyList()))
        withContext(Dispatchers.Main) {
            val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
            val player = ExoPlayer.Builder(app).build()
            val recorder = ListeningRecorder(db, scope, snapshotSourceId(context), zone) { error("Writer failed") }
            val service = ServiceQueue(context, scope, { player }, db, settings, recorder) {}
            try {
                recorder.attach(player)
                assertTrue(service.restore().getBoolean("restored"))
                service.observe()
                upgrades().activate(choice, tree)
                withTimeout(5000) { while (player.playbackState != Player.STATE_READY) delay(10) }
                assertEquals(filters, TemporaryQueue.active.value)
                assertEquals(813L, player.currentPosition)
                assertEquals(queue.slots.single().token, player.currentMediaItem?.occurrence)
                assertEquals(b.uri, player.currentMediaItem?.localConfiguration?.uri)
                assertEquals(filters, SavedQueue.decode(saved.load().payload!!).filters)
            } finally {
                recorder.release()
                player.release()
                scope.cancel()
                TemporaryQueue.active.value = null
            }
        }
    }

    @Test fun twoHistoriesRequireReviewThenSwitchAndUndoWithoutRewritingFacts() = fixture {
        val time = System.currentTimeMillis() - 3 * 86400000L
        play(a.id, 100, time)
        play(b.id, 30, time + 86400000L)
        assertTrue(runCatching { upgrades().activate(choice, tree) }.isFailure)
        val review = DuplicateReview(context, db, settings, zone)
        val group = DuplicateScan(context, db).scan(setOf(a.id, b.id)) {}.single()
        val store = PlaylistStore(db)
        store.create(Playlist("both", "Both", listOf(a, b)))
        val before = PlaybackStatsRepository(StatsStore(context, db, zone))
        val times = (before.history(a.id) + before.history(b.id)).associate { it.token to it.start }
        val merge = review.approve(review.preview(group), b.id, mapOf("both" to b.id), true)
        val op = upgrades().activate(upgrades().preferred(merge), tree)
        assertEquals(listOf(a.id to b.uri), store.read("both").single().songs.map { it.id to it.uri })
        assertEquals(130L, before.loadSummary(StatsTimeRange.ALL_TIME).totalPlayCount)
        assertEquals(times, before.history(a.id).associate { it.token to it.start })
        val failed = upgrades().request(op, a.id)
        upgrades().result(op, a.id, failed.attempt, true)
        assertEquals("retained", db.workDao().children(op).single { it.name.startsWith("retire/") }.state)
        repeat(2) { MediaScanEngine(context, db, settings, upgradeFiles = files).performScan() }
        assertEquals(1, files.requests)
        assertEquals(b.uri, CurrentAsset(context, db).resolve(a.id)?.uri)
        assertTrue(runCatching { review.undo(merge) }.isFailure)
        upgrades().undo(op)
        review.undo(merge)
        assertEquals(100, before.history(a.id).size)
        assertEquals(30, before.history(b.id).size)
    }

    @Test fun interruptedConsentIsHeldInBackupAndVerifiedOnBothReplays() = fixture {
        val op = upgrades().activate(choice, tree)
        upgrades().request(op, a.id)
        suspend fun export() = ForkArchive.publish(temp.root, "fixture") {
            SnapshotCapture(context, db).capture(it, null) { null }
        }
        val archive = export()
        val target = scope("restored")
        check(RestoreSession.directory(target).mkdir())
        val blank = RhythmDatabase.openLibrary(target)
        try {
            RestoreSession(target, blank).use { session ->
                repeat(2) { archive.file.inputStream().use { session.restore(it, "fixture") } }
                session.selected { restored, room ->
                    assertEquals("held", room.workDao().work(op)!!.state)
                    assertNull(room.workDao().work(op)!!.consent)
                    assertNull(room.workDao().owner(a.id))
                    val dir = restored.filesDir.resolve("tag_rescue/$op/0")
                    assertEquals(room.recordingDao().historicalBinding(a.id, 1)!!.asset.sha256, dir.resolve("audio").sha256())
                    assertEquals("[offset:217]", dir.resolve("side-0").readText())
                    AudioUpgrades(restored, room, settings, files = files).recover()
                    assertEquals(1, files.requests)
                }
            }
        } finally { blank.close() }
        context.filesDir.resolve("tag_rescue/$op/0/side-0").appendText("damage")
        assertTrue(runCatching { export() }.isFailure)
        assertTrue(runCatching { upgrades().recover(); upgrades().request(op, a.id) }.isFailure)
        assertEquals(1, files.requests)
    }

    @Test fun rejectChangedEvidenceWrongTargetsTagRacesAndUnverifiedRescue() = fixture {
        val plan = upgrades()
        val dao = db.recordingDao()
        val old = checkNotNull(dao.binding(a.id))
        files.space = 1
        assertTrue(runCatching { plan.activate(choice, tree) }.isFailure)
        files.space = Long.MAX_VALUE
        files.wrong = old.asset
        assertTrue(runCatching { plan.activate(choice, tree) }.isFailure)
        files.wrong = null
        assertEquals(old, dao.binding(a.id))
        val store = PlaylistStore(db)
        val stream = a.copy(id = "remote::x", uri = Uri.parse("https://example.invalid/x"), path = null)
        store.create(Playlist("p", "Proof", listOf(stream, a)))
        val base = System.currentTimeMillis() - 900000
        play(a.id, 1, base)
        val timestamp = checkNotNull(db.listeningDao().latest())
        val op = upgrades { point ->
            if (point == "reserved") {
                val row = checkNotNull(dao.recording(a.id))
                assertFalse(db.editCatalog(settings, dao.revision(), listOf(row.song.copy(title = "Late"))))
                assertNotNull(db.workDao().owner(b.id))
            }
        }.activate(choice, tree)
        suspend fun blocked() {
            assertTrue(runCatching { plan.request(op, a.id) }.isFailure)
            assertEquals(0, files.requests)
            assertEquals(b.uri, CurrentAsset(context, db).resolve(a.id)?.uri)
        }
        val sql = db.openHelper.writableDatabase
        val links = db.playlistDao().members("p")
        db.playlistDao().deleteSongsFromPlaylist("p")
        blocked()
        db.playlistDao().insertPlaylistSongs(links.map { it.copy(orderIndex = 1 - it.orderIndex) })
        blocked()
        db.playlistDao().updatePlaylistSongs("p", links)
        db.listeningDao().save(timestamp.copy(startedMs = base + 1))
        blocked()
        db.listeningDao().save(timestamp)
        db.listeningDao().save(timestamp.copy(token = "extra"))
        blocked()
        sql.execSQL("DELETE FROM personal_listens WHERE token='extra'")
        files.wrong = checkNotNull(dao.binding(a.id)).asset
        blocked()
        files.wrong = null
        val rescue = context.filesDir.resolve("tag_rescue/$op/0/audio")
        val bytes = rescue.readBytes()
        rescue.appendText("bad")
        blocked()
        rescue.writeBytes(bytes)
        val request = plan.request(op, a.id)
        assertTrue(runCatching { plan.result(op, a.id, request.attempt + 1, true) }.isFailure)
        plan.result(op, a.id, request.attempt, false)
        assertEquals(1, files.requests)
    }

    @Test fun disappearingWinnerAndLatePlayCompensateWithoutRewindingHistory() = fixture {
        val plan = upgrades()
        val op = plan.activate(choice, tree)
        play(a.id, 1, System.currentTimeMillis(), 2)
        val late = checkNotNull(db.listeningDao().latest())
        assertEquals(1, resolver.delete(b.uri, null, null))
        check(uris.remove(b.uri))
        assertTrue(runCatching { plan.request(op, a.id) }.isFailure)
        reopen()
        repeat(2) { MediaScanEngine(context, db, settings, upgradeFiles = files).performScan() }
        assertEquals("restored", db.workDao().work(op)?.state)
        assertEquals(a.uri, CurrentAsset(context, db).resolve(a.id)?.uri)
        assertEquals(late, db.listeningDao().latest())
        assertEquals(0, files.requests)
    }

    @Test fun externalDocumentChangeBlocksRemovalAndInterruptedExportIsObserved() = fixture {
        PlaylistStore(db).create(Playlist("p", "First", listOf(a)))
        val sync = PlaylistSync(db, CurrentAsset(context, db))
        check(sync.sync(document, "p", true))
        val before = document.bytes
        val op = upgrades().activate(choice, tree)
        val after = document.bytes
        document.bytes = before
        assertTrue(runCatching { upgrades().request(op, a.id) }.isFailure)
        assertArrayEquals(before, document.bytes)
        assertEquals(0, files.requests)
        document.bytes = after
        val baseline = checkNotNull(db.playlistState().document(document.uri))
        db.playlistState().save(baseline.copy(state = "writing", digest = PlaylistSync.digest(before),
            locations = baseline.locations.replace(checkNotNull(b.path), checkNotNull(a.path))))
        val request = upgrades().request(op, a.id)
        assertEquals(baseline, db.playlistState().document(document.uri))
        upgrades().result(op, a.id, request.attempt, false)
    }

    @Test fun originalLostBeforeCommitKeepsTheOnlyRecoveryCopy() = fixture {
        val op = upgrades().authorize(choice, tree)
        upgrades {
            if (it == "rescued") {
                check(resolver.delete(a.uri, null, null) == 1)
                check(uris.remove(a.uri))
            }
        }.recover()
        reopen()
        upgrades().recover()
        assertEquals(0, files.requests)
        val original = checkNotNull(db.recordingDao().binding(a.id))
        assertEquals(a.uri.toString(), original.asset.locator)
        assertEquals("interrupted", db.workDao().work(op)?.state)
        assertTrue(runCatching { upgrades().dispose(op) }.isFailure)
        assertEquals(original.asset.sha256, context.filesDir.resolve("tag_rescue/$op/0/audio").sha256())
    }

    @Test fun playlistImportResolvesOnlyTheExactTransferredFileInEitherDirection() = fixture {
        val sync = PlaylistSync(db, CurrentAsset(context, db))
        val entry = listOf(PlaylistSerializer.ParsedTrackEntry(checkNotNull(b.path)))
        val plan = upgrades()
        val op = plan.activate(choice, tree)
        assertEquals(a.id, sync.resolve(entry, null).single().id)
        plan.undo(op)
        assertEquals(b.id, sync.resolve(entry, null).single().id)
    }

    @Test fun interruptedDisposalRechecksRestoredFilesAndFolderGrant() = fixture {
        val plan = upgrades()
        val op = plan.activate(choice, tree)
        plan.undo(op)
        files.accessible = false
        assertTrue(runCatching { plan.dispose(op) }.isFailure)
        val journal = db.workDao()
        journal.update(checkNotNull(journal.work(op)).copy(state = "disposing"))
        reopen()
        upgrades().recover()
        val original = context.filesDir.resolve("tag_rescue/$op/0/audio")
        assertTrue(original.isFile)
        files.accessible = true
        upgrades().recover()
        assertEquals("disposed", db.workDao().work(op)?.state)
        assertFalse(original.exists())
    }

    @Test fun restartAfterSwitchAndLossOfBothSourcesUsesPrivateOriginal() = fixture {
        class Interrupted : Error()
        val op = upgrades().authorize(choice, tree)
        val interrupted = runCatching {
            upgrades { if (it == "switched") throw Interrupted() }.recover()
        }
        assertTrue(interrupted.exceptionOrNull() is Interrupted)
        assertEquals("switched", db.workDao().work(op)?.state)
        reopen()
        repeat(2) { upgrades().recover() }
        assertEquals("active", db.workDao().work(op)?.state)
        val guard = upgrades { if (it == "intent") files.wrong = db.recordingDao().binding(a.id)!!.asset }
        assertTrue(runCatching { guard.request(op, a.id) }.isFailure)
        assertEquals(0, files.requests)
        files.wrong = null
        upgrades().recover()
        upgrades().request(op, a.id)
        for (uri in listOf(a.uri, b.uri)) {
            check(resolver.delete(uri, null, null) == 1)
            check(uris.remove(uri))
        }
        reopen()
        repeat(2) { upgrades().recover() }
        assertEquals(1, files.requests)
        assertEquals("restored", db.workDao().work(op)?.state)
        assertEquals(a.path, CurrentAsset(context, db).resolve(a.id)?.path)
        val restored = db.recordingDao().binding(a.id)!!.asset
        assertEquals(db.recordingDao().historicalBinding(a.id, 1)!!.asset.sha256, restored.sha256)
        val reused = db.recordingDao().historicalBinding(b.id, 1)!!.asset.copy(fileKey = restored.fileKey)
        assertFalse(files.gone(reused))
        assertFalse(files.gone(reused, listOf(restored.copy(sha256 = reused.sha256))))
        assertTrue(files.gone(reused, listOf(restored)))
    }

    @Test fun platformConsentWithRealFolderAndIndependentRestore() = fixture {
        val activity = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            val grant = chooseFolder(folder, activity)
            val plan = AudioUpgrades(context, db, settings)
            val op = plan.activate(choice, grant)
            suspend fun decide(label: String, expected: Int): Retirement {
                val request = plan.request(op, a.id)
                val result = CompletableDeferred<Int>()
                activity.onActivity {
                    it.activityResultRegistry.register(label, ActivityResultContracts.StartIntentSenderForResult()) { reply ->
                        result.complete(reply.resultCode)
                    }.launch(IntentSenderRequest.Builder(request.sender).build())
                }
                withTimeout(12000) {
                    while (!result.isCompleted) {
                        delay(120)
                        val window = instrumentation.uiAutomation.rootInActiveWindow ?: continue
                        if (window.packageName.toString() != "com.android.providers.media.module") continue
                        val button = window.findAccessibilityNodeInfosByText(label).singleOrNull {
                            it.isEnabled && it.isClickable && it.text.toString().equals(label, true)
                        }
                        if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) break
                    }
                    assertEquals(expected, result.await())
                }
                return request
            }
            val denied = decide("Deny", android.app.Activity.RESULT_CANCELED)
            plan.result(op, a.id, denied.attempt, false)
            assertEquals("declined", db.workDao().children(op).single { it.name.startsWith("retire/") }.state)
            val request = decide("Allow", android.app.Activity.RESULT_OK)
            check(uris.remove(a.uri))
            plan.result(op, a.id, request.attempt, true)
            assertEquals("retired", db.workDao().children(op).single { it.name.startsWith("retire/") }.state)
            assertEquals(b.uri, CurrentAsset(context, db).resolve(a.id)?.uri)
            upgrades().undo(op)
            val restored = checkNotNull(db.recordingDao().binding(a.id))
            assertEquals(a.path, restored.asset.path)
            assertNotEquals(a.uri.toString(), restored.asset.locator)
            assertEquals(restored.asset.sha256, db.recordingDao().historicalBinding(a.id, 1)!!.asset.sha256)
            plan.dispose(op)
        } finally {
            activity.close()
        }
    }

    @Test fun eachApprovedLoserHasIndependentRemovalAndRestoreEvidence() = fixture {
        val low = wave()
        for (i in 44 until low.size step 2) low[i] = 0
        val third = insert("c", low)
        val engine = MediaScanEngine(context, db, settings, upgradeFiles = files)
        val c = engine.performScan().single { it.uri == third }
        val target = checkNotNull(db.reviewTarget(context, c.id))
        val edition = fixtureEdition.copy(duration = 12000)
        check(db.decide(context, settings, target, target.review(edition, listOf(edition)),
            listOf(Field.TITLE, Field.ARTIST, Field.ALBUM, Field.GENRE).associateWith { Decision.ACCEPT }))
        val group = DuplicateScan(context, db).scan(setOf(a.id, b.id, c.id)) {}.single()
        val review = DuplicateReview(context, db, settings, zone)
        val merge = review.approve(review.preview(group), b.id, emptyMap(), true)
        val plan = upgrades()
        val op = plan.activate(plan.preferred(merge), tree)
        for (song in listOf(c, a)) {
            val sent = plan.request(op, song.id)
            check(resolver.delete(song.uri, null, null) == 1)
            check(uris.remove(song.uri))
            plan.result(op, song.id, sent.attempt, true)
            assertEquals(b.uri, CurrentAsset(context, db).resolve(a.id)?.uri)
        }
        plan.undo(op)
        plan.dispose(op)
        review.undo(merge)
        val restored = engine.performScan().filter { it.path?.contains(folder) == true }
        assertEquals(setOf(a.id, b.id, c.id), restored.map { it.id }.toSet())
        assertEquals(3, restored.size)
    }
}
