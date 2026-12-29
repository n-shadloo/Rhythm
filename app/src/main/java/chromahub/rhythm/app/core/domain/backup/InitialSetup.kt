package chromahub.rhythm.app.core.domain.backup

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.scan.enrollLookups
import chromahub.rhythm.app.core.domain.scan.sidecars
import chromahub.rhythm.app.core.domain.scan.MediaScanEngine
import chromahub.rhythm.app.core.domain.scan.reviewTarget
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.shared.data.model.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

internal data class SetupProgress(val job: String, val done: Int, val total: Int, val title: String? = null)
internal class SearchBlocked(val candidate: Boolean, val rights: Boolean = false) : Exception()
internal class SetupContinuation : Exception()

// The caller owns the cold original database. No operation launches detached
// work. Recurring jobs and playback observers belong to the admitted process.
internal class InitialSetup(
    private val context: Context,
    private val original: RhythmDatabase,
    private val session: RestoreSession,
    private val revision: () -> String = { inventory(context) },
    private val lookup: (suspend (SongEntity) -> Boolean)? = null,
    private val progress: (SetupProgress) -> Unit = {}
) {
    private val dao = session.catalog.setup()

    suspend fun start(search: Boolean, keep: String? = null, budget: Int = Int.MAX_VALUE): SetupRun = lock.withLock {
        val state = session.state()
        check(state.pending == null && state.checkpoint in setOf("active", "original"))
        val before = dao.run()
        val identity = context.noBackupFilesDir.resolve("installation")
        if (!identity.exists()) {
            val pending = identity.resolveSibling("installation.pending")
            pending.outputStream().use {
                it.write(UUID.randomUUID().toString().toByteArray())
                it.fd.sync()
            }
            check(pending.renameTo(identity))
        }
        val token = UUID.fromString(identity.readText()).toString()
        if (before?.published != null) return checkNotNull(dao.admitted(token, state.active))
        var run = before ?: SetupRun(installation = token, source = state.active, search = search,
            cutoff = System.currentTimeMillis(), revision = "").also(dao::begin)
        check(run.installation == token && run.source == state.active)
        val input = revision()
        check(input.isNotEmpty())
        if (keep != null) check(run.revision == input)
        if (input != run.revision) {
            run = run.copy(cutoff = System.currentTimeMillis(), revision = input, enrollment = null)
            dao.begin(run)
        }
        val jobs = dao.jobs().associateBy { it.name }.toMutableMap()
        var done = jobs.values.count { it.finished }
        var remaining = budget
        val deadline = android.os.SystemClock.elapsedRealtime() + 240_000
        suspend fun work(name: String, title: String? = null, action: suspend () -> String) {
            currentCoroutineContext().ensureActive()
            val job = jobs.getValue(name)
            if (job.finished) return
            if (remaining-- <= 0 || budget != Int.MAX_VALUE && android.os.SystemClock.elapsedRealtime() >= deadline)
                throw SetupContinuation()
            if (name != "verify") progress(SetupProgress(name, done, jobs.size, title))
            val result = try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = if (e !is SearchBlocked) null else if (e.rights) "rights" else if (e.candidate) "review" else "offline"
                dao.settle(name, run.id, input, reason)
                throw e
            }
            check(dao.settle(name, run.id, input, result) == 1)
            done++
        }

        val target = if (run.source == null) null else RestoreGeneration(context,
            RestoreSession.directory(context).resolve(run.id).apply { mkdirs() })
        work("source") {
            if (target != null) session.selected { source, _ -> source.copyLibrary(target) }
            "verified"
        }
        val scope = target ?: context
        if (target != null) check(target.root.resolve("library.db").isFile)
        val db = target?.database() ?: original
        try {
            work("history") {
                checkHistory(scope, db, run.cutoff, run.zone)
                "verified"
            }
            val settings = AppSettings(scope, setup = true)
            val generation = "${run.id}/$input"
            work("scan") {
                MediaScanEngine(scope, db, settings).performScan(allowedFormats = settings.allowedFormats.value,
                    minimumDuration = settings.minimumDuration.value, setup = true, generation = generation)
                "verified"
            }
            val songs = db.songDao().getAllSongs().sortedBy { it.id }
            val repository = chromahub.rhythm.app.features.local.data.repository.MusicRepository(scope, db, settings)
            val stages = if (run.enrollment != null && jobs.keys.none { it.startsWith("review/") })
                listOf("audio", "art", "lyrics") else listOf("audio", "art", "review", "lyrics")
            val children = songs.flatMap { song ->
                stages.map { SetupJob("$it/${song.id}", run.id, input, "scan") }
            }
            if (run.enrollment == null) {
                run = dao.closeEnrollment(run, children)
                jobs.putAll(children.associateBy { it.name })
            }
            check(jobs.values.filter { it.parent != null }.map { it.name }.toSet() == children.map { it.name }.toSet())
            for (song in songs) {
                work("audio/${song.id}", song.title) {
                    inspectAudio(scope, db, settings, song)
                    "verified"
                }
                work("art/${song.id}", song.title) {
                    inspectArtwork(scope, song)
                    "verified"
                }
                if ("review" in stages) work("review/${song.id}", song.title) {
                    val target = checkNotNull(db.reviewTarget(scope, song.id))
                    check(target.binding != null && target.record.status == "active")
                    // No metadata or cover provider consent transfers through setup.
                    "verified"
                }
                val name = "lyrics/${song.id}"
                work(name, song.title) {
                    when {
                        lookup == null && repository.fetchLyrics(song.artist, song.title, song.id, song.toSong().uri,
                            settings.lyricsSourcePreference.value, localOnly = true)?.hasLyrics() == true -> "verified"
                        !run.search -> "excluded"
                        keep == name && before?.revision == input && jobs.getValue(name).outcome in setOf("review", "offline", "rights") -> {
                            check(db.songDao().getSongById(song.id)?.uri == song.uri)
                            "kept"
                        }
                        else -> {
                            val candidate = try {
                                lookup?.invoke(song) ?: hasCandidate(context, run, song)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: chromahub.rhythm.app.network.ProviderFailure) {
                                throw SearchBlocked(false, e.reason == chromahub.rhythm.app.network.Block.RIGHTS)
                            } catch (_: Exception) {
                                throw SearchBlocked(false)
                            }
                            if (candidate) throw SearchBlocked(true)
                            "no-match"
                        }
                    }
                }
            }
            work("artists") {
                indexArtists(db, settings, songs)
                "verified"
            }
            work("playlists") {
                preparePlaylists(db, settings, run.cutoff)
                "verified"
            }
            work("references") {
                checkReferences(scope, db)
                "verified"
            }
            work("preferences") {
                check(settings.prefs.edit()
                    .putBoolean("onboarding_completed", true)
                    .putBoolean("initial_media_scan_completed", true)
                    .putBoolean("embedded_artwork_extraction_completed", true)
                    .putBoolean("embedded_artwork_extraction_lossless_status", settings.isLosslessArtworkActive.value)
                    .putBoolean("genre_detection_completed", true)
                    .putBoolean("audio_metadata_extraction_completed", true)
                    .putBoolean("pending_full_media_rescan", false)
                    .putBoolean("integrations_enabled", false)
                    .putBoolean("auto_fetch_artwork", false)
                    .putBoolean("auto_play_on_launch", false)
                    .commit())
                "verified"
            }
            progress(SetupProgress("verify", done, jobs.size))
            // Repeat the read-only comparison even after death between the
            // last checkpoint and publication. Never repeat acknowledged effects.
            if (target != null) session.selected { source, sourceDb ->
                verifyPreservation(source, sourceDb, target, db)
            }
            chromahub.rhythm.app.shared.data.repository.HistoryIndex(db)
                .activate(scope, java.time.ZoneId.of(run.zone), run.cutoff)
            checkReferences(scope, db)
            check(db.songDao().getCount() == songs.size)
            check(settings.prefs.getBoolean("initial_media_scan_completed", false))
            check(!settings.prefs.getBoolean("auto_play_on_launch", true))
            check(identity.readText() == token)
            val current = revision()
            check(current == input)
            work("verify") {
                // Carry fresh local inspection forward. Imported evidence stays held for revalidation.
                if (target == null && !run.search && !settings.integrationsEnabled.value) {
                    val sidecars = songs.associate { it.id to settings.sidecars(it) }
                    db.withTransaction {
                        val bindings = db.recordingDao().latest().associateBy { it.recordingId }
                        db.enrollLookups(settings, songs, bindings, sidecars, refresh = false, verifiedSetup = true)
                    }
                }
                "verified"
            }
            currentCoroutineContext().ensureActive()
            check(db.workDao().unfinished(generation) == 0)
            dao.publish(run, current, session.state().active)
            return checkNotNull(dao.admitted(token, run.source))
        } finally {
            if (target != null) db.close()
        }
    }

    companion object {
        private val lock = Mutex()
    }
}

private suspend fun verifyPreservation(
    source: RestoreGeneration, sourceDb: RhythmDatabase, target: RestoreGeneration, targetDb: RhythmDatabase
) {
    for (name in listOf("files", "cache")) {
        val dir = source.root.resolve(name)
        if (dir.exists()) for (file in dir.walkTopDown().onFail { _, error -> throw error }.filter { it.isFile }) {
            check(target.root.resolve(file.relativeTo(source.root).path).sha256() == file.sha256())
        }
    }
    val songs = targetDb.songDao().storedSongs().associateBy { it.id }
    for (original in sourceDb.songDao().storedSongs()) {
        val song = songs.getValue(original.id)
        // Setup can fill missing technical fields, never replace an edit.
        check(original.copy(
            genre = original.genre ?: song.genre,
            bitrate = original.bitrate ?: song.bitrate,
            sampleRate = original.sampleRate ?: song.sampleRate,
            channels = original.channels ?: song.channels,
            codec = original.codec ?: song.codec
        ) == song)
    }
    val originalPrefs = source.getSharedPreferences("rhythm_preferences", 0).all
    val livePrefs = target.getSharedPreferences("rhythm_preferences", 0).all
    for (key in listOf("saved_queue", "saved_original_queue", "saved_queue_index", "favorite_songs",
        "songs_played", "song_play_counts", "listening_time", "song_custom_lrc_files", "song_lyrics_preferences")) {
        check(originalPrefs[key] == livePrefs[key])
    }
    val existing = sourceDb.playlistDao().getAllPlaylists()
    val actual = targetDb.playlistDao().getAllPlaylists().associateBy { it.id }
    check(existing.all { actual[it.id] == it })
    val old = sourceDb.openHelper.readableDatabase
    val live = targetDb.openHelper.readableDatabase
    // Setup may add recordings and refresh the scan baseline. It must retain
    // every prior date, owner and historical locator without reassigning them.
    val recordings = targetDb.recordingDao().recordings().associateBy { it.song.id }
    for (before in sourceDb.recordingDao().recordings()) {
        val after = recordings.getValue(before.song.id)
        check(before.originalRaw == after.originalRaw && before.originalMs == after.originalMs &&
            before.dateSource == after.dateSource && after.revision >= before.revision)
    }
    val targetBindings = targetDb.recordingDao().history().associateBy { it.recordingId to it.version }
    for (before in sourceDb.recordingDao().history()) {
        val after = targetBindings.getValue(before.recordingId to before.version)
        check(before == after || (before.active == true && after.active == null &&
            before.copy(active = null, validUntil = after.validUntil) == after))
    }
    for ((table, order) in SnapshotStores.tables(20)) {
        val appendOnly = table !in SnapshotStores.tables(14) || table in setOf("personal_operations", "personal_subjects", "personal_effects")
        if (table in setOf("personal_recordings", "personal_bindings", "personal_inventory")) continue
        if (table in setOf("sqlite_sequence", "playlists", "songs", "songs_fts", "artists", "song_artists")) continue
        val query = "SELECT * FROM $table ORDER BY " + if (appendOnly) "rowid" else order
        old.query(query).use { before ->
            if (table in setOf("listening_spans", "song_engagements") && before.count == 0) return@use
            live.query(query).use { after ->
                while (before.moveToNext()) {
                    check(after.moveToNext())
                    for (column in before.columnNames.indices) {
                        check(before.getType(column) == after.getType(column) &&
                            before.getString(column) == after.getString(column))
                    }
                }
                if (!appendOnly) check(!after.moveToNext())
            }
        }
    }
}
