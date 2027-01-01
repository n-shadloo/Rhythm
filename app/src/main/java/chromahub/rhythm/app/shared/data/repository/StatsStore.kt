package chromahub.rhythm.app.shared.data.repository

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.features.local.data.database.Credits
import chromahub.rhythm.app.features.local.data.database.HistoryBalance
import chromahub.rhythm.app.features.local.data.database.LIVE_POLICY
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository.PlaybackEvent
import chromahub.rhythm.app.util.ArtistSeparator
import com.google.gson.Gson
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class FrozenStats(
    val entries: List<ListeningEntry>, val tags: Map<String, Credits>, val cutoff: Long,
    val digest: String, val balances: List<HistoryBalance>, val unresolved: Int, val incomplete: Boolean
) {
    companion object {
        fun verify(report: HistoryComparison): FrozenStats {
            val cutoff = checkNotNull(report.batch.cutoff)
            val gson = Gson()
            val events = report.rows.filter { it.store == "json" }.map { gson.fromJson(it.raw, PlaybackEvent::class.java) }
            val entries = legacyEntries(events, cutoff)
            check(entries.map { HistorySegment(it.songId, it.token, it.start, it.end) }.toSet() == report.segments.toSet())
            val owners = report.occurrences.filter { it.segment != null }.groupBy { it.segment }
            val tags = mutableMapOf<String, Credits>()
            val credited = entries.map { entry ->
                val proven = owners.getValue(entry.token).all { it.recordingId == entry.songId }
                val id = if (proven || !entry.songId.startsWith("local_")) entry.songId else "legacy/${entry.songId}"
                tags.putIfAbsent(id, events[entry.token.substringAfter('/').toInt()].credits())
                entry.copy(songId = id)
            }
            val zone = ZoneId.of(checkNotNull(report.batch.zone))
            val check = StatsProjection(zone, report.batch.digest, entries.firstOrNull()?.start ?: cutoff,
                credited, tags, emptySet()).reduce(Window(null, cutoff), cutoff)
            require(HistoryTotal(check.totalPlayCount, check.totalDurationMs) == report.baseline)
            val daily = report.daily()
            require(check.daily.filter { it.totalDurationMs > 0 }.associate {
                LocalDate.parse(it.label) to HistoryTotal(it.playCount, it.totalDurationMs)
            } == daily)
            return FrozenStats(credited, tags, cutoff, report.batch.digest, report.balances, report.unresolved,
                report.roomOnly != 0 || report.json.uncertain != 0 || report.balances.any {
                    (it.plays != null && it.undatedPlays != 0L) ||
                        (it.durationMs != null && it.undatedMs != 0L)
                })
        }
    }
}

internal const val DURATION_QUERY = """SELECT d.token,d.startMs,d.durationMs,l.mediaId,l.namespace,
    l.title,l.artist,l.album,b.recordingId FROM personal_listen_deltas d
    JOIN personal_listens l ON l.token=d.token
    LEFT JOIN personal_bindings b ON b.recordingId=l.mediaId AND b.version=d.binding
    WHERE d.day BETWEEN ? AND ? AND d.durationMs>0 AND l.policy=?
    ORDER BY d.day,d.startMs"""

internal const val PLAY_QUERY = """SELECT l.token,l.qualifiedMs,l.mediaId,l.namespace,l.title,l.artist,l.album,
    b.recordingId FROM personal_listens l JOIN personal_listen_deltas d ON d.token=l.token AND d.sequence=1
    LEFT JOIN personal_bindings b ON b.recordingId=l.mediaId AND b.version=d.binding
    WHERE l.qualifiedDay BETWEEN ? AND ? AND l.policy=?"""

/** One store per database, policy and saved zone. The day index is disposable and Room
 * serializes its updates with the underlying append-only ledger. Never cache catalog labels. */
internal class StatsStore(private val context: Context, val db: RhythmDatabase, val zone: ZoneId) {
    private val lock = Mutex()
    private var frozen: FrozenStats? = null

    suspend fun activate() = lock.withLock {
        frozen ?: HistoryIndex(db).activate(context, zone, System.currentTimeMillis()).also { frozen = it }
    }

    private val completed = sortedMapOf<LocalDate, StatsDay>()
    private val original = mutableMapOf<String, Credits>()
    private var through: LocalDate? = null
    private var highWater = 0L
    private var attribution = emptyMap<String, String>()
    private var bindings = 0L
    private var earliest = Long.MAX_VALUE

    suspend fun read(window: Window, raw: Boolean = false, recent: Boolean = false,
        songId: String? = null): StatsProjection {
        require(songId == null || raw)
        val old = activate()
        return db.withTransaction {
            val job = kotlinx.coroutines.currentCoroutineContext().job
            val sql = db.openHelper.readableDatabase
            val prefs = context.getSharedPreferences("rhythm_preferences", Context.MODE_PRIVATE)
            val separators = ArtistSeparator.parseDelimiters(prefs.getString("artist_separator_delimiters",
                AppSettings.DEFAULT_ARTIST_SEPARATOR_DELIMITERS))
            fun lastRow(table: String) = sql.query("SELECT max(rowid) FROM $table").use {
                it.moveToFirst()
                it.getLong(0)
            }
            val last = lastRow("personal_listen_deltas")
            val bound = lastRow("personal_bindings")
            val merged = db.workDao().merges().associate { it.subject to it.incumbent }
            if (bound != bindings || merged != attribution) {
                attribution = merged
                completed.clear()
                through = null
                bindings = bound
            }
            if (last != highWater) {
                // A wall-clock correction can place an appended interval inside a closed day.
                sql.query("""SELECT min(d.startMs) FROM personal_listen_deltas d
                    JOIN personal_listens l ON l.token=d.token
                    WHERE d.rowid>? AND d.durationMs>0 AND l.policy=?""", arrayOf<Any>(highWater, LIVE_POLICY)).use {
                    if (it.moveToFirst() && !it.isNull(0)) {
                        earliest = minOf(earliest, it.getLong(0))
                        val changed = it.getLong(0).dateIn(zone)
                        if (through?.let { end -> changed < end } == true) {
                            completed.tailMap(changed).clear()
                            through = changed
                        }
                    }
                }
                highWater = last
            }
            val coverage = minOf(old.cutoff, old.entries.firstOrNull()?.start ?: old.cutoff, earliest)
            val first = (window.from ?: coverage).dateIn(zone)
            // Repeat and recency scores need raw occurrence ends. Keep the edge day raw, too.
            val boundary = window.until.dateIn(zone).minusDays(if (recent) 91 else 0)
            // A materialized day cannot be clipped to a partial start.
            val cached = if (raw || (window.from != null && window.from != first.start(zone))) null
                else through?.let { minOf(it, boundary) }?.takeIf { it > first }
            val slice = if (cached == null) window else window.copy(from = cached.start(zone))
            val tags = mutableMapOf<String, Credits>()
            val available = mutableSetOf<String>()
            val deleted = mutableSetOf<String>()
            val entries = old.entries.filterTo(mutableListOf()) {
                job.ensureActive()
                (songId == null || (merged[it.songId] ?: it.songId) == songId) && slice.overlaps(it.start, it.end)
            }
            // Map only after freezing the original segments. Never re-segment touching donor plays.
            for ((index, entry) in entries.withIndex()) {
                val key = merged[entry.songId] ?: entry.songId
                tags[key] = old.tags.getValue(entry.songId)
                if (key != entry.songId) entries[index] = entry.copy(songId = key)
            }
            // Restoring into another setup zone can move a date by more than one local day.
            val args = arrayOf<Any>(slice.from?.dateIn(zone)?.minusDays(2)?.toString() ?: "",
                slice.until.dateIn(zone).plusDays(2).toString(), LIVE_POLICY)
            fun android.database.Cursor.identity(offset: Int): String? {
                val id = getString(offset)
                val key = when (getString(offset + 1)) {
                    "local" -> if (isNull(offset + 5)) "unbound/$id" else merged[id] ?: id
                    "streaming" -> if (id.startsWith("local_")) "streaming/$id" else id
                    else -> "external/$id"
                }
                if (songId != null && songId != key) return null
                if (key !in tags) tags[key] = Credits(getString(offset + 2).orEmpty(), getString(offset + 3).orEmpty(),
                    getString(offset + 4).orEmpty(), "", null, null, 0, null)
                return key
            }
            sql.query(DURATION_QUERY, args).use { cursor ->
                while (cursor.moveToNext()) {
                    job.ensureActive()
                    val start = cursor.getLong(1)
                    val end = minOf(slice.until, start + cursor.getLong(2))
                    if (!slice.overlaps(start, end)) continue
                    val token = cursor.getString(0)
                    val key = cursor.identity(3) ?: continue
                    val previous = entries.lastOrNull()
                    if (previous != null && previous.token == token && previous.songId == key && previous.end == start) {
                        entries[entries.lastIndex] = previous.copy(end = end)
                    } else entries.add(ListeningEntry(token, key, start, end, false))
                }
            }
            // The five-second instant can fall exactly on the following midnight with no duration there.
            sql.query(PLAY_QUERY, args).use { cursor ->
                while (cursor.moveToNext()) {
                    job.ensureActive()
                    val at = cursor.getLong(1)
                    if (slice.contains(at)) entries.add(ListeningEntry(cursor.getString(0), cursor.identity(2) ?: continue, at, at, false, at))
                }
            }
            entries.sortBy { it.start }
            // Populate a contiguous prefix only on lifetime reads. Short requests always
            // remain bounded by their own indexed days, including on a cold start.
            val extend = !raw && window.from == null && boundary > (through ?: first)
            if (extend) {
                val closed = timing(entries, zone, slice.copy(until = boundary.start(zone)), job)
                for (day in closed.values) for (key in day.songs.keys) {
                    original.putIfAbsent(key, tags.getValue(key))
                }
                completed.putAll(closed)
                through = boundary
            }
            val split = if (extend) boundary else cached
            val days = if (split == null) emptyMap() else completed.subMap(first, split).toMap()
            for (day in days.values) for (key in day.songs.keys) tags[key] = original.getValue(key)
            val edge = split?.start(zone)
            if (edge != null) entries.removeAll { it.end <= edge && (it.qualification ?: Long.MIN_VALUE) < edge }
            val catalog = db.recordingDao()
            for (chunk in tags.keys.chunked(450)) {
                for (record in catalog.forStats(chunk)) {
                    // Only an explicitly migrated, verified recording may supply
                    // credits for an old ID. A matching provider ID is insufficient.
                    if (!record.song.id.startsWith("local_") && record.dateSource != "official_export") continue
                    tags[record.song.id] = Credits(record.song)
                    if (record.status == "active") available.add(record.song.id)
                    if (record.status == "deleted") deleted.add(record.song.id)
                }
            }
            val revision = "${old.digest}/$LIVE_POLICY/$last/$bound/${catalog.revision()}/$zone/$separators"
            val balances = if (songId == null) old.balances else old.balances.filter {
                (merged[it.subject] ?: it.subject) == songId
            }
            StatsProjection(zone, revision, coverage, entries, tags, available, balances,
                old.unresolved, old.incomplete, separators, old.cutoff, days, edge, deleted)
        }
    }
}
