package chromahub.rhythm.app.shared.data.repository

import chromahub.rhythm.app.core.domain.backup.BackupArchive
import chromahub.rhythm.app.core.domain.backup.strictObject
import chromahub.rhythm.app.features.local.data.database.HistoryBalance
import chromahub.rhythm.app.features.local.data.database.HistoryBatch
import chromahub.rhythm.app.features.local.data.database.HistoryDecision
import chromahub.rhythm.app.features.local.data.database.HistoryInterval
import chromahub.rhythm.app.features.local.data.database.HistoryOccurrence
import chromahub.rhythm.app.features.local.data.database.HistoryRow
import chromahub.rhythm.app.features.local.data.database.entity.ListeningSpanEntity
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import com.google.gson.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal fun String.historyHash() = BackupArchive.sha256Hex(toByteArray())

internal data class HistoryTotal(val plays: Long, val ms: Long)
internal data class HistorySegment(val key: String, val token: String, val start: Long, val end: Long)
internal data class HistorySource(val count: Long, val ms: Long?, val uncertain: Int)
internal data class HistoryRepair(
    val batch: String, val proof: String, val key: String, val before: HistoryTotal, val proposed: HistoryTotal,
    val missing: List<HistoryRow>, val decision: HistoryDecision?
) {
    val reviewed get() = if (decision?.decision == "approve") proposed else before
}

internal data class HistoryComparison(
    val batch: HistoryBatch, val rows: List<HistoryRow>, val occurrences: List<HistoryOccurrence>,
    val intervals: List<HistoryInterval>, val balances: List<HistoryBalance>,
    val json: HistorySource, val spans: HistorySource,
    val segments: List<HistorySegment>, val repairs: List<HistoryRepair>
) {
    val mirrors = occurrences.count { it.jsonOrdinal != null && it.spanOrdinal != null }
    val roomOnly = occurrences.count { it.jsonOrdinal == null }
    val unresolved = occurrences.count { it.recordingId == null }

    val baseline = summary()
    val counters = rows.filter { it.store == "preferences" || it.store == "stats_rhythm_guard_data" }
    val engagements = rows.filter { it.store == "engagement" }
    val jsonOnly = occurrences.count { it.spanOrdinal == null }

    // Inclusion affects only the shadow mirror. Use the existing observation token, never copy a play.
    fun reviewedMirror(): List<HistoryOccurrence> {
        val approved = repairs.filter { it.decision?.decision == "approve" }
            .flatMap { it.missing }.mapTo(mutableSetOf()) { it.ordinal }
        return occurrences.filter { it.spanOrdinal != null || it.jsonOrdinal in approved }
    }

    // Resolve labels after grouping. No catalog lookup may fuse two old segment tokens.
    fun attributed(catalog: Map<String, Recording>): Map<HistorySegment, Recording?> {
        val owners = occurrences.filter { it.segment != null }.groupBy { it.segment }
            .mapValues { (_, rows) -> rows.map { it.recordingId }.distinct().singleOrNull() }
        return segments.associateWith { owners[it.token]?.let(catalog::get) }
    }

    // The pinned screen counts each intersecting per-key segment and unions time across keys.
    fun summary(from: Long = Long.MIN_VALUE, until: Long = Long.MAX_VALUE) =
        summarize(segments, from, until)

    private fun summarize(segments: List<HistorySegment>, from: Long, until: Long): HistoryTotal {
        var edge = Long.MIN_VALUE
        var ms = 0L
        var count = 0L
        for (segment in segments) {
            val start = maxOf(from, segment.start)
            val end = minOf(until, segment.end)
            if (end <= start) continue
            count++
            if (end > edge) ms = Math.addExact(ms, end - maxOf(edge, start))
            edge = maxOf(edge, end)
        }
        return HistoryTotal(count, ms)
    }

    // Always slice the frozen segments. Never sum the per-day play counts for a longer range.
    fun daily(key: String? = null): Map<LocalDate, HistoryTotal> {
        val zone = ZoneId.of(batch.zone ?: return emptyMap())
        val slices = sortedMapOf<LocalDate, MutableList<HistorySegment>>()
        for (segment in segments) {
            if (key != null && segment.key != key) continue
            var start = segment.start
            while (start < segment.end) {
                val day = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
                val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                val end = minOf(midnight, segment.end)
                slices.getOrPut(day) { mutableListOf() }.add(segment.copy(start = start, end = end))
                start = end
            }
        }
        return slices.mapValues { summarize(it.value, Long.MIN_VALUE, Long.MAX_VALUE) }
    }
}

private fun JsonObject.number(name: String) = get(name)?.toString()?.toLongOrNull()
private fun JsonObject.text(name: String) = get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

private class Detail(val row: HistoryRow) {
    val data = strictObject(row.raw)
    val json = row.store == "json"
    val key = data.text("songId")?.takeIf { it.isNotBlank() }
    val timestamp = data.number("timestamp")
    val duration = data.number("durationMs")
    val start = if (!json) data.number("startedAtMs") else data.number("startTimestamp") ?:
        if (timestamp != null && duration != null && timestamp >= 0 && duration > 0)
            (timestamp - duration).coerceAtLeast(0) else null
    val end = if (json) data.number("endTimestamp") ?: timestamp else data.number("endedAtMs")
    val token = "${row.store}/${row.ordinal}"
    val valid = key != null && start != null && start >= 0 && end != null && end > start
    val exact = valid && duration == end!! - start!! && (!json || timestamp == end)

    // Same tuple as PlaybackStatsRoomBridge, including null tags and the completion bit.
    fun signature(): ListeningSpanEntity? {
        if (!exact || duration == null || duration <= 0) return null
        val fields = if (json) listOf("songTitle", "artistName", "albumName", "genre")
            else listOf("songTitle", "artist", "album", "genre")
        if (fields.any { data[it]?.isJsonNull == false && data.text(it) == null }) return null
        val completed = if (json) duration >= 30_000 else data["completed"]?.toString()?.toBooleanStrictOrNull() ?: return null
        return ListeningSpanEntity(0, key!!, data.text(fields[0]), data.text(fields[1]), data.text(fields[2]),
            data.text(fields[3]), start!!, end!!, duration, completed)
    }
}

private fun segments(events: List<Detail>, cutoff: Long?, membership: MutableMap<String, String>): List<HistorySegment> {
    val result = mutableListOf<HistorySegment>()
    for ((key, group) in events.filter { it.valid }.groupBy { it.key!! }) {
        var segment: HistorySegment? = null
        for (event in group.sortedBy { it.start }) {
            val end = minOf(event.end!!, cutoff ?: Long.MAX_VALUE)
            if (end <= event.start!!) continue
            if (segment == null || event.start > segment.end) {
                segment?.let(result::add)
                segment = HistorySegment(key, event.token, event.start, end)
            } else segment = segment.copy(end = maxOf(end, segment.end))
            membership[event.token] = segment.token
        }
        segment?.let(result::add)
    }
    return result.sortedBy { it.start }
}

private fun List<Detail>.total() = HistoryTotal(size.toLong(), fold(0L) { sum, event ->
    Math.addExact(sum, event.duration ?: 0L)
})

private fun List<Detail>.coverage() = HistorySource(size.toLong(),
    if (all { it.duration != null && it.duration >= 0 }) total().ms else null, count { !it.exact })

private fun balances(rows: List<HistoryRow>, json: List<Detail>, spans: List<Detail>): List<HistoryBalance> {
    val documented = json.filter { it.valid }.groupBy { it.key }
    val mirrored = spans.filter { it.valid }.groupBy { it.key }
    return buildList {
        for (row in rows) {
            if (row.store !in setOf("engagement", "preferences", "stats_rhythm_guard_data")) continue
            val data = strictObject(row.raw)
            fun addBalance(key: String, plays: Long?, ms: Long?, detail: List<Detail>?) {
                val known = detail.orEmpty().total()
                add(HistoryBalance(row.batch, row.store, row.ordinal, key, plays, ms,
                    plays?.let { if (it >= known.plays) it - known.plays else null },
                    ms?.let { if (it >= known.ms) it - known.ms else null }))
            }
            when {
                row.store == "engagement" -> {
                    val key = data.text("songId") ?: continue
                    addBalance(key, data.number("playCount"), data.number("totalPlayDurationMs"), mirrored[key])
                }
                row.sourceKey == "song_play_counts" -> {
                    val counts = runCatching { strictObject(data.text("value") ?: data["value"].toString()) }.getOrNull()
                    counts?.keySet()?.filter { it.isNotBlank() }?.forEach {
                        addBalance(it, counts.number(it), null, documented[it])
                    }
                }
                row.sourceKey == "songs_played" -> addBalance("all", data.number("value"), null, null)
                row.sourceKey == "listening_time" -> addBalance("all", null, data.number("value"), null)
            }
        }
    }
}

/** Only the partial Room mirror can be completed. Nothing here changes the JSON screen baseline. */
private fun repairs(
    batch: HistoryBatch, rows: List<HistoryRow>, json: List<Detail>, spans: List<Detail>,
    matches: Map<String, Detail>, decisions: List<HistoryDecision>
): List<HistoryRepair> {
    val proposals = mutableListOf<HistoryRepair>()
    if (batch.lineage != null && batch.zone != null && batch.cutoff != null && batch.batch == "library") {
        val room = spans.groupBy { it.key }
        val counters = rows.filter { it.store == "engagement" }.groupBy { it.sourceKey }
        for ((key, events) in json.groupBy { it.key }) {
            val existing = room[key] ?: continue
            val missing = events.filter { it.token !in matches }
            if (key == null || missing.isEmpty() || events.size - missing.size != existing.size) continue
            if (events.any { !it.exact || it.end!! > batch.cutoff || it.signature() == null } ||
                events.sortedBy { it.start }.zipWithNext().any { (a, b) -> a.end!! > b.start!! }) continue
            val engagement = counters[key]?.singleOrNull() ?: continue
            val counter = strictObject(engagement.raw)
            if (counter.text("songId") != key) continue
            val old = existing.total()
            if (old.plays != counter.number("playCount") || old.ms != counter.number("totalPlayDurationMs") ||
                existing.maxOf { it.end!! } != counter.number("lastPlayedAtMs")) continue
            val proposed = events.total()
            // Independent bridge aggregation must agree with the delta before a choice is offered.
            val aggregate = PlaybackStatsRoomBridge.mapEventsToEntities(events.map {
                PlaybackStatsRepository.PlaybackEvent(key, it.timestamp!!, it.duration!!, it.start, it.end)
            }).engagements.single()
            check(aggregate.playCount == old.plays + missing.size && aggregate.totalPlayDurationMs == old.ms + missing.total().ms)
            val proof = "${batch.digest}/mirror-v1/$key".historyHash()
            val history = decisions.filter { it.proof == proof }
            history.forEachIndexed { index, choice ->
                require(choice.revision == index + 1L && choice.batch == batch.batch)
                require(if (index % 2 == 0) choice.decision in setOf("approve", "reject") else choice.decision == "undo")
            }
            proposals.add(HistoryRepair(batch.batch, proof, key, old, proposed, missing.map { it.row }, history.lastOrNull()))
        }
    }
    require(decisions.all { decision -> proposals.any { it.proof == decision.proof } })
    return proposals
}

internal fun compareHistory(
    batch: HistoryBatch, rows: List<HistoryRow>, decisions: List<HistoryDecision> = emptyList()
): HistoryComparison {
    require(batch.policy == 1 && batch.digest == batch.fingerprint(rows))
    require(rows.all { it.batch == batch.batch && it.raw.historyHash() == it.digest })
    val json = rows.filter { it.store == "json" }.map(::Detail)
    val spans = rows.filter { it.store == "span" }.map(::Detail)
    val available = mutableMapOf<ListeningSpanEntity, ArrayDeque<Detail>>()
    if (batch.lineage != null) for (span in spans) {
        val signature = span.signature() ?: continue
        available.getOrPut(signature) { ArrayDeque() }.addLast(span)
    }
    val matches = mutableMapOf<String, Detail>()
    for (event in json) {
        val mirror = available[event.signature()]?.removeFirstOrNull() ?: continue
        matches[event.token] = mirror
    }
    val paired = matches.values.toSet()
    val membership = mutableMapOf<String, String>()
    val segments = segments(json, batch.cutoff, membership)
    val bindings = rows.filter { it.store == "binding" }.groupBy({ it.sourceKey }, { strictObject(it.raw) })
    val intervals = mutableListOf<HistoryInterval>()
    val occurrences = (json + spans.filterNot { it in paired }).map { event ->
        val binding = bindings[event.key]?.singleOrNull {
            event.exact && batch.lineage != null && event.key!!.startsWith("local_") && it.text("installation") == batch.lineage &&
                it.number("validFrom")!! <= event.start!! && (it.number("validUntil") ?: Long.MAX_VALUE) >= event.end!!
        }
        intervals.add(HistoryInterval(batch.batch, event.token, 0, event.start, event.end, event.duration, 1))
        HistoryOccurrence(batch.batch, event.token, if (event.json) event.row.ordinal else null,
            if (event.json) matches[event.token]?.row?.ordinal else event.row.ordinal, event.key, event.timestamp,
            binding?.let { event.key }, binding?.number("version"), binding?.number("metadataRevision"), membership[event.token])
    }
    return HistoryComparison(batch, rows, occurrences, intervals, balances(rows, json, spans),
        json.coverage(), spans.coverage(), segments,
        repairs(batch, rows, json, spans, matches, decisions))
}

internal fun HistoryBatch.fingerprint(rows: List<HistoryRow>) = buildString {
    appendLine(listOf(batch, lineage, cutoff, zone, policy, coverage))
    for (row in rows) appendLine("${row.store}/${row.ordinal}/${row.sourceKey.length}/${row.sourceKey}/${row.digest}")
}.historyHash()
