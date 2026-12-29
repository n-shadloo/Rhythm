package chromahub.rhythm.app.core.domain.scan

import android.content.Context
import androidx.core.net.toUri
import android.os.SystemClock
import androidx.annotation.Keep
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.backup.indexArtists
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.features.local.data.database.Favorite
import chromahub.rhythm.app.features.local.data.database.HistoryBalance
import chromahub.rhythm.app.features.local.data.database.PlaybackCheckpoint
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.SavedLink
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistSongEntity
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject
import chromahub.rhythm.app.features.local.data.database.entity.toEntity
import chromahub.rhythm.app.features.local.data.repository.PlaylistStore
import chromahub.rhythm.app.features.local.data.repository.SavedLibrary
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder.DuplicateGroup
import chromahub.rhythm.app.infrastructure.service.player.AudioLeases
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.repository.StatsStore
import chromahub.rhythm.app.shared.data.repository.Window
import chromahub.rhythm.app.shared.data.repository.historyHash
import chromahub.rhythm.app.util.AudioQualityDetector
import com.google.gson.Gson
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

@Keep
internal data class MergeList(
    val name: String, val revision: Long, val members: List<String>, val positions: List<Int>
)

@Keep
internal data class MergeReceipt(
    val incumbent: String, val preferred: String, val acceptedAt: Long, val evidence: String,
    val plays: Map<String, Long>, val durations: Map<String, Long>, val libraryPlays: Long, val libraryMs: Long,
    val playlists: Map<String, MergeList>, val slots: Map<String, String>,
    val favorites: List<String>, val occurrences: Map<String, String>
)

internal data class MergeImpact(
    val counts: Map<String, Pair<Long, Long>>, val libraryPlays: Long, val libraryMs: Long,
    val proof: String, val playlists: Map<String, MergeList>, val favorites: List<String>,
    val checkpoint: PlaybackCheckpoint, val details: Map<String, String>, val conflict: String?
) {
    val ids get() = counts.keys
    val shared get() = playlists.filterValues { list -> list.members.count { it in ids } > 1 }
    val occurrences get() = checkpoint.payload?.let(SavedQueue::decode)?.slots.orEmpty()
        .filter { it.id in ids }.associate { it.token to it.id }
}

internal class MergePreview(
    val group: DuplicateGroup, val impact: MergeImpact, val expires: Long
) {
    private val open = AtomicBoolean(true)
    fun cancel() = open.set(false)
    fun consume() = check(open.compareAndSet(true, false))
}

/** Only source-labelled, completely explained counters can accompany a merge.
 * Never add counters to the dated facts or sum mirrors from two stores. */
internal fun balanceConflict(lineage: String?, rows: List<HistoryBalance>): Boolean =
    rows.isNotEmpty() && (lineage.isNullOrBlank() || rows.any {
        it.batch != "cutover" || it.plays == null && it.durationMs == null ||
            it.plays != null && it.undatedPlays != 0L || it.durationMs != null && it.undatedMs != 0L
    } || rows.groupBy { it.subject }.values.any { sources ->
        sources.mapNotNull { it.plays }.distinct().size > 1 ||
            sources.mapNotNull { it.durationMs }.distinct().size > 1
    })

/** The ledger always keeps its original keys and binding versions. A verified
 * journal entry supplies the reversible projection, never file-write authority. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class DuplicateReview(
    private val context: Context, private val db: RhythmDatabase, private val settings: AppSettings,
    zone: ZoneId, private val inventory: MediaInventory = MediaInventory(context),
    private val elapsed: () -> Long = SystemClock::elapsedRealtime
) {
    private val catalog = db.recordingDao()
    private val work = db.workDao()
    private val saved = db.savedStateDao()
    private val library = SavedLibrary(context, settings, db)
    private val store = PlaylistStore(db)
    private val stats = StatsStore(context, db, zone)
    private val gson = Gson()

    suspend fun preview(group: DuplicateGroup): MergePreview {
        require(group.comparison.equivalent && AudioQualityDetector.compare(group.copies) == group.comparison)
        library.load()
        stats.activate()
        val before = db.withTransaction { impact(group) }
        return MergePreview(group, before, elapsed() + 300_000)
    }

    private suspend fun impact(group: DuplicateGroup): MergeImpact {
        val ids = group.copies.map { it.id }.toSet()
        check(ids.size == group.copies.size && work.merges().none { it.subject in ids })
        val now = System.currentTimeMillis()
        val period = Window(null, now)
        val frame = stats.read(period, raw = true)
        val total = frame.reduce(period, now)
        val songs = total.topSongs.associateBy { it.songId }
        val amounts = ids.associateWith { id ->
            (songs[id]?.playCount ?: 0L) to (songs[id]?.totalDurationMs ?: 0L)
        }
        val balances = frame.balances.filter { it.subject in ids }
        val lineage = db.historyDao().batches().single { it.batch == "cutover" }.lineage
        val ambiguous = db.historyDao().occurrences("cutover").any {
            it.originalId in ids && (it.recordingId != it.originalId || it.segment == null)
        } || frame.entries.any { entry -> entry.songId.substringAfter('/') in ids &&
            (entry.songId.startsWith("legacy/") || entry.songId.startsWith("unbound/")) }
        val rules = db.transitionRuleDao().getAllRules()
        val details = linkedMapOf<String, String>()
        val evidence = mutableListOf<Any>(frame.revision, balances)
        for (copy in group.copies) {
            val id = copy.id
            val row = checkNotNull(catalog.recording(id))
            val binding = checkNotNull(copy.binding)
            check(row.status == "active" && row.revision == copy.revision && row.song == copy.song.toEntity() &&
                catalog.binding(id) == binding && work.owner(id) == null && work.deleting(id) == 0)
            val bookmarks = db.audioBookmarkDao().getBookmarksForSong(id)
            val transitions = rules.filter { it.fromSongId == id || it.toSongId == id || it.scopeId == id }
            val lyrics = work.lyrics(id).firstOrNull()
            val choice = settings.getSongLyricsPreference(id)
            val custom = settings.getSongCustomLrcFile(id)
            val sidecars = settings.sidecars(row.song)
            val locks = db.lockedFields(id)
            evidence.add(listOf(row, binding, bookmarks, transitions, lyrics?.digest, lyrics?.offsetMs,
                choice, custom, sidecars, locks, copy.tags, copy.audio?.pcm, copy.confirmedEdition))
            details[id] = buildList {
                if (locks.isNotEmpty()) add("Protected fields: ${locks.joinToString()}")
                if (bookmarks.isNotEmpty()) add("Bookmarks: ${bookmarks.joinToString { "${it.positionMs} ms" }}")
                if (transitions.isNotEmpty()) add("${transitions.size} transition rules")
                if (row.song.artworkUri != null) add("Artwork")
                if (lyrics != null) add("Lyrics revision ${lyrics.revision}, offset ${lyrics.offsetMs} ms")
                if (sidecars.isNotEmpty()) add("Local sidecars")
                if (choice != null) add(choice)
                if (custom != null) add(custom)
            }.joinToString(" · ")
        }
        val lists = ids.flatMap { db.playlistDao().linksTo(it) }.map { it.playlistId }.distinct()
            .associateWith { id ->
                val members = db.playlistDao().members(id)
                val parent = checkNotNull(db.playlistDao().getPlaylistById(id))
                evidence.add(db.playlistState().documents(id))
                MergeList(parent.name, store.revision(id), members.map { it.songId }, members.map { it.orderIndex })
            }
        val checkpoint = checkNotNull(saved.checkpoint())
        val queue = checkpoint.payload?.let(SavedQueue::decode)
        val conflict = when {
            ambiguous || balanceConflict(lineage, balances) -> "Unresolved history or counters. Keep separate for review."
            queue?.filters != null && queue.slots.any { it.id in ids } ->
                "Finish the filtered queue before combining these songs."
            else -> null
        }
        return MergeImpact(amounts, total.totalPlayCount, total.totalDurationMs, gson.toJson(evidence).historyHash(),
            lists, saved.favorites(), checkpoint, details, conflict)
    }

    private suspend fun <T> guarded(bindings: List<AssetBinding>, action: suspend () -> T): T =
        MediaScanEngine.scanLock.withLock {
            val locators = bindings.associate { it.recordingId to it.asset.locator }
            RecordingJournal.locked(locators.keys) {
                for (binding in bindings) {
                    val asset = binding.asset
                    check(asset.installation == snapshotSourceId(context) && inventory.current(asset))
                    val (digest, key) = inventory.fingerprint(asset.locator.toUri(), asset.size)
                    check(digest == asset.sha256 && key != null && key == asset.fileKey)
                }
                AudioLeases.exclusive(locators) {
                    db.withTransaction {
                        check(bindings.all { inventory.current(it.asset) })
                        action()
                    }
                }
            }
        }

    suspend fun approve(
        preview: MergePreview, preferred: String, slots: Map<String, String>, keepIncumbentDetails: Boolean
    ): String {
        preview.consume()
        val group = preview.group
        val before = preview.impact
        val ids = before.ids
        val incumbent = group.copies.first().id
        require(keepIncumbentDetails && before.conflict == null && preferred in ids &&
            (group.recommendedKeepId ?: preferred) == preferred)
        require(slots.keys == before.shared.keys && slots.all { (key, id) ->
            id in ids && id in before.shared.getValue(key).members
        })
        val bindings = group.copies.map { checkNotNull(it.binding) }
        val op = "merge/${UUID.randomUUID()}"
        guarded(bindings) {
            check(impact(group) == before && elapsed() < preview.expires)
            val now = System.currentTimeMillis()
            val receipt = MergeReceipt(incumbent, preferred, now, before.proof, before.counts.mapValues { it.value.first },
                before.counts.mapValues { it.value.second }, before.libraryPlays, before.libraryMs,
                before.playlists, slots, before.favorites, before.occurrences)
            val data = gson.toJson(receipt)
            val digest = data.historyHash()
            val records = bindings.map { checkNotNull(catalog.recording(it.recordingId)) }
            work.insert(RecordingWork(op, "merge-v1", snapshotSourceId(context), incumbent, "verified", digest))
            work.enroll(records.zip(bindings) { row, binding ->
                WorkSubject(op, row.song.id, row.revision, row.metadataRevision, binding.version)
            })
            // Split on byte-safe boundaries even for supplementary characters in playlist names.
            val parts = mutableListOf<SavedLink>()
            var start = 0
            while (start < data.length) {
                var end = minOf(data.length, start + 64000)
                if (end < data.length && data[end - 1].isHighSurrogate()) end--
                parts.add(SavedLink(op, parts.size, null, data.substring(start, end)))
                start = end
            }
            saved.preserve(parts)
            work.attach(listOf(WorkEffect(op, "receipt", digest, "verified", 1, digest)))
            for ((id, list) in before.playlists) {
                val next = list.members.mapNotNull { key -> when {
                    key !in ids -> key
                    key == (slots[id] ?: key) -> incumbent
                    else -> null
                } }
                store.replace(id, list.revision, next, touch = false)
            }
            if ("1" !in before.playlists) favorites(before.favorites.map { if (it in ids) incumbent else it }.distinct())
            queue(before.occurrences.mapValues { incumbent })
            val donors = ids - incumbent
            donors.forEach { catalog.close(it, now) }
            catalog.update(records.map { row -> row.copy(revision = row.revision + 1,
                status = if (row.song.id == incumbent) "active" else "merged") })
            db.songDao().deleteByIds(donors.toList())
            indexArtists(db, settings, db.songDao().getAllSongs())
            val period = Window(null, now)
            val after = stats.read(period, raw = true).reduce(period, now)
            check(after.totalPlayCount == before.libraryPlays && after.totalDurationMs == before.libraryMs)
            val combined = after.topSongs.singleOrNull { it.songId in ids }
            check((combined?.playCount ?: 0L) == before.counts.values.sumOf { it.first } &&
                (combined?.totalDurationMs ?: 0L) == before.counts.values.sumOf { it.second })
        }
        library.load()
        return op
    }

    private suspend fun favorites(keys: List<String>) {
        saved.clearFavorites()
        saved.insertFavorites(keys.mapIndexed { i, key -> Favorite(key, i) })
    }

    private suspend fun queue(ids: Map<String, String>) {
        if (ids.isEmpty()) return
        val current = checkNotNull(saved.checkpoint())
        val queue = current.payload?.let(SavedQueue::decode) ?: return
        val slots = queue.slots.map { it.copy(id = ids[it.token] ?: it.id) }
        if (slots != queue.slots) saved.save(current.copy(revision = current.revision + 1,
            payload = queue.copy(slots = slots).encode()))
    }

    suspend fun applied() = work.merges().distinctBy { it.operation }.associate { row ->
        row.operation to checkNotNull(catalog.recording(row.incumbent)).song.title
    }

    suspend fun undo(op: String) {
        val operation = checkNotNull(work.work(op))
        check(operation.kind == "merge-v1" && operation.state == "verified")
        val json = saved.parts(op).joinToString("")
        check(json.historyHash() == operation.consent)
        val receipt = gson.fromJson(json, MergeReceipt::class.java)
        val subjects = work.subjects(op)
        val donors = subjects.filter { it.subject != receipt.incumbent }
        val bindings = subjects.map { subject ->
            val original = checkNotNull(catalog.historicalBinding(subject.subject, subject.binding))
            val latest = checkNotNull(catalog.lastBinding(subject.subject))
            if (latest.asset != original.asset) {
                check(latest.asset.sha256 == original.asset.sha256 && latest.asset.path == original.asset.path)
                check(work.upgrades(operation.installation).any { row ->
                    row.generation == receipt.incumbent && row.state in setOf("restored", "disposed") &&
                        work.children(row.id).any { it.name == "restore/${subject.subject}" && it.state == "closed" &&
                            it.observed == latest.asset.locator && it.expected == latest.asset.sha256 }
                })
            }
            latest
        }
        guarded(bindings) {
            check(work.work(op) == operation && bindings.all { catalog.lastBinding(it.recordingId) == it })
            check(work.upgrades(operation.installation).none { it.generation == receipt.incumbent &&
                it.state !in setOf("stale", "disposed", "restored") })
            val now = System.currentTimeMillis()
            val rows = subjects.map { subject ->
                val id = subject.subject
                val record = checkNotNull(catalog.recording(id))
                check(work.owner(id) == null && work.deleting(id) == 0)
                if (id != receipt.incumbent) {
                    check(record.status == "merged" && record.revision == subject.revision + 1)
                } else {
                    val prior = bindings.single { it.recordingId == id }
                    check(record.status == "active" && catalog.binding(id)?.asset == prior.asset)
                }
                val asset = bindings.single { it.recordingId == id }.asset
                val song = if (record.song.uri == asset.locator) record.song
                    else record.song.rebindAudio(asset, settings.isLosslessArtworkActive.value)
                record.copy(song = song,
                    revision = record.revision + 1, status = "active")
            }
            work.update(operation.copy(state = "restored"))
            catalog.update(rows)
            catalog.bind(bindings.filter { it.recordingId != receipt.incumbent }.map {
                it.copy(version = it.version + 1, validFrom = now, active = true, validUntil = null)
            })
            db.songDao().upsertAll(rows.map { it.song })
            val keys = donors.mapTo(hashSetOf()) { it.subject }
            for ((id, list) in receipt.playlists) {
                if (list.members.none { it in keys }) continue
                check(store.revision(id) == list.revision + 1)
                store.replace(id, list.revision + 1, list.members, touch = false)
                if (list.positions != list.members.indices.toList()) {
                    db.playlistDao().updatePlaylistSongs(id, list.members.zip(list.positions) { key, i ->
                        PlaylistSongEntity(id, key, i)
                    })
                }
            }
            if ("1" !in receipt.playlists && receipt.favorites.any { it in keys }) {
                check(saved.favorites() == receipt.favorites.map { if (it in keys) receipt.incumbent else it }.distinct())
                favorites(receipt.favorites)
            }
            queue(receipt.occurrences)
            indexArtists(db, settings, db.songDao().getAllSongs())
        }
        library.load()
    }
}
