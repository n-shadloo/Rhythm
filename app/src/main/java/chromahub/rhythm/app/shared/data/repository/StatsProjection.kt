package chromahub.rhythm.app.shared.data.repository

import chromahub.rhythm.app.features.local.data.database.Credits
import chromahub.rhythm.app.features.local.data.database.HistoryBalance
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository.*
import chromahub.rhythm.app.util.ArtistSeparator
import chromahub.rhythm.app.util.GenreUtils
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

internal fun Long.dateIn(zone: ZoneId): LocalDate = Instant.ofEpochMilli(this).atZone(zone).toLocalDate()
internal fun LocalDate.start(zone: ZoneId) = atStartOfDay(zone).toInstant().toEpochMilli()

internal data class Window(val from: Long?, val until: Long, val range: StatsTimeRange = StatsTimeRange.ALL_TIME) {
    fun contains(time: Long) = (from == null || time >= from) && time < until
    fun overlaps(start: Long, end: Long) = start < until && end > (from ?: Long.MIN_VALUE)
}

enum class StatsOrder { DURATION, PLAYS }

interface RankedCredit {
    val key: String
    val label: String
    val playCount: Long
    val totalDurationMs: Long
}

internal const val STATS_PAGE_SIZE = 50

fun <T> List<T>.page(index: Int): List<T> {
    require(index >= 0)
    val start = (index.toLong() * STATS_PAGE_SIZE).coerceAtMost(size.toLong()).toInt()
    return subList(start, minOf(size.toLong(), start.toLong() + STATS_PAGE_SIZE).toInt())
}

data class ListeningEntry(val token: String, val songId: String, val start: Long, val end: Long,
    val legacy: Boolean, val qualification: Long? = null)

internal fun Song.credits() = Credits(title, artist, album, albumId, albumArtist, genre, year, artworkUri?.toString())

internal fun PlaybackEvent.credits() = Credits(songTitle.orEmpty(), artistName.orEmpty(), albumName.orEmpty(),
    "", null, genre, 0, null)

/** Independent sweep of the original event rows. Same-key touching intervals were one legacy play. */
internal fun legacyEntries(events: List<PlaybackEvent>, cutoff: Long): List<ListeningEntry> {
    val result = mutableListOf<ListeningEntry>()
    val last = mutableMapOf<String, Int>()
    for ((index, event) in events.withIndex().sortedBy { it.value.startMillis() }) {
        val start = event.startMillis()
        val end = minOf(event.endMillis(), cutoff)
        if (start < 0 || start >= end || event.songId.isBlank()) continue
        val previous = last[event.songId]
        if (previous != null && result[previous].end >= start) {
            val old = result[previous]
            result[previous] = old.copy(end = maxOf(old.end, end))
        } else {
            last[event.songId] = result.size
            result.add(ListeningEntry("json/$index", event.songId, start, end, true))
        }
    }
    return result
}

internal class Amount {
    var ms = 0L
    var plays = 0L
    fun add(duration: Long, count: Long) {
        ms = Math.addExact(ms, duration)
        plays = Math.addExact(plays, count)
    }
}

internal data class Session(val start: Long, var end: Long, var ms: Long)

internal class StatsDay {
    val songs = mutableMapOf<String, Amount>()
    val continuing = mutableMapOf<String, Long>()
    val hours = LongArray(24)
    val hourPlays = LongArray(24)
    val sessions = mutableListOf<Session>()
    var ms = 0L
    var plays = 0L
    var legacyEdge = Long.MIN_VALUE

    fun elapsed(start: Long, end: Long, hour: Int) {
        val duration = end - start
        ms = Math.addExact(ms, duration)
        hours[hour] += duration
        val last = sessions.lastOrNull()
        if (last == null || start - last.end > 1_800_000L) {
            sessions.add(Session(start, end, duration))
        } else {
            last.end = maxOf(last.end, end)
            last.ms += duration
        }
    }
}

/** Materialize timing before attribution. A legacy segment can count in two single-day
 * queries but contributes only once to their union. Live qualification is a point. */
internal fun timing(entries: List<ListeningEntry>, zone: ZoneId, window: Window, job: Job? = null): Map<LocalDate, StatsDay> {
    val days = sortedMapOf<LocalDate, StatsDay>()
    val from = window.from ?: Long.MIN_VALUE
    val rules = zone.rules
    for (entry in entries) {
        job?.ensureActive()
        val at = entry.qualification
        if (at != null && window.contains(at)) {
            val local = Instant.ofEpochMilli(at).atZone(zone)
            val day = days.getOrPut(local.toLocalDate(), ::StatsDay)
            day.songs.getOrPut(entry.songId, ::Amount).add(0, 1)
            day.plays++
            day.hourPlays[local.hour]++
        }
        var start = maxOf(from, entry.start)
        val end = minOf(window.until, entry.end)
        while (start < end) {
            val local = Instant.ofEpochMilli(start).atZone(zone)
            val date = local.toLocalDate()
            val day = days.getOrPut(date, ::StatsDay)
            val through = minOf(end, date.plusDays(1).start(zone))
            val count = if (entry.legacy) 1L else 0L
            day.songs.getOrPut(entry.songId, ::Amount).add(through - start, count)
            day.plays += count
            if (entry.legacy) {
                day.hourPlays[local.hour]++
                if (start > entry.start) day.continuing.merge(entry.songId, 1L, Long::plus)
            }
            // Live measurements are elapsed lengths even if a wall clock moves back.
            var cursor = if (entry.legacy) maxOf(start, day.legacyEdge) else start
            if (entry.legacy) day.legacyEdge = maxOf(day.legacyEdge, through)
            while (cursor < through) {
                val instant = Instant.ofEpochMilli(cursor)
                val hour = instant.atZone(zone)
                val boundary = hour.toLocalDateTime().truncatedTo(ChronoUnit.HOURS)
                    .plusHours(1).toInstant(hour.offset).toEpochMilli()
                val transition = rules.nextTransition(instant)?.instant?.toEpochMilli() ?: Long.MAX_VALUE
                val next = minOf(through, boundary, transition)
                check(next > cursor)
                day.elapsed(cursor, next, hour.hour)
                cursor = next
            }
            start = through
        }
    }
    return days
}

private class Group(val label: String, val tags: Credits) {
    val total = Amount()
    var songs = 0
}

private fun String.normal() = trim().lowercase(Locale.ROOT)
private fun String?.known() = this?.trim()?.takeUnless {
    it.isBlank() || it.equals("unknown", true) || it.equals("<unknown>", true)
}

/** One immutable transaction snapshot. Timing is reduced before any category fan-out. */
internal class StatsProjection(
    val zone: ZoneId, val revision: String, val coverage: Long,
    val entries: List<ListeningEntry>, val tags: Map<String, Credits>,
    val available: Set<String>, val balances: List<HistoryBalance> = emptyList(),
    val unresolved: Int = 0, val incomplete: Boolean = false,
    private val delimiters: List<String> = listOf(";", "/"),
    private val cutoff: Long = Long.MAX_VALUE,
    private val materialized: Map<LocalDate, StatsDay> = emptyMap(),
    private val rawFrom: Long? = null,
    private val deleted: Set<String> = emptySet()
) {
    private fun artists(value: String?) =
        ArtistSeparator.splitArtistNames(value.known(), delimiters).mapNotNull { it.known() }
            .distinctBy { it.normal() }.ifEmpty { listOf("Unknown Artist") }

    fun reduce(window: Window, now: Long, order: StatsOrder = StatsOrder.DURATION,
        job: Job? = null): PlaybackStatsSummary {
        val from = window.from ?: Long.MIN_VALUE
        val until = window.until
        val today = now.dateIn(zone)
        val first = maxOf(from, coverage).dateIn(zone)
        val last = minOf(today, (until - 1).dateIn(zone))
        val days = sortedMapOf<LocalDate, StatsDay>()
        val startDate = (window.from ?: coverage).dateIn(zone)
        val empty = StatsDay()
        var date = startDate
        while (date <= last) {
            job?.ensureActive()
            days[date] = materialized[date] ?: empty
            date = date.plusDays(1)
        }
        days.putAll(timing(entries, zone, window.copy(from = maxOf(from, rawFrom ?: Long.MIN_VALUE)), job))
        val totals = mutableMapOf<String, Amount>()
        val hours = LongArray(24)
        val hourPlays = LongArray(24)
        var sessionEnd = Long.MIN_VALUE
        var session = 0L
        var longest = 0L
        var sessions = 0L
        var global = 0L
        for ((day, value) in days) {
            job?.ensureActive()
            global = Math.addExact(global, value.ms)
            for ((id, amount) in value.songs) {
                val continued = if (day == startDate) 0L else value.continuing[id] ?: 0L
                totals.getOrPut(id, ::Amount).add(amount.ms, amount.plays - continued)
            }
            for (hour in hours.indices) {
                hours[hour] += value.hours[hour]
                hourPlays[hour] += value.hourPlays[hour]
            }
            for (part in value.sessions) {
                if (sessionEnd == Long.MIN_VALUE || part.start - sessionEnd > 1_800_000L) {
                    sessions++
                    session = 0
                }
                sessionEnd = part.end
                session += part.ms
                longest = maxOf(longest, session)
            }
        }
        val plays = totals.values.sumOf { it.plays }

        val byArtist = mutableMapOf<String, Group>()
        val byAlbumArtist = mutableMapOf<String, Group>()
        val byAlbum = mutableMapOf<String, Group>()
        val byGenre = mutableMapOf<String, Group>()
        val byYear = mutableMapOf<Int, Long>()
        val songs = totals.map { (id, total) ->
            job?.ensureActive()
            val tag = tags.getValue(id)
            fun credit(groups: MutableMap<String, Group>, name: String, key: String = name.normal()) {
                val group = groups.getOrPut(key) { Group(name, tag) }
                group.total.add(total.ms, total.plays)
                group.songs++
            }
            artists(tag.artist).forEach { credit(byArtist, it) }
            val albumArtists = artists(tag.albumArtist)
            albumArtists.forEach { credit(byAlbumArtist, it) }
            val album = tag.album.known() ?: "Unknown Album"
            val edition = tag.albumId.known()?.takeUnless { it == "0" || it == "-1" } ?: id
            val albumKey = (listOf(edition) + albumArtists.map { it.normal() }.sorted())
                .joinToString("") { "${it.length}:$it" }
            credit(byAlbum, album, albumKey)
            GenreUtils.splitGenres(tag.genre).mapNotNull { it.known() }.distinctBy { it.normal() }
                .ifEmpty { listOf("Unknown Genre") }.forEach { credit(byGenre, it) }
            if (tag.year > 0) byYear[tag.year] = (byYear[tag.year] ?: 0) + total.ms
            SongPlaybackSummary(id, tag.title.known() ?: "Unknown", tag.artist.known() ?: "Unknown Artist",
                tag.artworkUri, total.ms, total.plays, id in available, id in deleted)
        }
        val sort = if (order == StatsOrder.PLAYS)
            compareByDescending<RankedCredit> { it.playCount }.thenByDescending { it.totalDurationMs }
        else compareByDescending<RankedCredit> { it.totalDurationMs }.thenByDescending { it.playCount }
        val ranked = sort.thenBy { it.label.normal() }.thenBy { it.key }
        fun performers(groups: Map<String, Group>) = groups.values.map {
            ArtistPlaybackSummary(it.label, it.total.ms, it.total.plays, it.songs)
        }.sortedWith(ranked)
        val albums = byAlbum.map { (key, group) ->
            AlbumPlaybackSummary(group.label, group.tags.artworkUri, group.total.ms, group.total.plays, group.songs,
                key, group.tags.albumArtist.known() ?: "Unknown Artist")
        }.sortedWith(ranked)
        val genrePlays = byGenre.values.sumOf { it.total.plays }.coerceAtLeast(1)
        val genres = byGenre.values.map {
            GenrePlaybackSummary(it.label, it.total.ms, it.total.plays, it.total.plays.toFloat() / genrePlays)
        }.sortedWith(ranked)

        var run = 0
        var streak = 0
        var active = 0
        var current = 0
        val weekdays = LongArray(7)
        val timeline = days.map { (day, value) ->
            if (value.ms > 0) {
                active++
                run++
                streak = maxOf(streak, run)
                if (day == today || day == today.minusDays(1)) current = run
                weekdays[day.dayOfWeek.ordinal] += value.ms
            } else run = 0
            val start = day.start(zone)
            val end = day.plusDays(1).start(zone)
            val status = when {
                end <= coverage || start == end -> Coverage.MISSING
                start < coverage || (incomplete && start < cutoff) || start < from || end > until -> Coverage.PARTIAL
                else -> Coverage.COMPLETE
            }
            TimelineEntry(day.toString(), value.ms, value.plays, status)
        }
        val peak = weekdays.indices.maxBy { weekdays[it] }.takeIf { weekdays[it] > 0 }
        val span = (ChronoUnit.DAYS.between(first, last) + 1).coerceAtLeast(0)
        val hourly = hours.indices.map { TimelineEntry(it.toString().padStart(2, '0') + ":00", hours[it], hourPlays[it]) }
        return PlaybackStatsSummary(
            window.range, window.from, until, global, plays, songs.size, byArtist.size,
            global / span.coerceAtLeast(1), songs.sortedWith(ranked), performers(byArtist), albums, genres,
            if (window.range == StatsTimeRange.TODAY) hourly else timeline, active, streak, current, sessions,
            global / sessions.coerceAtLeast(1), longest, sessions.toFloat() / span.coerceAtLeast(1),
            peak?.let { java.time.DayOfWeek.of(it + 1).getDisplayName(TextStyle.FULL, Locale.getDefault()) },
            peak?.let { weekdays[it] } ?: 0L, hours.indices.maxBy { hours[it] }.takeIf { hours[it] > 0 },
            hours.indices.map { DailyListeningBucket(it, it + 1, hours[it]) }, performers(byAlbumArtist),
            timeline, zone.id, revision, coverage, span, (incomplete && from < cutoff) || (from < coverage && window.from != null),
            balances, unresolved, byYear
        )
    }
}

internal fun legacyProjection(events: List<PlaybackEvent>, songs: List<Song>, zone: ZoneId, now: Long): StatsProjection {
    val entries = legacyEntries(events, now)
    val tags = events.associate { it.songId to it.credits() } + songs.associate { it.id to it.credits() }
    return StatsProjection(zone, "legacy", entries.firstOrNull()?.start ?: now, entries, tags, songs.map { it.id }.toSet())
}

internal data class DynamicStats(
    val counts: Map<String, Long>, val mostPlayed: List<String>, val recent: List<String>, val repeat: List<String>, val forgotten: List<String>,
    val genres: Map<String, Long>, val duration: Long
)

internal fun StatsProjection.dynamic(now: Long): DynamicStats {
    val all = reduce(Window(null, now), now, StatsOrder.PLAYS)
    val counts = all.topSongs.associate { it.songId to it.playCount }
    val last = mutableMapOf<String, Long>()
    val scores = mutableMapOf<String, Double>()
    val cutoff = now.dateIn(zone).minusDays(13).start(zone)
    val forgotten = now.dateIn(zone).minusDays(29).start(zone)
    for (parts in entries.groupBy { it.token }.values) {
        val key = parts.first().songId
        val end = parts.maxOf { it.end }
        if (parts.none { it.legacy || it.qualification != null }) continue
        last[key] = maxOf(last[key] ?: Long.MIN_VALUE, end)
        if (end < cutoff) continue
        val weight = 1.0 - (now - end).coerceAtLeast(0) / (86_400_000.0 * 21)
        val duration = parts.sumOf { (it.end - maxOf(cutoff, it.start)).coerceAtLeast(0) }
        scores[key] = (scores[key] ?: 0.0) + (1 + (duration / 60000.0).coerceAtMost(5.0)) * weight
    }
    return DynamicStats(counts, all.topSongs.filter { it.playCount > 0 }.map { it.songId },
        last.keys.filter { last.getValue(it) >= now - 90L * 86_400_000 }
            .sortedWith(compareByDescending<String> { last[it] }.thenBy { it }),
        scores.keys.sortedWith(compareByDescending<String> { scores[it] }.thenBy { it }),
        counts.keys.filter { counts.getValue(it) >= 4 && (last[it] ?: Long.MIN_VALUE) < forgotten }
            .sortedWith(compareByDescending<String> { counts[it] }.thenBy { it }),
        all.topGenres.associate { it.genre to it.playCount }, all.totalDurationMs)
}
