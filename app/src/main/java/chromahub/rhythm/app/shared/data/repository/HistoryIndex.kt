package chromahub.rhythm.app.shared.data.repository

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.backup.BackupInspection
import chromahub.rhythm.app.core.domain.backup.countRecords
import chromahub.rhythm.app.core.domain.backup.installedRun
import chromahub.rhythm.app.core.domain.backup.sha256
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.core.domain.backup.strictObject
import chromahub.rhythm.app.features.local.data.database.HistoryBatch
import chromahub.rhythm.app.features.local.data.database.HistoryDecision
import chromahub.rhythm.app.features.local.data.database.HistoryRow
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.time.ZoneId

private val counterKeys = setOf("songs_played", "listening_time", "song_play_counts", "unique_artists",
    "genre_preferences", "time_based_preferences", "daily_listening_stats", "weekly_top_artists",
    "mood_preferences", "favorite_genres", "last_played_timestamp")

internal class HistoryInput(private val id: String) {
    private val rows = mutableListOf<HistoryRow>()
    private val counts = sortedMapOf<String, Long>()
    private val gson = com.google.gson.GsonBuilder().serializeNulls().create()

    fun include(store: String) {
        counts.putIfAbsent(store, 0L)
    }

    fun add(store: String, raw: String, key: String? = null) {
        val ordinal = counts[store] ?: 0L
        counts[store] = ordinal + 1
        rows.add(HistoryRow(id, store, ordinal, key ?: ordinal.toString(), raw, raw.historyHash()))
    }

    fun result(lineage: String?, cutoff: Long?, zone: String?, origin: String): HistoryComparison {
        val ordered = rows.sortedWith(compareBy({ it.store }, { it.ordinal }))
        val header = HistoryBatch(id, lineage, cutoff, zone, 1, "$origin $counts", "")
        return compareHistory(header.copy(digest = header.fingerprint(ordered)), ordered)
    }

    suspend fun library(db: RhythmDatabase, context: Context, cutoff: Long, zone: String): HistoryComparison {
        val sql = db.openHelper.readableDatabase
        val manifests = sql.query("SELECT archive,payload FROM personal_evidence WHERE store='manifest'").use {
            buildList { while (it.moveToNext()) add(it.getString(0) to strictObject(it.getString(1))) }
        }
        val source = manifests.singleOrNull()?.second
        val lineage = if (manifests.isEmpty()) snapshotSourceId(context) else source?.get("sourceId")?.asString
        val prefs = context.getSharedPreferences("rhythm_preferences", 0)
        val counters = prefs.all.filterKeys { it in counterKeys }
        include("preferences")
        for ((key, value) in counters.toSortedMap()) {
            add("preferences", JsonObject().apply {
                addProperty("type", value!!.javaClass.simpleName)
                add("value", gson.toJsonTree(value))
            }.toString(), key)
        }
        val file = context.filesDir.resolve("playback_history.json")
        val hash = if (file.exists()) file.sha256() else null
        if (hash != null) {
            // Validate duplicate fields before conversion to an object tree.
            val expected = countRecords(file.bufferedReader())
            include("json")
            JsonReader(file.bufferedReader()).use { reader ->
                reader.strictness = Strictness.STRICT
                reader.beginArray()
                while (reader.hasNext()) add("json", JsonParser.parseReader(reader).asJsonObject.toString())
                reader.endArray()
                require(reader.peek() == JsonToken.END_DOCUMENT)
            }
            check(counts["json"] == expected && file.sha256() == hash)
        }
        include("span")
        include("engagement")
        for (span in db.listeningStatsDao().allSpans()) add("span", gson.toJson(span), span.id.toString())
        for (counter in db.listeningStatsDao().getAllEngagements().sortedBy { it.songId }) {
            add("engagement", gson.toJson(counter), counter.songId)
        }
        sql.query("""SELECT b.recordingId,b.installation,b.version,b.validFrom,b.validUntil,r.metadataRevision
            FROM personal_bindings b JOIN personal_recordings r ON r.id=b.recordingId
            ORDER BY b.recordingId,b.version""").use {
            while (it.moveToNext()) {
                if (it.getString(1) != lineage) continue
                val binding = JsonObject().apply {
                    addProperty("installation", it.getString(1))
                    addProperty("version", it.getLong(2))
                    addProperty("validFrom", it.getLong(3))
                    if (!it.isNull(4)) addProperty("validUntil", it.getLong(4))
                    addProperty("metadataRevision", it.getLong(5))
                }
                add("binding", binding.toString(), it.getString(0))
            }
        }
        check(counters == prefs.all.filterKeys { it in counterKeys })
        val origin = manifests.joinToString { it.first }.ifEmpty { "local" }
        return result(lineage, source?.get("cutoffMs")?.asLong ?: cutoff, source?.get("zone")?.asString ?: zone,
            "$origin json=${hash ?: "absent"}")
    }
}

internal fun BackupInspection.history(): HistoryComparison {
    val input = HistoryInput("archive/$sourceSha256")
    val root = strictObject(plaintext)
    for ((store, name) in mapOf("json" to "playback_history", "span" to "listening_spans_data",
        "engagement" to "song_engagements_data")) {
        val data = root[name] ?: continue
        input.include(store)
        val array = if (data.isJsonArray) data.asJsonArray else JsonParser.parseString(data.asString).asJsonArray
        for (row in array) {
            val key = when (store) {
                "span" -> row.asJsonObject["id"]?.toString()
                "engagement" -> row.asJsonObject["songId"]?.takeIf { it.isJsonPrimitive }?.asString
                else -> null
            }
            input.add(store, row.toString(), key)
        }
    }
    for ((store, types) in listOf("preferences" to "preferences_types", "stats_rhythm_guard_data" to "stats_rhythm_guard_types")) {
        val values = root[store]?.asJsonObject ?: continue
        input.include(store)
        for (key in values.keySet().intersect(counterKeys).sorted()) {
            input.add(store, JsonObject().apply {
                add("type", root[types]?.asJsonObject?.get(key))
                add("value", values[key])
            }.toString(), key)
        }
    }
    // v1–5 have neither a shared installation marker nor an authoritative zone.
    return input.result(null, root["timestamp"]?.toString()?.toLongOrNull(), null, "v$version ${warnings.sorted()}")
}

internal class HistoryIndex(private val db: RhythmDatabase) {
    private val dao = db.historyDao()

    suspend fun freeze(context: Context, cutoff: Long, zone: String) = db.withTransaction {
        if (dao.batches().none { it.batch == "library" }) {
            val result = HistoryInput("library").library(db, context, cutoff, zone)
            if (result.rows.any { it.store != "binding" } || context.filesDir.resolve("playback_history.json").exists()) save(result)
        }
    }

    suspend fun archive(report: BackupInspection) = db.withTransaction {
        val batch = dao.batches().singleOrNull { it.batch == "archive/${report.sourceSha256}" }
        if (batch == null) save(report.history()) else rebuild(batch)
    }

    private suspend fun save(result: HistoryComparison) {
        dao.insert(result.batch)
        result.rows.chunked(250).forEach { dao.preserve(it) }
        result.occurrences.chunked(250).forEach { dao.indexOccurrences(it) }
        result.intervals.chunked(250).forEach { dao.indexIntervals(it) }
        result.balances.chunked(250).forEach { dao.indexBalances(it) }
        check(dao.rows(result.batch.batch) == result.rows)
        verify(result)
    }

    private suspend fun verify(result: HistoryComparison) {
        val id = result.batch.batch
        check(dao.occurrences(id).toSet() == result.occurrences.toSet())
        check(dao.intervals(id).toSet() == result.intervals.toSet())
        check(dao.balances(id).toSet() == result.balances.toSet())
    }

    private suspend fun rebuild(batch: HistoryBatch) =
        compareHistory(batch, dao.rows(batch.batch), dao.decisions(batch.batch)).also { verify(it) }

    suspend fun reports() = db.withTransaction { dao.batches().map { rebuild(it) } }

    suspend fun review(context: Context, playback: PlaybackStatsRepository): List<HistoryComparison> {
        if (dao.batches().none { it.batch == "library" }) {
            val zone = installedRun(context)?.zone ?: ZoneId.systemDefault().id
            playback.withWriterCutoff { freeze(context, System.currentTimeMillis(), zone) }
        }
        return reports()
    }

    suspend fun decide(preview: HistoryRepair, decision: String) = db.withTransaction {
        val batch = dao.batches().single { it.batch == preview.batch }
        val current = rebuild(batch).repairs.single { it.proof == preview.proof }
        if (current.decision?.decision == decision) return@withTransaction
        require(current == preview)
        val revision = (current.decision?.revision ?: 0L) + 1
        dao.record(HistoryDecision(batch.batch, current.proof, revision, decision, System.currentTimeMillis()))
        rebuild(batch)
        Unit
    }
}
