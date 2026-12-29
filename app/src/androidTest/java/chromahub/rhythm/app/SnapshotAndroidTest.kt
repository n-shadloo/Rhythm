package chromahub.rhythm.app

import android.content.ContextWrapper
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.core.domain.scan.retireDeletedAsset
import chromahub.rhythm.app.core.domain.scan.reviseCredits
import chromahub.rhythm.app.core.domain.scan.undoCredits
import chromahub.rhythm.app.core.domain.scan.decide
import chromahub.rhythm.app.core.domain.scan.reviewTarget
import chromahub.rhythm.app.core.domain.scan.undoReview
import chromahub.rhythm.app.core.domain.scan.Decision
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.network.Field
import chromahub.rhythm.app.features.local.data.database.Credits
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.infrastructure.service.player.ListeningWriter
import chromahub.rhythm.app.infrastructure.service.player.shouldReport
import chromahub.rhythm.app.infrastructure.widget.glance.widgetValues
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import chromahub.rhythm.app.shared.data.repository.DURATION_QUERY
import chromahub.rhythm.app.shared.data.repository.PLAY_QUERY
import chromahub.rhythm.app.shared.data.repository.StatsStore
import chromahub.rhythm.app.shared.data.repository.StatsTimeRange
import chromahub.rhythm.app.shared.data.repository.Window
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
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.network.ProviderSettings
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

    @Test fun acceptedReleaseAndPrivateFrontReplayWithExactHistoryAndUndo() = runBlocking {
        fixture { db ->
            val zone = java.time.ZoneId.of("Asia/Tehran")
            val start = java.time.LocalDate.of(2025, 1, 1).atStartOfDay(zone).toInstant().toEpochMilli()
            val now = start + 4 * 3600000L
            val id = "local_review"
            val song = SongEntity(id, "Original", "Artist", "Old", "one", 180000, "content://fixture/1",
                null, 1004, 0, null, 1, 2, null, null, null, null, null)
            db.songDao().upsertAll(listOf(song))
            val dao = db.recordingDao()
            dao.insert(listOf(Recording(song, 1, 1, "test", "active", 1, 1)))
            val asset = AssetEvidence(snapshotSourceId(context), "media", "primary", "v", "1",
                song.uri, null, 1, 1, 1024, 1, 1, "key", "a".repeat(64))
            dao.bind(listOf(AssetBinding(id, 1, asset, start, null, true)))
            val file = context.filesDir.resolve("playback_history.json")
            file.writeText((1..40).joinToString(",", "[", "]") { i ->
                """{"songId":"$id","timestamp":${start + i * 200000L},"durationMs":180000,"songTitle":"Raw"}"""
            })
            checkHistory(context, db, now, zone.id)
            val repo = PlaybackStatsRepository(StatsStore(context, db, zone))
            val before = repo.year(2025, now)
            val events = repo.history(id, now)
            val rows = db.historyDao().rows("cutover")
            assertEquals("Unknown Genre", before.topGenres.single().genre)
            assertEquals(40, events.size)
            val target = checkNotNull(db.reviewTarget(context, id))
            val front = fixtureFront()
            val review = target.review(fixtureEdition, listOf(fixtureEdition), front)
            assertTrue(db.decide(context, settings, target, review, Field.entries.associateWith { Decision.ACCEPT }, front))
            val changed = checkNotNull(db.reviewTarget(context, id))
            val digest = checkNotNull(changed.song.artworkUri).substringAfterLast('/')
            suspend fun verify(reader: PlaybackStatsRepository, library: RhythmDatabase) {
                val summary = reader.year(2025, now)
                assertEquals(events, reader.history(id, now))
                assertEquals(rows, library.historyDao().rows("cutover"))
                assertEquals(before.totalDurationMs, summary.totalDurationMs)
                assertEquals(before.totalPlayCount, summary.totalPlayCount)
                assertEquals(7200000L, summary.topGenres.single().totalDurationMs)
                assertEquals(40L, summary.topGenres.single().playCount)
                assertEquals("Hip-Hop", summary.topGenres.single().genre)
                assertEquals(setOf("A", "ب"), summary.topArtists.map { it.artist }.toSet())
                assertEquals("Various Artists", summary.topAlbumArtists.single().artist)
                assertEquals("Collection", summary.topAlbums.single().album)
                assertEquals(changed.song.artworkUri, summary.topSongs.single().albumArtUri)
                assertEquals(mapOf(2018 to 7200000L), summary.releaseYears)
                assertEquals("پیوند", reader.getSongPlaybackStats(id, nowMillis = now)?.title)
                assertEquals(40L, reader.loadReRhythm(2025, now)?.totalPlays)
                assertEquals(dao.metadata(id), library.recordingDao().metadata(id))
                assertTrue(front.bytes.contentEquals(library.recordingDao().front(digest)!!.bytes()))
            }
            verify(repo, db)
            val copy = BackupRestoreManager(context, settings, db)
                .exportSnapshot(temp.newFolder("review"), password, repo) { null }
            blank("replayed") { targetContext, empty ->
                repeat(2) {
                    RestoreSession(targetContext, empty).use { session ->
                        copy.file.inputStream().use { session.restore(it, password) }
                        session.selected { scope, restored ->
                            verify(PlaybackStatsRepository(StatsStore(scope, restored, zone)), restored)
                            assertEquals(changed.state, restored.reviewTarget(scope, id)?.state)
                        }
                    }
                }
            }
            assertTrue(db.retireDeletedAsset(settings, id, song.uri, 1))
            verify(repo, db)
            assertTrue(db.undoReview(context, settings, checkNotNull(db.reviewTarget(context, id))))
            assertEquals(null, db.songDao().getSongById(id))
            assertEquals(song, dao.recording(id)?.song)
            assertEquals(before.topGenres, repo.year(2025, now).topGenres)
            assertEquals(events, repo.history(id, now))
            assertEquals(rows, db.historyDao().rows("cutover"))
        }
    }

    @Test fun cutoffRebuildDeletedCreditsAndReplayShareOneRevision() = runBlocking {
        fixture { db ->
            val zone = java.time.ZoneId.of("Asia/Tehran")
            val day = java.time.LocalDate.of(2025, 1, 1)
            val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val now = start + 4 * 3600000L
            val id = "local_fixture"
            val sql = db.openHelper.writableDatabase
            sql.execSQL("INSERT INTO songs (id,title,artist,album,albumId,duration,uri,trackNumber,year,dateAdded,dateModified,discNumber) VALUES (?, 'Original','A','Album','one',180000,'content://fixture/1',1,2001,1,2,1)", arrayOf(id))
            val song = db.songDao().storedSongs().single()
            val original = Recording(song, 1, 1, "test", "active", 1, 1)
            db.recordingDao().insert(listOf(original))
            val evidence = AssetEvidence(snapshotSourceId(context), "media", "primary", "v", "1",
                song.uri, null, 1, 1, 1024, 1, 1, "key", "a".repeat(64))
            db.recordingDao().bind(listOf(AssetBinding(id, 1, evidence, start, null, true)))
            val file = context.filesDir.resolve("playback_history.json")
            val json = (1..40).joinToString(",", "[", "]") { i ->
                """{"songId":"$id","timestamp":${start + i * 200000L},"durationMs":180000,"songTitle":"Raw","artistName":"Old"}"""
            }
            file.writeText(json)
            context.getSharedPreferences("rhythm_preferences", 0).edit()
                .putString("song_play_counts", """{"$id":1000}""").commit()
            checkHistory(context, db, now, zone.id)
            val shadow = ListeningMeter("test", zone)
            val item = ListeningItem("shadow", "local", id, 1)
            for (change in shadow.sample(1, item, true, 0, start) + shadow.sample(1, null, false, 5000, start + 5000)) {
                db.listeningDao().commit(listOf(change.copy(listen = change.listen.copy(policy = 1))))
            }
            fun reader() = PlaybackStatsRepository(StatsStore(context, db, zone))
            file.writeText("[]")
            assertTrue(runCatching { reader().activate() }.isFailure)
            assertEquals(listOf("library"), db.historyDao().batches().map { it.batch })
            file.writeText(json)
            sql.execSQL("""CREATE TRIGGER bad_cutoff AFTER INSERT ON personal_intervals WHEN new.batch='cutover'
                BEGIN UPDATE personal_intervals SET declaredMs=0 WHERE batch='cutover'; END""")
            assertTrue(runCatching { reader().activate() }.isFailure)
            assertTrue(db.historyDao().rows("cutover").isEmpty())
            sql.execSQL("DROP TRIGGER bad_cutoff")
            val repo = reader()
            val before = repo.loadSummary(StatsTimeRange.ALL_TIME, nowMillis = now)
            val history = repo.history(id, now)
            val later = now + 100 * 86400000L
            assertEquals(before.topGenres, repo.loadSummary(StatsTimeRange.ALL_TIME, later).topGenres)
            assertEquals(listOf(id), repo.dynamic(later).forgotten)
            val rows = db.historyDao().rows("cutover")
            assertEquals(40, history.distinctBy { it.token }.size)
            assertEquals(960L, before.balances.single().undatedPlays)
            assertEquals("Unknown Genre", before.topGenres.single().genre)
            assertEquals(7200000L, before.topGenres.single().totalDurationMs)
            assertEquals(40L, before.topGenres.single().playCount)
            val edited = Credits("Revised", "A; B; A", "Other", "two", "C", "Hip-Hop", 2007, "art")
            assertTrue(db.reviseCredits(settings, id, 1, edited))
            assertFalse(db.reviseCredits(settings, id, 1, edited))
            suspend fun verify(repo: PlaybackStatsRepository) {
                val reports = StatsTimeRange.entries.map { repo.loadSummary(it, nowMillis = now) } +
                    repo.year(2025, now) + repo.calendar(day, day.plusDays(1), now)
                assertEquals(1, reports.map { it.revision }.distinct().size)
                assertEquals(reports.first().topGenres, repo.loadSummary(StatsTimeRange.ALL_TIME, later).topGenres)
                for (range in 0..3) for (gem in 0..3) {
                    assertEquals(7200000L to 1L, repo.widgetValues(range, gem, now))
                }
                assertEquals(null, repo.comparison(StatsTimeRange.WEEK, now).second)
                for (summary in reports) {
                    assertEquals(before.totalDurationMs, summary.totalDurationMs)
                    assertEquals(before.totalPlayCount, summary.totalPlayCount)
                    val genre = summary.topGenres.single()
                    assertEquals("Hip-Hop", genre.genre)
                    assertEquals(40L, genre.playCount)
                    assertEquals(7200000L, genre.totalDurationMs)
                    assertEquals(listOf("A", "B"), summary.topArtists.map { it.artist })
                    assertEquals("C", summary.topAlbumArtists.single().artist)
                    assertEquals("Other", summary.topAlbums.single().album)
                    assertEquals(mapOf(2007 to 7200000L), summary.releaseYears)
                }
                val details = repo.getSongPlaybackStats(id, nowMillis = now)!!
                val (timeline, occurrences) = repo.songTimeline(id, Window(start, now), now)
                assertEquals(history, occurrences)
                assertEquals(details, timeline.topSongs.single())
                assertEquals(7200000L, timeline.daily.single().totalDurationMs)
                assertEquals(40L, timeline.daily.single().playCount)
                assertEquals("Revised", details.title)
                assertEquals("art", details.albumArtUri)
                assertEquals(history, repo.history(id, now))
                assertEquals(40L, repo.dynamic(now).counts[id])
                val recap = repo.loadReRhythm(2025, nowMillis = now)!!
                assertEquals(7200000L, recap.totalListenedMs)
                assertEquals(40L, recap.totalPlays)
                assertEquals("Hip-Hop", recap.genreShares.single().name)
                assertEquals("C", recap.topAlbums.single().artist)
                val (today, week) = repo.guard(now = now)
                assertEquals(today.revision, week.revision)
                assertEquals(7200000L, today.totalDurationMs)
                assertEquals(1L, today.totalSessions)
            }
            verify(repo)
            assertTrue(db.retireDeletedAsset(settings, id, song.uri, 1))
            assertFalse(repo.getSongPlaybackStats(id, nowMillis = now)!!.available)
            assertTrue(repo.getSongPlaybackStats(id, nowMillis = now)!!.deleted)
            verify(reader())
            assertTrue(db.undoCredits(settings, id, 2))
            assertEquals(before.topGenres, repo.year(2025, now).topGenres)
            assertTrue(db.reviseCredits(settings, id, 3, edited.copy(genre = "Hip-Hop; Rap; rap")))
            assertTrue(repo.year(2025, now).topGenres.let { it.size == 2 && it.all { g -> g.playCount == 40L && g.percentage == 0.5f } })
            assertTrue(db.reviseCredits(settings, id, 4, edited))
            verify(reader())
            assertEquals(rows, db.historyDao().rows("cutover"))
            assertEquals(json, file.readText())
            assertEquals(0, db.listeningStatsDao().getSpanCount())
            val copy = BackupRestoreManager(context, settings, db)
                .exportSnapshot(temp.newFolder("cutoff"), password, repo) { null }
            blank("replay") { target, empty ->
                repeat(2) {
                    RestoreSession(target, empty).use { session ->
                        if (it == 0) copy.file.inputStream().use { session.restore(it, password) }
                        session.selected { scope, restored ->
                            verify(PlaybackStatsRepository(StatsStore(scope, restored, zone)))
                            assertEquals(rows, restored.historyDao().rows("cutover"))
                            assertEquals(4, restored.recordingDao().credits().size)
                        }
                    }
                }
            }
        }
    }

    @Test fun serviceOnlyMidnightQualificationAndIndexedReads() = runBlocking {
        fixture { db ->
            val zone = java.time.ZoneId.of("America/New_York")
            val day = java.time.LocalDate.of(2025, 3, 9)
            val midnight = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val meter = ListeningMeter("test", zone)
            val item = ListeningItem("one", "streaming", "remote::one", title = "Stream", artist = "One; Two")
            val repo = PlaybackStatsRepository(StatsStore(context, db, zone))
            val effects = mutableListOf<Long>()
            val writer = ListeningWriter(db, null, prepare = { repo.activate() }, committed = { row, _, _ ->
                if (row.shouldReport()) effects.add(row.durationMs)
            }) { error("write failed") }
            writer.initial.await()
            val changes = meter.sample(1, item, true, 0, midnight - 5000) +
                meter.sample(1, item, false, 5000, midnight) +
                meter.sample(1, item, true, 65000, midnight + 60000) +
                meter.sample(1, null, false, 68000, midnight + 63000)
            repeat(2) { writer.offer(changes) }
            writer.barrier().await()
            writer.close()
            writer.finished.await()
            assertEquals(listOf(0L, 8000L), effects)
            val now = midnight + 70000
            val yesterday = repo.calendar(day.minusDays(1), day, now)
            assertEquals(5000L, yesterday.totalDurationMs)
            assertEquals(0L, yesterday.totalPlayCount)
            val (today, week) = repo.guard(now = now)
            assertEquals(3000L, today.totalDurationMs)
            assertEquals(1L, today.totalPlayCount)
            assertEquals(8000L, week.totalDurationMs)
            assertEquals(1L, week.totalPlayCount)
            assertEquals(1L, week.totalSessions)
            assertTrue(week.topArtists.size == 2 && week.topArtists.all { it.totalDurationMs == 8000L })
            assertEquals(8000L, repo.loadReRhythm(day.year, nowMillis = now)!!.totalListenedMs)
            assertEquals(listOf("remote::one"), repo.dynamic(now).recent)
            assertEquals(listOf("remote::one"), repo.dynamic(now).repeat)
            assertEquals(1L, repo.dynamic(now).counts["remote::one"])
            val play = repo.history("remote::one", now).single()
            assertEquals(8000L, play.durationMs)
            assertEquals(midnight, play.qualification)
            assertEquals(2, play.intervals.size)
            val (point, credited) = repo.songTimeline(play.songId, Window(midnight, midnight + 1), now)
            assertEquals(1L, point.totalPlayCount)
            assertEquals(0L, point.totalDurationMs)
            assertEquals(midnight, credited.single().qualification)
            val (tail, skipped) = repo.songTimeline(play.songId, Window(midnight + 61000, now), now)
            assertEquals(0L, tail.totalPlayCount)
            assertEquals(2000L, tail.totalDurationMs)
            assertEquals(2000L, skipped.single().durationMs)
            assertEquals(null, skipped.single().qualification)
            assertEquals(3000L to 1L, repo.widgetValues(1, 3, now))
            assertEquals(8000L to 2L, repo.widgetValues(2, 2, now))
            assertEquals(8000L to 1L, repo.widgetValues(0, 3, now))
            val later = now + 10 * 86400000L
            val closed = repo.loadSummary(StatsTimeRange.ALL_TIME, later)
            assertEquals(8000L, closed.totalDurationMs)
            assertEquals(1L, closed.totalPlayCount)
            assertEquals(yesterday, repo.calendar(day.minusDays(1), day, now))
            assertEquals(week, repo.loadSummary(StatsTimeRange.WEEK, now))
            assertEquals(today, repo.loadSummary(StatsTimeRange.TODAY, now))
            assertEquals(0, db.listeningStatsDao().getSpanCount())
            assertFalse(context.filesDir.resolve("playback_history.json").exists())
            for ((query, index) in listOf(DURATION_QUERY to "index_personal_listen_deltas_day_startMs",
                    PLAY_QUERY to "index_personal_listens_qualifiedDay")) {
                db.openHelper.readableDatabase.query("EXPLAIN QUERY PLAN $query", arrayOf<Any>("2025-03-08", "2025-03-09", 2)).use {
                    val plan = buildList { while (it.moveToNext()) add(it.getString(3)) }
                    assertTrue(plan.toString(), plan.any { line -> index in line })
                }
            }
        }
    }

    @Test fun warmDailyIndexClipsTheFirstPartialDay() = runBlocking {
        fixture { db ->
            val zone = java.time.ZoneId.of("UTC")
            val day = 1735689600000L
            val next = day + 86400000L
            context.filesDir.resolve("playback_history.json").writeText(
                """[{"songId":"past","startTimestamp":${day + 1000},"timestamp":${day + 5000},"durationMs":4000},
                    {"songId":"crosses","startTimestamp":${day + 8000},"timestamp":${day + 12000},"durationMs":4000},
                    {"songId":"next","startTimestamp":${next + 1000},"timestamp":${next + 5000},"durationMs":4000}]"""
            )
            val store = StatsStore(context, db, zone)
            val now = next + 86400000L
            val window = Window(day + 10000, now)
            suspend fun assertWindow() {
                val summary = store.read(window).reduce(window, now)
                assertEquals(HistoryTotal(2, 6000), HistoryTotal(summary.totalPlayCount, summary.totalDurationMs))
                assertEquals(mapOf("crosses" to 2000L, "next" to 4000L),
                    summary.topSongs.associate { it.songId to it.totalDurationMs })
            }
            assertWindow()
            val lifetime = Window(null, now)
            val all = store.read(lifetime).reduce(lifetime, now)
            assertEquals(HistoryTotal(3, 12000), HistoryTotal(all.totalPlayCount, all.totalDurationMs))
            assertWindow()
        }
    }

    @Test fun songHistoryAndDetailsResolveTheSameExternalKey() = runBlocking {
        fixture { db ->
            val zone = java.time.ZoneId.of("UTC")
            val meter = ListeningMeter("fixture", zone)
            val item = ListeningItem("slot", "external", "clip")
            val start = 1735689600000L
            val changes = meter.sample(1, item, true, 0, start) +
                meter.sample(1, null, false, 5000, start + 5000)
            db.listeningDao().commit(changes)
            val repo = PlaybackStatsRepository(StatsStore(context, db, zone))
            val now = start + 6000
            val detail = checkNotNull(repo.getSongPlaybackStats("clip", nowMillis = now))
            assertEquals("external/clip", detail.songId)
            assertEquals(5000L, detail.totalDurationMs)
            val play = repo.history("clip", now).single()
            assertEquals(detail.songId, play.songId)
            assertEquals(changes.first().listen.token, play.token)
            assertEquals(5000L, play.durationMs)
            assertEquals(start + 5000, play.qualification)
            assertEquals(listOf(play), repo.history(detail.songId, now))
        }
    }

    @Test fun exactAttributionRejectsEqualTotalSwapAndSurvivesRestore() = runBlocking {
        fixture { db ->
            val zone = java.time.ZoneId.of("UTC")
            val day = java.time.LocalDate.of(2025, 1, 1)
            val midnight = 1735689600000L
            val tomorrow = midnight + 86400000L
            val now = tomorrow + 20000L
            val a = "local_a"
            val b = "local_b"
            val sql = db.openHelper.writableDatabase
            for ((id, artist) in listOf(a to "One", b to "Two")) {
                sql.execSQL("""INSERT INTO songs (id,title,artist,album,albumId,duration,uri,trackNumber,year,
                    dateAdded,dateModified,discNumber) VALUES (?,?,?,'Same',?,4000,?,1,2020,1,2,1)""",
                    arrayOf(id, id, artist, id, "content://fixture/$id"))
            }
            val lineage = snapshotSourceId(context)
            for (song in db.songDao().storedSongs()) {
                db.recordingDao().insert(listOf(Recording(song, 1, 1, "test", "active", 1, 1)))
                val evidence = AssetEvidence(lineage, "media", "primary", "v", song.id,
                    song.uri, null, 1, 1, 1024, 1, 1, song.id, "a".repeat(64))
                db.recordingDao().bind(listOf(AssetBinding(song.id, 1, evidence, midnight - 10000, null, true)))
            }
            val duplicate = """{"songId":"$a","timestamp":${midnight + 2000},"durationMs":4000,"artistName":"One"}"""
            val json = """[$duplicate,$duplicate,
                {"songId":"$b","timestamp":${midnight + 5000},"durationMs":4000,"artistName":"Two"},
                {"songId":"gone","timestamp":${tomorrow + 10000},"durationMs":4000,"artistName":"Deleted"},
                {"songId":"gone","timestamp":null,"durationMs":750}]"""
            context.filesDir.resolve("playback_history.json").writeText(json)
            sql.execSQL("""INSERT INTO listening_spans VALUES
                (17,?,NULL,'One',NULL,NULL,?,?,4000,0),
                (18,'gone',NULL,'Other',NULL,NULL,?,?,900,0)""",
                arrayOf<Any>(a, midnight - 2000, midnight + 2000, tomorrow + 20000, tomorrow + 20900))
            sql.execSQL("INSERT INTO song_engagements VALUES ('gone',1000,9007199254740993,1,0)")
            context.getSharedPreferences("rhythm_preferences", 0).edit()
                .putString("song_play_counts", """{"$a":1000}""").commit()
            checkHistory(context, db, now, zone.id)

            sql.execSQL("""CREATE TRIGGER swap_origins AFTER INSERT ON personal_occurrences
                WHEN new.batch='cutover' AND new.recordingId IN ('local_a','local_b')
                BEGIN UPDATE personal_occurrences SET recordingId=CASE new.recordingId
                    WHEN 'local_a' THEN 'local_b' ELSE 'local_a' END
                    WHERE batch=new.batch AND token=new.token; END""")
            fun reader() = PlaybackStatsRepository(StatsStore(context, db, zone))
            assertTrue(runCatching { reader().activate() }.isFailure)
            assertEquals(listOf("library"), db.historyDao().batches().map { it.batch })
            sql.execSQL("DROP TRIGGER swap_origins")
            val repo = reader()
            repo.activate()

            fun credits(summary: PlaybackStatsRepository.PlaybackStatsSummary) =
                summary.topArtists.associate { it.artist to HistoryTotal(it.playCount, it.totalDurationMs) }
            suspend fun checkVectors(reader: PlaybackStatsRepository, first: String, second: String) {
                val all = reader.loadSummary(StatsTimeRange.ALL_TIME, now)
                assertEquals(HistoryTotal(3, 11000), HistoryTotal(all.totalPlayCount, all.totalDurationMs))
                assertEquals(mapOf(a to HistoryTotal(1, 4000), b to HistoryTotal(1, 4000), "gone" to HistoryTotal(1, 4000)),
                    all.topSongs.associate { it.songId to HistoryTotal(it.playCount, it.totalDurationMs) })
                assertFalse(all.topSongs.single { it.songId == "gone" }.available)
                assertEquals(listOf(HistoryTotal(1, 2000), HistoryTotal(2, 5000), HistoryTotal(1, 4000)),
                    all.daily.map { HistoryTotal(it.playCount, it.totalDurationMs) })
                assertEquals(mapOf(first to HistoryTotal(1, 2000)),
                    credits(reader.calendar(day.minusDays(1), day, now)))
                assertEquals(mapOf(first to HistoryTotal(1, 2000), second to HistoryTotal(1, 4000)),
                    credits(reader.calendar(day, day.plusDays(1), now)))
                assertEquals(mapOf("Deleted" to HistoryTotal(1, 4000)),
                    credits(reader.calendar(day.plusDays(1), day.plusDays(2), now)))
                assertEquals(998L, all.balances.single { it.subject == a }.undatedPlays)
                val gap = all.balances.single { it.subject == "gone" }
                assertEquals(999L, gap.undatedPlays)
                assertEquals(9007199254740093L, gap.undatedMs)
                assertTrue(all.incomplete)
            }
            suspend fun checkSources(room: RhythmDatabase) {
                val report = HistoryIndex(room).reports().single { it.batch.batch == "cutover" }
                assertEquals(lineage, report.batch.lineage)
                assertEquals(listOf(Triple(0L, 0L, a), Triple(1L, null, a), Triple(2L, null, b),
                    Triple(3L, null, null), Triple(4L, null, null)),
                    report.occurrences.filter { it.jsonOrdinal != null }.map { Triple(it.jsonOrdinal, it.spanOrdinal, it.recordingId) })
                assertEquals(1, report.roomOnly)
                assertEquals(5L, report.json.count)
                assertEquals(16750L, report.json.ms)
                assertEquals(2L, report.spans.count)
                assertEquals(4900L, report.spans.ms)
                assertEquals(report.rows.first { it.store == "json" && it.ordinal == 0L }.digest,
                    report.rows.first { it.store == "json" && it.ordinal == 1L }.digest)
                assertEquals(null, report.occurrences.single { it.jsonOrdinal == 4L }.timestamp)
                room.openHelper.readableDatabase.query("SELECT * FROM pending_scrobbles").use {
                    assertEquals(0, it.count)
                }
            }
            checkVectors(repo, "One", "Two")
            checkSources(db)
            val before = repo.loadSummary(StatsTimeRange.ALL_TIME, now)
            val original = db.recordingDao().recording(a)!!
            assertTrue(db.reviseCredits(settings, a, 1, Credits(original.song).copy(artist = "Two")))
            val other = db.recordingDao().recording(b)!!
            assertTrue(db.reviseCredits(settings, b, 1, Credits(other.song).copy(artist = "One")))
            val swapped = repo.loadSummary(StatsTimeRange.ALL_TIME, now)
            assertEquals(credits(before), credits(swapped))
            assertEquals(before.totalDurationMs, swapped.totalDurationMs)
            assertEquals(before.totalPlayCount, swapped.totalPlayCount)
            assertEquals(before.daily, swapped.daily)
            assertTrue(runCatching { checkVectors(repo, "One", "Two") }.exceptionOrNull() is AssertionError)
            checkVectors(repo, "Two", "One")
            checkSources(db)

            val copy = BackupRestoreManager(context, settings, db)
                .exportSnapshot(temp.newFolder("attribution"), password, repo) { null }
            blank("attribution-replay") { target, previous ->
                var active: String? = null
                repeat(2) {
                    RestoreSession(target, previous).use { session ->
                        copy.file.inputStream().use { session.restore(it, password) }
                        if (it == 0) active = checkNotNull(session.state().active)
                        assertEquals(active, session.state().active)
                        session.selected { scope, restored ->
                            val restoredRepo = PlaybackStatsRepository(StatsStore(scope, restored, zone))
                            checkVectors(restoredRepo, "Two", "One")
                            checkSources(restored)
                            assertEquals(json, scope.filesDir.resolve("playback_history.json").readText())
                        }
                    }
                }
                RestoreSession(target, previous).use { session ->
                    session.rollback()
                    assertEquals(null, session.state().active)
                }
                assertTrue(previous.historyDao().batches().isEmpty())
            }
            assertTrue(db.undoCredits(settings, a, 2))
            assertTrue(db.undoCredits(settings, b, 2))
            checkVectors(repo, "One", "Two")
        }
    }

    @Test fun concurrentLiveCommitsRebuildWithoutRewritingDamagedEvidence() = runBlocking {
        fixture { db ->
            val zone = java.time.ZoneId.of("UTC")
            fun reader() = PlaybackStatsRepository(StatsStore(context, db, zone))
            val file = context.filesDir.resolve("playback_history.json")
            val recovery = context.filesDir.resolve("playback_history.json.tmp")
            file.writeText("[broken")
            recovery.writeText("[unverified")
            val repo = reader()
            assertTrue(runCatching { repo.activate() }.isFailure)
            assertTrue(db.historyDao().batches().isEmpty())
            assertEquals("[broken", file.readText())
            val prior = """[{"songId":"old","timestamp":86402000,"durationMs":4000,"future":9007199254740993}]"""
            file.writeText(prior)
            val now = 5 * 86400000L
            val first = repo.loadSummary(StatsTimeRange.ALL_TIME, now)
            assertEquals(1L, first.totalPlayCount)
            assertEquals(listOf(1L, 1L, 0L, 0L, 0L), first.daily.map { it.playCount })
            coroutineScope {
                repeat(10) { group ->
                    launch(Dispatchers.IO) {
                        val meter = ListeningMeter("test", zone)
                        val changes = (0 until 50).flatMap { i ->
                            val id = group * 50 + i
                            val start = 2 * 86400000L + id * 7000
                            meter.sample(1, ListeningItem("$id", "external", "$id"), true, start, start) +
                                meter.sample(1, null, false, start + 5000, start + 5000)
                        }
                        db.listeningDao().commit(changes)
                        assertTrue(db.listeningDao().commit(changes).isEmpty())
                    }
                }
            }
            val result = repo.loadSummary(StatsTimeRange.ALL_TIME, now)
            assertEquals(501L, result.totalPlayCount)
            assertEquals(2504000L, result.totalDurationMs)
            assertEquals(2L, result.totalSessions)
            assertEquals(result, reader().loadSummary(StatsTimeRange.ALL_TIME, now))
            assertEquals(result, repo.loadSummary(StatsTimeRange.ALL_TIME, now))
            val second = java.time.LocalDate.ofEpochDay(1)
            assertEquals(1L, repo.calendar(second, second.plusDays(1), now).totalPlayCount)
            assertEquals(2000L, repo.calendar(second, second.plusDays(1), now).totalDurationMs)
            val (current, previous) = repo.comparison(StatsTimeRange.TODAY, now + 1)
            assertEquals(current.revision, previous!!.revision)
            assertEquals(0L, previous.totalDurationMs)
            assertEquals(prior, file.readText())
            assertEquals("[unverified", recovery.readText())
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
            val start = java.time.LocalDate.of(2021, 1, 1)
            val daily = (0L..208L).associate { day ->
                val count = if (day == 208L) 9L else 24L
                start.plusDays(day) to HistoryTotal(count, count * 4000)
            }
            assertEquals(daily, result.daily())
            assertEquals(daily, result.daily("deleted"))
            assertEquals(0, db.listeningStatsDao().getSpanCount())
            assertEquals("[]", historyFile.readText())
            historyFile.writeText(original)
            val repo = PlaybackStatsRepository(StatsStore(context, db, java.time.ZoneId.of("UTC")))
            val now = 1700000000000L
            repeat(2) {
                val summary = repo.loadSummary(StatsTimeRange.ALL_TIME, now)
                assertEquals(HistoryTotal(5001, 20004000), HistoryTotal(summary.totalPlayCount, summary.totalDurationMs))
                assertEquals(daily, summary.daily.filter { it.playCount != 0L }
                    .associate { java.time.LocalDate.parse(it.label) to HistoryTotal(it.playCount, it.totalDurationMs) })
            }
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
                        assertEquals(20, sql.version)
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

    @Test fun providerConsentAndKeystoreSecretsAreInstallationLocal() = runBlocking {
        fixture { db ->
            val legacy = context.getSharedPreferences("rhythm_preferences", 0)
            check(legacy.edit().putBoolean("lrclib_api_enabled", true).commit())
            val source = AppSettings(context, setup = true)
            assertFalse(source.lrclibApiEnabled.value)
            source.setLrcLibApiEnabled(true)
            source.providers.set(ProviderSettings.ITUNES, true)
            val acoust = listOf(ProviderSettings.ACOUSTID_APP, ProviderSettings.ACOUSTID_USER)
            assertFalse(ProviderSettings.ACOUSTID in source.providers.choices.value)
            source.providers.set(ProviderSettings.ACOUSTID, true)
            for (name in acoust) {
                assertTrue(source.providers.saveCredential(name, "synthetic-$name"))
                assertTrue(source.providers.prefs.getString(name, null)!!.startsWith("enc:v1:"))
            }
            val key = ProviderSettings.YOUTUBE_KEY
            assertTrue(source.providers.saveCredential(key, "synthetic-key"))
            val encrypted = source.providers.prefs.getString(key, null)!!
            assertTrue(encrypted.startsWith("enc:v1:"))
            assertFalse(encrypted.contains("synthetic-key"))
            val reopened = AppSettings(context, setup = true)
            assertTrue(reopened.lrclibApiEnabled.value)
            assertTrue(ProviderSettings.ITUNES in reopened.providers.choices.value)
            assertTrue(ProviderSettings.ACOUSTID in reopened.providers.choices.value)
            for (name in acoust) assertEquals("synthetic-$name", reopened.providers.credential(name))
            assertEquals("synthetic-key", reopened.providers.credential(key))
            val copy = BackupRestoreManager(context, source, db)
                .exportSnapshot(temp.newFolder("provider"), password, null) { null }
            val data = replay(copy.file)
            assertFalse(data.keys.any { it.contains("provider_access") })
            assertFalse(data.values.any { it.toString("UTF-8").contains(encrypted) })
            for (name in acoust) {
                val stored = source.providers.prefs.getString(name, null)!!
                assertFalse(data.values.any { it.toString("UTF-8").contains(stored) || it.toString("UTF-8").contains("synthetic-$name") })
            }
            blank("recipient") { target, previous ->
                RestoreSession(target, previous).use { session ->
                    copy.file.inputStream().use { session.restore(it, password) }
                    session.selected { scope, _ ->
                        val recipient = AppSettings(scope, setup = true)
                        assertFalse(recipient.lrclibApiEnabled.value)
                        assertTrue(recipient.providers.choices.value.isEmpty())
                        assertEquals("", recipient.providers.credential(key))
                        for (name in acoust) assertEquals("", recipient.providers.credential(name))
                    }
                }
            }
            source.setLrcLibApiEnabled(false)
            assertTrue(source.providers.saveCredential(key, ""))
            assertFalse(AppSettings(context, setup = true).lrclibApiEnabled.value)
            assertEquals("", reopened.providers.credential(key))
            for (name in acoust) {
                assertTrue(source.providers.saveCredential(name, ""))
                assertEquals("", reopened.providers.credential(name))
            }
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
            val zone = java.time.ZoneId.of("UTC")
            val stats = PlaybackStatsRepository(StatsStore(context, db, zone))
            val meter = ListeningMeter("test", zone)
            val writer = ListeningWriter(db, null, prepare = { stats.activate() }) { error("capture failed") }
            try {
                fun play(id: String, start: Long) {
                    writer.offer(meter.sample(1, ListeningItem(id, "external", id), true, start, start))
                    writer.offer(meter.sample(1, null, false, start + 5000, start + 5000))
                }
                play("before", 10000L)
                writer.barrier().await()
                val first = manager.exportSnapshot(directory, password, stats) {
                    play("after", 20000L)
                    JsonObject().apply { addProperty("elapsedMs", 1234) }
                }
                writer.barrier().await()
                val hash = BackupArchive.sha256Hex(first.file.readBytes())
                val firstCheckpoint = replay(first.file).getValue("recorder/boundary").toString("UTF-8")
                assertEquals(1234, JSONObject(firstCheckpoint).getInt("elapsedMs"))
                val next = manager.exportSnapshot(directory, password, stats) { null }
                fun ids(file: File): List<String> {
                    val contents = replay(file)
                    assertTrue("files/playback_history.json" !in contents)
                    assertTrue(contents.rows("room/listening_spans").none())
                    assertTrue(contents.rows("room/song_engagements").none())
                    return contents.rows("room/personal_listens").sortedBy { it.getLong("startedMs") }
                        .map { it.getString("mediaId") }.toList()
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
                writer.close()
                writer.finished.await()
            }
        }
    }

    @Test fun pickerDestinationIsReopenedAndNeverOverwritten() = runBlocking {
        fixture { db ->
            val original = """[{"songId":"gone","timestamp":10,"durationMs":1,"extra":"زبان"}]"""
            File(temp.root, "playback_history.json").writeText(original)
            val zone = java.time.ZoneId.of("UTC")
            val stats = PlaybackStatsRepository(StatsStore(context, db, zone))
            stats.activate()
            val meter = ListeningMeter("test", zone)
            db.listeningDao().commit(meter.sample(1, ListeningItem("slot", "external", "new"), true, 0, 12000))
            db.listeningDao().commit(meter.sample(1, null, false, 8000, 20000))
            val manager = BackupRestoreManager(context, settings, db)
            val destination = temp.newFile("picker.rhythm-personal")
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.provider", destination)
            temp.newFolder("cache")
            val report = manager.exportSnapshot(uri, password, stats) { null }
            val bytes = destination.readBytes()
            assertEquals(original, replay(destination).getValue("files/playback_history.json").toString("UTF-8"))
            assertEquals(0L, report.entries.getValue("room/listening_spans").count)
            assertEquals(1L, report.entries.getValue("room/personal_listens").count)
            assertEquals(2L, stats.loadSummary(StatsTimeRange.ALL_TIME).totalPlayCount)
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
        }
    }

    @Test fun unsupportedSchemaMissingTableAndSymlinksNeverPublish() = runBlocking {
        fixture { db ->
            val sql = db.openHelper.writableDatabase
            val directory = temp.newFolder("blocked")
            val manager = BackupRestoreManager(context, settings, db)
            sql.seed(1)
            val before = RoomEvidence.inspect(sql) { _, _ -> }
            assertEquals(20, before.version)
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
