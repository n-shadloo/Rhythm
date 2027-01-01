package chromahub.rhythm.app.core.domain.backup

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.scan.approvedSetupSong
import chromahub.rhythm.app.core.domain.scan.enrollLookups
import chromahub.rhythm.app.core.domain.scan.sidecars
import chromahub.rhythm.app.core.domain.scan.DuplicateScan
import chromahub.rhythm.app.core.domain.scan.LocalFingerprints
import chromahub.rhythm.app.shared.data.model.LyricOutcome
import chromahub.rhythm.app.shared.data.repository.HistoryIndex
import chromahub.rhythm.app.shared.data.repository.historyHash
import com.google.gson.Gson
import chromahub.rhythm.app.core.domain.scan.MediaScanEngine
import chromahub.rhythm.app.core.domain.scan.reviewTarget
import chromahub.rhythm.app.core.domain.scan.rebindImport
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
internal class SearchBlocked(val candidate: Boolean, val rights: Boolean = false, val detail: String? = null) : Exception()
internal class SetupContinuation(val changed: Boolean = false) : Exception()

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
    internal var checkpoint = "start"
        private set

    suspend fun start(search: Boolean, keep: String? = null, budget: Int = Int.MAX_VALUE,
                      deferAnalysis: Boolean = false): SetupRun = lock.withLock {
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
        if (before?.published != null) return checkNotNull(installedRun(context))
        var run = before ?: SetupRun(installation = token, source = state.active, search = search,
            cutoff = System.currentTimeMillis(), revision = "", provider = null).also(dao::begin)
        check(run.installation == token && run.source == state.active)
        val input = revision()
        check(input.isNotEmpty())
        if (keep != null) check(run.revision == input)
        if (input != run.revision || run.enrollment != null && run.baseline == null) {
            run = run.copy(cutoff = System.currentTimeMillis(), revision = input, enrollment = null)
            dao.begin(run)
        }
        val jobs = dao.jobs().associateBy { it.name }.toMutableMap()
        var done = jobs.values.count { it.finished }
        var remaining = budget
        val deadline = android.os.SystemClock.elapsedRealtime() + 240_000
        suspend fun work(name: String, title: String? = null, receipt: () -> String? = { null }, action: suspend () -> String) {
            currentCoroutineContext().ensureActive()
            val job = jobs.getValue(name)
            if (job.finished) return
            if (remaining-- <= 0 || budget != Int.MAX_VALUE && android.os.SystemClock.elapsedRealtime() >= deadline)
                throw SetupContinuation()
            checkpoint = name.substringBefore('/')
            if (name != "verify") progress(SetupProgress(name, done, jobs.size, title))
            val result = try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val reason = if (e !is SearchBlocked) null else if (e.rights) "rights" else if (e.candidate) "review" else "offline"
                dao.settle(name, run.id, input, reason, (e as? SearchBlocked)?.detail)
                throw e
            }
            val detail = receipt()
            check(dao.settle(name, run.id, input, result, detail) == 1)
            jobs[name] = job.copy(outcome = result, detail = detail)
            done++
        }

        val target = if (run.source == null) null else RestoreGeneration(context,
            RestoreSession.directory(context).resolve(run.id).apply { mkdirs() })
        work("source", receipt = { if (deferAnalysis && target != null) "defer-analysis" else null }) {
            if (target != null) session.selected { source, _ -> source.copyLibrary(target) }
            "verified"
        }
        val deferred = target != null && jobs.getValue("source").detail == "defer-analysis"
        val scope = target ?: context
        if (target != null) check(target.root.resolve("library.db").isFile)
        val db = target?.database() ?: original
        try {
            val settings = AppSettings(scope, setup = true)
            if (settings.integrationsEnabled.value) settings.setIntegrationsEnabled(false)
            val history = HistoryIndex(db)
            val zone = java.time.ZoneId.of(run.zone)
            if (run.generated == null) {
                val existing = db.playlistDao().getAllPlaylists().map { it.id }
                run = dao.planPlaylists(run, ((2..6).map { it.toString() } - existing.toSet()).joinToString(","))
            }
            work("history") {
                if (target != null) session.selected { source, sourceDb ->
                    verifyPreservation(source, sourceDb, target, db)
                }
                checkpoint = "H2"
                checkHistory(scope, db, run.cutoff, run.zone)
                checkpoint = "H3"
                history.activate(scope, zone, run.cutoff)
                checkpoint = "H4"
                db.prepareReaders(scope, settings, run.cutoff)
                "verified"
            }
            checkpoint = "H5"
            run = dao.pin(run, db.setupBaseline(scope, run))
            val generation = "${run.id}/$input"
            work("scan") {
                MediaScanEngine(scope, db, settings).performScan(allowedFormats = settings.allowedFormats.value,
                    minimumDuration = settings.minimumDuration.value, setup = true, generation = generation)
                "verified"
            }
            val initial = db.songDao().getAllSongs().sortedBy { it.id }
            val repository = chromahub.rhythm.app.features.local.data.repository.MusicRepository(scope, db, settings)
            val inputs = db.trackInputs(settings, initial)
            val stages = listOf("audio", "quality", "identify", "review", "art", "cover", "lyrics")
            val children = initial.flatMap { song ->
                stages.map { SetupJob("$it/${song.id}", run.id, input, "scan", input = inputs.getValue(song.id)) }
            } + listOf("duplicates", "export", "queue", "effects", "lookups").map { SetupJob(it, run.id, input, "scan") }
            if (run.enrollment == null) {
                run = dao.closeEnrollment(run, children)
                jobs.clear()
                jobs.putAll(dao.jobs().associateBy { it.name })
                done = jobs.values.count { it.finished }
            }
            if (jobs.values.count { it.parent != null } != children.size ||
                children.any { jobs[it.name]?.input != it.input || it.name !in jobs }) {
                dao.begin(run.copy(enrollment = null))
                throw SetupContinuation(changed = true)
            }
            val reviews = SetupReviews(scope, db, settings, run)
            for (song in initial) {
                work("quality/${song.id}", song.title) {
                    if (deferred) return@work "deferred"
                    val binding = checkNotNull(db.recordingDao().binding(song.id))
                    if (LocalFingerprints.measure(scope, db, binding) == null) "unsupported" else "verified"
                }
                work("identify/${song.id}", song.title) {
                    "excluded"
                }
                val review = "review/${song.id}"
                work(review, song.title) { reviews.resolve(song, jobs.getValue(review), keep) }
                val current = checkNotNull(db.songDao().getSongById(song.id))
                work("audio/${song.id}", song.title) {
                    inspectAudio(scope, db, settings, current)
                    "verified"
                }
                work("art/${song.id}", song.title) {
                    inspectArtwork(scope, current)
                    "verified"
                }
                work("cover/${song.id}", song.title) {
                    val target = checkNotNull(db.reviewTarget(scope, song.id))
                    check(target.state.pending == null)
                    // Local and previously approved covers are verified. Online fronts remain rights-gated.
                    val uri = target.song.artworkUri
                    if (uri != null && uri.contains(".albumart/front/")) {
                        checkNotNull(db.recordingDao().front(uri.substringAfterLast('/'))).bytes()
                        "verified"
                    } else "excluded"
                }
                val name = "lyrics/${song.id}"
                work(name, song.title) {
                    val local = if (lookup != null) null else checkNotNull(repository.fetchLyrics(current.artist,
                        current.title, current.id, current.toSong().uri, settings.lyricsSourcePreference.value, localOnly = true))
                    when {
                        local?.hasLyrics() == true || local?.outcome == LyricOutcome.INSTRUMENTAL -> "verified"
                        local?.outcome == LyricOutcome.KEPT -> "kept"
                        local?.outcome in setOf(LyricOutcome.ERROR, LyricOutcome.ACCESS) -> error("Local lyric access")
                        !run.search -> "excluded"
                        keep == name && before?.revision == input && jobs.getValue(name).outcome in setOf("review", "offline", "rights") -> "kept"
                        else -> {
                            val candidate = try {
                                lookup?.invoke(current) ?: hasCandidate(context, run, current)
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
            val songs = db.songDao().getAllSongs().sortedBy { it.id }
            work("duplicates") {
                if (deferred) return@work "deferred"
                val groups = DuplicateScan(scope, db).scan(inputs.keys) {}
                val summary = groups.joinToString("\n") { group -> group.songs.joinToString(" · ") { it.title } }
                if (groups.isEmpty()) "verified"
                else if (keep == "duplicates" && jobs.getValue("duplicates").detail == summary) "kept"
                else throw SearchBlocked(true, detail = summary)
            }
            work("artists") {
                indexArtists(db, settings, songs)
                "verified"
            }
            work("playlists") {
                db.setupPlaylists(scope, run, songs, verifyOnly = false)
                "verified"
            }
            work("references") {
                checkReferences(scope, db)
                "verified"
            }
            work("queue") {
                db.verifyQueue(settings)
                "verified"
            }
            work("effects") {
                db.verifyEffects(scope)
                "verified"
            }
            work("export") {
                if (db.verifyDocuments(scope, settings)) "verified" else "excluded"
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
            work("lookups", receipt = { db.setupBaseline(scope, run, readers = true) }) {
                val sidecars = songs.associate { it.id to settings.sidecars(it) }
                db.withTransaction {
                    val bindings = db.recordingDao().latest().associateBy { it.recordingId }
                    db.lookups().prune()
                    db.enrollLookups(settings, songs, bindings, sidecars, refresh = false, verifiedSetup = true)
                }
                "verified"
            }
            checkpoint = "verify"
            progress(SetupProgress("verify", done, jobs.size))
            if (target != null) session.selected { source, sourceDb ->
                verifyPreservation(source, sourceDb, target, db)
            }
            history.activate(scope, zone, run.cutoff)
            db.verifyDocuments(scope, settings)
            db.setupPlaylists(scope, run, songs, verifyOnly = true)
            try {
                db.verifyAssets(scope, songs)
                check(db.trackInputs(settings, songs) == inputs)
                check(revision() == input)
            } catch (_: IllegalStateException) {
                dao.begin(run.copy(enrollment = null))
                throw SetupContinuation(changed = true)
            }
            work("verify") { "verified" }
            // Hold the sole library writer through the selection transaction. Everything
            // the player needs has already committed, including the queue and statistics.
            db.withTransaction {
                db.verifyReaders(scope, settings, songs)
                check(db.setupBaseline(scope, run) == run.baseline)
                check(db.setupBaseline(scope, run, readers = true) == jobs.getValue("lookups").detail)
                check(db.workDao().unfinished(generation) == 0 && db.lookups().unsettled() == 0)
                db.enrollLookups(settings, songs, db.recordingDao().latest().associateBy { it.recordingId },
                    songs.associate { it.id to settings.sidecars(it) }, refresh = false, verifiedSetup = true, verifyOnly = true)
                check(settings.prefs.getBoolean("initial_media_scan_completed", false))
                check(!settings.prefs.getBoolean("auto_play_on_launch", true))
                check(identity.readText() == token)
                val proof = Gson().toJson(listOf(jobs.getValue("lookups").detail, run.baseline,
                    run.enrollment, jobs.toSortedMap().mapValues { it.value.outcome })).historyHash()
                val plain = "${run.id}/${snapshotSourceId(scope)}/$proof"
                val seal = setupBox.encrypt(plain)
                check(setupBox.isEncrypted(seal) && setupBox.decrypt(seal) == plain)
                val current = revision()
                currentCoroutineContext().ensureActive()
                dao.publish(run, current, session.state().active, seal)
            }
            return checkNotNull(dao.admitted(token, run.source))
        } finally {
            if (target != null) db.close()
        }
    }

    companion object {
        private val lock = Mutex()

        // WorkManager can report cancellation before the worker has released its database.
        suspend fun awaitIdle() = lock.withLock { Unit }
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
    val lossless = AppSettings(target, setup = true).isLosslessArtworkActive.value
    for (original in sourceDb.songDao().storedSongs()) {
        val song = songs.getValue(original.id)
        val prior = sourceDb.recordingDao().metadata(original.id)?.revision ?: 0
        val before = sourceDb.recordingDao().binding(original.id)?.asset
        val after = targetDb.recordingDao().binding(original.id)?.asset
        val expected = if (before != null && after != null && before != after) {
            check(before.sha256 == after.sha256 && before.size == after.size && before.volume == after.volume &&
                before.path != null && before.path == after.path)
            original.rebindImport(after, lossless)
        } else original
        val approved = targetDb.approvedSetupSong(expected, prior)
        check(approved.copy(
            genre = approved.genre ?: song.genre,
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
    check(existing.all { actual[it.id] == it &&
        sourceDb.playlistDao().members(it.id) == targetDb.playlistDao().members(it.id) &&
        sourceDb.playlistState().revision(it.id) == targetDb.playlistState().revision(it.id) })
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
        if (table in setOf("personal_recordings", "personal_bindings", "personal_inventory", "personal_lookups")) continue
        if (table in setOf("sqlite_sequence", "playlists", "playlist_songs", "personal_playlist_versions", "songs", "songs_fts", "artists", "song_artists")) continue
        val query = "SELECT * FROM $table ORDER BY " + if (appendOnly) "rowid" else order
        old.query(query).use { before ->
            if (table in setOf("listening_spans", "song_engagements", "personal_links", "personal_checkpoint", "personal_favorites") && before.count == 0) return@use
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
