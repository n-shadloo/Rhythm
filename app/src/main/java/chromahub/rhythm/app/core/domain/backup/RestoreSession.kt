package chromahub.rhythm.app.core.domain.backup

import chromahub.rhythm.app.shared.data.repository.HistoryIndex
import android.content.Context
import android.net.Uri
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.shared.data.model.AppSettings.BackupRestoreSections
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.UUID

/**
 * Runs only on the cold recovery screen. The previous installation is never
 * overwritten. Unfinished directories are unreachable and can be inspected
 * later. Retrying always starts from immutable input, never a partial table.
 */
internal class RestoreSession(
    private val context: Context,
    private val original: RhythmDatabase,
    private val boundary: (String) -> Unit = {}
) : Closeable {
    private val directory = directory(context)
    internal val catalog = RestoreCatalog.open(context, directory)
    private val selection = catalog.selection()

    override fun close() = catalog.close()

    fun state() = selection.read() ?: RestoreState()

    private fun commit(next: RestoreState) {
        selection.write(next)
        check(state() == next)
        boundary(next.checkpoint)
    }

    private fun fresh() = RestoreGeneration(context, directory.resolve(UUID.randomUUID().toString()).apply {
        check(mkdir())
    })

    private fun verified(ref: String): RestoreGeneration {
        val (id, hash) = ref.split(':')
        val scope = RestoreGeneration(context, directory.resolve(UUID.fromString(id).toString()))
        check(scope.root.isDirectory && scope.seal() == hash)
        return scope
    }

    private suspend fun stage(scope: RestoreGeneration, password: String): Pair<String, ForkArchive.Report> {
        val input = scope.root.resolve("source")
        val sha = input.sha256()
        val report = scope.decode(input, password, boundary)
        check(input.sha256() == sha)
        boundary("decoded")
        val hash = scope.build(report, sha, boundary)
        val ref = "${scope.root.name}:$hash:$sha"
        verified(ref)
        return ref to report
    }

    private suspend fun rescue(password: String): String {
        val scope = fresh()
        commit(state().copy(pending = scope.root.name, checkpoint = "saving"))
        val copy = ForkArchive.publish(scope.root, password) {
            SnapshotCapture(context, original).capture(it, null) { null }
        }
        check(copy.file.renameTo(scope.root.resolve("source")))
        boundary("saved")
        val (ref, report) = stage(scope, password)
        check(report == copy.report)
        commit(state().copy(rescue = ref, pending = null, checkpoint = "protected"))
        return ref
    }

    suspend fun restore(uri: Uri, password: String) {
        require(uri.scheme == "content")
        checkNotNull(context.contentResolver.openInputStream(uri)).use { restore(it, password) }
    }

    suspend fun restore(input: InputStream, password: String) = lock.withLock {
        check(catalog.setup().run() == null)
        val scope = fresh()
        commit(state().copy(pending = scope.root.name, checkpoint = "copying"))
        val source = scope.root.resolve("source")
        source.outputStream().use { output ->
            val buffer = ByteArray(65536)
            var total = 0L
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                total += size
                check(total <= 36L * 1024 * 1024 * 1024 && android.os.StatFs(directory.path).availableBytes > 8 * 1024 * 1024)
                output.write(buffer, 0, size)
            }
            output.fd.sync()
        }
        boundary("copied")
        val old = state()
        val sha = source.sha256()
        if (!source.inputStream().buffered().use(ForkArchive::isSnapshot)) {
            val legacy = source.inputStream().use { BackupInspection.inspect(it, password) }
            quarantineLegacy(scope.root, legacy)
            scope.read { HistoryIndex(it).archive(legacy) }
            commit(old.copy(checkpoint = "legacy"))
            return@withLock
        }
        val active = old.active
        if (active != null && active.substringAfterLast(':') == sha) {
            verified(active)
            ForkArchive.inspect(source, password)
            commit(old.copy(pending = null, checkpoint = "active"))
            return@withLock
        }
        val (ref, report) = stage(scope, password)
        commit(old.copy(pending = ref, checkpoint = "verified"))
        val previous = old.rescue ?: rescue(password)
        val backup = verified(previous)
        // No cross-installation matching by numeric ID, title or wall time.
        // Even a newer backup from the same source may contain overlapping plays.
        if (active != null || overlaps(backup, report)) {
            commit(state().copy(pending = ref, checkpoint = "overlap"))
            return@withLock
        }
        verified(ref)
        commit(RestoreState(active = ref, rescue = previous, checkpoint = "active"))
    }

    suspend fun legacyHistory() = lock.withLock {
        val current = state()
        check(current.checkpoint == "legacy")
        val root = directory.resolve(UUID.fromString(current.pending!!).toString())
        check(root.resolve("library.db").isFile)
        val expected = "archive/${root.resolve("source").sha256()}"
        RestoreGeneration(context, root).read { db ->
            HistoryIndex(db).reports().also { check(it.single().batch.batch == expected && it.single().repairs.isEmpty()) }
        }
    }

    private fun overlaps(previous: RestoreGeneration, incoming: ForkArchive.Report): Boolean {
        val stores = SnapshotStores
        val substantive = stores.tables(18).keys - setOf("sqlite_sequence", "songs_fts")
        for (table in substantive) {
            val file = previous.root.resolve("room/$table")
            if (file.length() == 0L || file.sha256() == incoming.entries["room/$table"]?.sha256) continue
            // The first launch creates these definitions before any songs exist.
            // An edited definition or any membership is still substantive.
            if (table != "playlists" || !onlyDefaults(file)) return true
        }
        for (path in stores.history + stores.attachments + stores.EVIDENCE) {
            val root = previous.root.resolve(path)
            if (root.exists() && root.walkTopDown().any {
                it.isFile && it.sha256() != incoming.entries[it.relativeTo(previous.root).path]?.sha256
            }) return true
        }
        for (store in listOf("song_date_added_cache", "artwork_overrides")) {
            val file = previous.root.resolve("prefs/$store")
            if (file.length() > 0 && file.sha256() != incoming.entries["prefs/$store"]?.sha256) return true
        }
        val prefs = previous.getSharedPreferences("rhythm_preferences", 0).all
        val references = setOf("song_play_counts", "favorite_songs", "saved_queue", "saved_original_queue",
            "playlists", "recently_played", "song_lyrics_preferences", "song_custom_lrc_files")
        val populated = references.any { key -> key in prefs && prefs[key] !in setOf("[]", "{}") } ||
            listOf("songs_played", "listening_time").any { key -> key in prefs && prefs[key].toString() != "0" }
        return populated && previous.root.resolve("prefs/rhythm_preferences").sha256() !=
            incoming.entries["prefs/rhythm_preferences"]?.sha256
    }

    private fun onlyDefaults(file: File): Boolean {
        val defaults = mapOf("1" to "Liked", "2" to "Recently Added", "3" to "Most Played",
            "4" to "On Repeat", "5" to "Forgotten Favorites", "6" to "Recently Played")
        return file.useLines { lines ->
            lines.all {
                val row = strictObject(it)
                defaults[row["id"].asString] == row["name"].asString && row["artworkUri"].isJsonNull
            }
        }
    }

    suspend fun <T> selected(block: suspend (RestoreGeneration, RhythmDatabase) -> T): T = lock.withLock {
        val current = state()
        verified(checkNotNull(current.rescue))
        val ref = checkNotNull(current.active)
        val scope = verified(ref)
        scope.read { db ->
            check(db.openHelper.readableDatabase.version == 18)
            block(scope, db)
        }.also { verified(ref) }
    }

    suspend fun export(destination: Uri, password: String) = selected { scope, db ->
        val copy = ForkArchive.publish(directory, password) {
            SnapshotCapture(scope, db).capture(it, null) { null }
        }
        publishDocument(context, destination, password, copy)
    }

    suspend fun rollback() = lock.withLock {
        val current = state()
        current.rescue?.let { ref ->
            val backup = verified(ref)
            // Recheck the untouched original against the independently restored
            // rescue, including stores held out of the executable projections.
            val live = ForkArchive.publish(directory, UUID.randomUUID().toString()) {
                SnapshotCapture(context, original).capture(it, null) { null }
            }
            try {
                val names = listOf("room", "prefs", "files", "cache").flatMap { path ->
                    backup.root.resolve(path).walkTopDown().filter { it.isFile }.map { it.relativeTo(backup.root).path }
                }.toSet()
                check(names == live.report.entries.keys)
                for ((name, entry) in live.report.entries) check(backup.root.resolve(name).sha256() == entry.sha256)
            } finally {
                live.file.delete()
            }
        }
        val next = current.copy(active = null, pending = null, checkpoint = "original")
        catalog.runInTransaction {
            check(catalog.setup().run()?.published == null)
            catalog.setup().clearJobs()
            catalog.setup().reset()
            selection.write(next)
        }
        check(state() == next)
        boundary(next.checkpoint)
    }

    companion object {
        private val lock = Mutex()
        fun directory(context: Context) = context.noBackupFilesDir.resolve(
            if (context.applicationContext is chromahub.rhythm.app.RhythmApplication &&
                chromahub.rhythm.app.RhythmApplication.installed) "review-v1" else "restore-v1"
        )
    }
}

// Older public archives lack a complete library and a common cutoff. Keep
// selected sections by source hash and ordinal without inventing absent rows.
internal fun quarantineLegacy(
    directory: File,
    report: BackupInspection,
    sections: BackupRestoreSections = BackupRestoreSections()
) {
    val record = JsonObject().apply {
        addProperty("version", 1)
        addProperty("source", report.sourceSha256)
        addProperty("format", report.version)
        add("skipped", JsonArray().apply {
            if (!sections.includeGeneralSettings) add("general_settings")
            if (!sections.includeLibraryData) add("library_data")
            if (!sections.includeStatsAndRhythmGuard) add("stats_rhythm_guard")
        })
        add("missing", JsonArray().apply { report.missing.sorted().forEach { add(it) } })
        add("warnings", JsonArray().apply { report.warnings.sorted().forEach { add(it) } })
        add("counts", JsonObject().apply { report.counts.forEach { (name, count) -> addProperty(name, count) } })
        // Preserve legacy multiplicity and unknown fields by immutable source
        // reference. No guessed song matches, provider calls or active settings.
        add("rows", JsonObject().apply {
            val root = strictObject(report.plaintext)
            for (section in BackupInspection.arrays) {
                val raw = root[section] ?: continue
                val rows = if (raw.isJsonArray) raw.asJsonArray else com.google.gson.JsonParser.parseString(raw.asString).asJsonArray
                add(section, JsonArray().apply {
                    for (row in rows) add(BackupArchive.sha256Hex(row.toString().toByteArray()))
                })
            }
        })
    }
    val file = directory.resolve("legacy.json")
    val bytes = record.toString().toByteArray()
    val pending = File.createTempFile("legacy", ".part", directory)
    pending.outputStream().use {
        it.write(bytes)
        it.fd.sync()
    }
    check(pending.renameTo(file) && file.readBytes().contentEquals(bytes))
}
