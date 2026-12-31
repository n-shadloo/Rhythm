package chromahub.rhythm.app.core.domain.backup

import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.features.local.data.database.verifyListening
import chromahub.rhythm.app.shared.data.repository.HistoryIndex
import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.shared.data.model.AppSettings
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest

/** A single reader scope. Never fall back to a file or setting in another generation. */
internal class RestoreGeneration(base: Context, val root: File) : ContextWrapper(base) {
    override fun getApplicationContext() = this
    override fun getFilesDir() = root.resolve("files")
    override fun getCacheDir() = root.resolve("cache")
    override fun getSharedPreferences(name: String, mode: Int) =
        baseContext.getSharedPreferences("restore_${root.name}_$name", mode)

    inline fun <T> read(block: (RhythmDatabase) -> T): T {
        val db = database()
        return try { block(db) } finally { db.close() }
    }

    fun database(): RhythmDatabase = Room.databaseBuilder(
        baseContext, RhythmDatabase::class.java, root.resolve("library.db").absolutePath
    ).setJournalMode(RoomDatabase.JournalMode.TRUNCATE).build()

    // The seal is held outside the directory in the local Room selection.
    // Check it before opening Room, which would otherwise create a missing DB.
    fun seal(): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String) {
            val bytes = value.toByteArray()
            digest.update("${bytes.size}:".toByteArray())
            digest.update(bytes)
        }
        fun visit(file: File) {
            check(!Files.isSymbolicLink(file.toPath()))
            add(file.relativeTo(root).path)
            if (file.isDirectory) {
                checkNotNull(file.listFiles()).sortedBy { it.name }.forEach(::visit)
            } else {
                check(file.isFile)
                add(file.sha256())
            }
        }
        visit(root)
        for (name in SnapshotStores.preferences) {
            add(name)
            for ((key, value) in getSharedPreferences(name, MODE_PRIVATE).all.toSortedMap()) {
                add(key)
                add(if (value is Set<*>) "StringSet" else checkNotNull(value).javaClass.name)
                when (value) {
                    is Set<*> -> {
                        add(value.size.toString())
                        value.map { it as String }.sorted().forEach(::add)
                    }
                    is Float -> add(value.toRawBits().toString())
                    else -> add(value.toString())
                }
            }
        }
        return digest.digest().hex()
    }

    fun decode(input: File, password: String, checkpoint: (String) -> Unit): ForkArchive.Report {
        var current: String? = null
        var output: FileOutputStream? = null
        fun finish() {
            val stream = output ?: return
            output = null
            stream.use { it.fd.sync() }
            checkpoint("decoded/$current")
        }
        try {
            return ForkArchive.replay(input, password) { name, bytes ->
                if (current != name) {
                    finish()
                    val file = root.resolve(name)
                    require(name.count { it == '/' } < 16 && file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()))
                    file.parentFile!!.mkdirs()
                    check(file.createNewFile())
                    output = file.outputStream()
                    current = name
                }
                output!!.write(bytes)
            }
        } finally {
            finish()
        }
    }

    suspend fun build(report: ForkArchive.Report, archive: String, checkpoint: (String) -> Unit): String {
        val stores = SnapshotStores
        val version = report.manifest["roomVersion"].asInt
        val tables = stores.tables(version)
        val held = mutableListOf<Triple<String, String, String>>()
        fun hold(store: String, key: String, data: String) {
            held.add(Triple(store, key, data))
        }
        hold("manifest", "source", report.manifest.toString())
        for ((name, entry) in report.entries) {
            val file = root.resolve(name)
            check(file.length() == entry.bytes && file.sha256() == entry.sha256)
            hold("inventory", name, "${entry.count}:${entry.highWater}:${entry.sha256}")
            if (name in stores.history || name.startsWith("${stores.EVIDENCE}/")) {
                if (entry.count >= 0) {
                    check(countRecords(file.bufferedReader()) == entry.count)
                    if (name == stores.HISTORY) validateHistory(file)
                } else {
                    require(name != stores.HISTORY && report.manifest["gaps"].asJsonArray.any { it.asString == "unparsed:$name" })
                }
            }
            if (name == stores.BOUNDARY) {
                require(file.length() <= 65536)
                hold(name, "0", strictObject(file.readText()).toString())
            }
        }
        val expectedPreferences = mutableMapOf<String, Map<String, Any>>()
        for (store in stores.preferences) {
            val prefs = getSharedPreferences(store, MODE_PRIVATE)
            check(prefs.all.isEmpty())
            val editor = prefs.edit()
            val expected = sortedMapOf<String, Any>()
            val path = "prefs/$store"
            require(report.entries.getValue(path).highWater == report.manifest["cutoffMs"].asLong)
            val seen = mutableSetOf<String>()
            records(path) { row ->
                val key = row.getValueString("key")
                require(seen.add(key) && row.size() == 3)
                val value = row["value"]
                val decoded = when (row.getValueString("type")) {
                    "Int" -> value.toString().toInt()
                    "Long" -> value.toString().toLong()
                    "Boolean" -> value.toString().toBooleanStrict()
                    "String" -> row.getValueString("value")
                    "FloatBits" -> Float.fromBits(value.toString().toInt()).also { require(it.isFinite()) }
                    "StringSet" -> value.asJsonArray.map {
                        require(it.isJsonPrimitive && it.asJsonPrimitive.isString)
                        it.asString
                    }.toSet().also { require(it.size == value.asJsonArray.size()) }
                    else -> error("Unknown preference type")
                }
                require(!sensitiveKey.containsMatchIn(key) && AppSettings.portableKey(key))
                if (store in runtimeStores || (key != "saved_playback_position" && runtimeKey.containsMatchIn(key))) {
                    hold(path, key, row.toString())
                } else {
                    expected[key] = decoded
                    when (decoded) {
                        is Int -> editor.putInt(key, decoded)
                        is Long -> editor.putLong(key, decoded)
                        is Boolean -> editor.putBoolean(key, decoded)
                        is String -> editor.putString(key, decoded)
                        is Float -> editor.putFloat(key, decoded)
                        is Set<*> -> editor.putStringSet(key, decoded.map { it as String }.toSet())
                    }
                }
            }
            if (store == "rhythm_preferences") verifyReferences(expected)
            check(editor.commit())
            expectedPreferences[store] = expected
            checkpoint(path)
        }
        read { room ->
            val db = room.openHelper.writableDatabase
            // Preserve rowids of prior evidence before appending held rows.
            for ((table, order) in tables.entries.sortedBy { it.key in heldTables }) {
                if (table == "songs_fts") continue // maintained by Room's FTS triggers
                val path = "room/$table"
                val columns = db.query("SELECT rowid AS _rowid, * FROM $table LIMIT 0").use { it.columnNames.toList() }
                val sql = "INSERT INTO $table(rowid," + columns.drop(1).joinToString { "`$it`" } +
                    ") VALUES(" + columns.joinToString { "?" } + ")"
                db.beginTransaction()
                try {
                    if (table == "sqlite_sequence") db.execSQL("DELETE FROM sqlite_sequence")
                    records(path) { row ->
                        require(row.keySet() == columns.toSet())
                        for (key in order.split(',')) {
                            require(row[key].isJsonPrimitive && row[key].asString.isNotBlank())
                        }
                        if (table in heldTables) {
                            val id = row["_rowid"].toString().toLong()
                            if (table == "pending_scrobbles") require(row["id"].toString() == id.toString())
                            db.execSQL("INSERT INTO personal_evidence VALUES (?,?,?,?)",
                                arrayOf(archive, path, id.toString(), row.toString()))
                        } else {
                            db.execSQL(sql, columns.map { row[it].sqlValue() }.toTypedArray())
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                checkpoint(path)
            }
            room.runInTransaction {
                if (version < 12) RhythmDatabase.seedLegacyRecordings(db)
                for ((store, key, record) in held) {
                    db.execSQL("INSERT INTO personal_evidence VALUES (?,?,?,?)", arrayOf(archive, store, key, record))
                }
                integrity(db)
            }
        }
        checkpoint("evidence")
        // Read the actual cold database independently, including all event
        // occurrences, every slot and derived FTS column. No aggregate tolerance.
        read { room ->
            val db = room.openHelper.readableDatabase
            for ((table, order) in tables) {
                if (table in heldTables) {
                    val path = "room/$table"
                    db.query("SELECT * FROM $table").use { check(!it.moveToFirst()) }
                    db.query("SELECT payload FROM personal_evidence WHERE archive=? AND store=? ORDER BY rowid",
                        arrayOf(archive, path)).use { rows ->
                        var mark: Long? = null
                        records(path) { row ->
                            check(rows.moveToNext() && rows.getString(0) == row.toString())
                            mark = maxOf(mark ?: Long.MIN_VALUE, row["_rowid"].asLong)
                        }
                        check(!rows.moveToNext() && (mark ?: 0L) == report.entries.getValue(path).highWater)
                    }
                    continue
                }
                val query = "SELECT rowid AS _rowid,* FROM $table"
                val rows = if (table == "personal_evidence") {
                    db.query("$query WHERE archive != ? ORDER BY $order", arrayOf(archive))
                } else db.query("$query ORDER BY $order")
                rows.use { cursor ->
                    val columns = cursor.columnNames
                    var mark: Long? = null
                    records("room/$table") { row ->
                        check(cursor.moveToNext() && row.size() == columns.size)
                        mark = maxOf(mark ?: Long.MIN_VALUE, cursor.getLong(0))
                        for ((index, column) in columns.withIndex()) {
                            val expected = row[column]
                            val actual = when (cursor.getType(index)) {
                                android.database.Cursor.FIELD_TYPE_NULL -> null
                                android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(index)
                                android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(index)
                                android.database.Cursor.FIELD_TYPE_STRING -> cursor.getString(index)
                                else -> error("Unknown column type")
                            }
                            check(expected.sqlValue() == actual) { "Restored $table.$column differs" }
                        }
                    }
                    check(!cursor.moveToNext() && (mark ?: 0L) == report.entries.getValue("room/$table").highWater)
                }
            }
            db.query("SELECT store,sourceKey,payload FROM personal_evidence WHERE archive=? AND store NOT IN (?,?) ORDER BY rowid",
                arrayOf(archive, "room/offline_tracks", "room/pending_scrobbles")).use { rows ->
                for ((store, key, data) in held) {
                    check(rows.moveToNext() && rows.getString(0) == store && rows.getString(1) == key && rows.getString(2) == data)
                }
                check(!rows.moveToNext())
            }
        }
        for ((name, entry) in report.entries) check(root.resolve(name).sha256() == entry.sha256)
        for ((name, expected) in expectedPreferences) {
            check(getSharedPreferences(name, MODE_PRIVATE).all == expected) { "Staged preferences changed" }
        }
        read { room ->
            val db = room.openHelper.readableDatabase
            stores.verifyTagRescues(db) { report.entries[it]?.sha256 }
            db.query("""SELECT e.expected FROM personal_effects e JOIN personal_operations o
                ON o.id=e.operation WHERE o.kind='review' AND e.state='verified'""").use { rows ->
                while (rows.moveToNext()) {
                    val digest = rows.getString(0)
                    check(Regex("[0-9a-f]{64}").matches(digest))
                    check(report.entries["files/lyrics/review-v1/$digest"]?.sha256 == digest)
                }
            }
            db.query("""SELECT l.recordingId,l.revision,l.part,l.payload,l.digest,l.offsetMs,l.timing,e.observed
                FROM personal_lyrics l LEFT JOIN personal_effects e
                ON e.operation='edit/' || l.recordingId || '/' || l.revision AND e.name='lyrics'
                ORDER BY l.recordingId,l.revision,l.part""").use { rows ->
                var previous: Pair<String, Long>? = null
                var part = 0
                var expected = ""
                var offset = 0
                var timing = ""
                val hash = MessageDigest.getInstance("SHA-256")
                while (rows.moveToNext()) {
                    val key = rows.getString(0) to rows.getLong(1)
                    if (key != previous) {
                        if (previous != null) check(hash.digest().hex() == expected)
                        previous = key
                        part = 0
                        expected = rows.getString(4)
                        offset = rows.getInt(5)
                        timing = rows.getString(6)
                    }
                    check(rows.getInt(2) == part++ && rows.getString(4) == expected &&
                        rows.getInt(5) == offset && rows.getString(6) == timing && rows.getString(7) == expected)
                    hash.update(java.util.Base64.getDecoder().decode(rows.getString(3)))
                }
                if (previous != null) check(hash.digest().hex() == expected)
            }
        }
        if (version >= 15) read { room ->
            val reports = HistoryIndex(room).reports()
            SnapshotStores.verifyMerges(room.openHelper.readableDatabase)
            if (version >= 16) verifyListening(room.openHelper.readableDatabase)
            if (version >= 17) reports.singleOrNull { it.batch.batch == "cutover" }
                ?.let { chromahub.rhythm.app.shared.data.repository.FrozenStats.verify(it) }
            if (version >= 17) room.recordingDao().credits().forEach { it.checkIntegrity() }
            if (version >= 19) {
                val db = room.openHelper.readableDatabase
                db.query("SELECT recordingId, revision, payload, digest FROM personal_metadata").use { rows ->
                    while (rows.moveToNext()) chromahub.rhythm.app.features.local.data.database.MetadataRevision(
                        rows.getString(0), rows.getLong(1), rows.getString(2), rows.getString(3)).verify()
                }
                db.query("SELECT digest, data FROM personal_fronts").use { rows ->
                    while (rows.moveToNext()) chromahub.rhythm.app.features.local.data.database.ReleaseFront(
                        rows.getString(0), rows.getString(1)).bytes()
                }
            }
        }
        checkpoint("compared")
        // Compare the exact source first. Preserve its rows in the archive,
        // but never inherit reservations or executable approvals, even locally.
        read { room ->
            room.runInTransaction {
                val db = room.openHelper.writableDatabase
                db.query("""SELECT 1 FROM personal_lookups WHERE kind NOT IN ('identify','cover','review','lyrics')
                    OR length(input)!=64 OR attempts NOT BETWEEN 0 AND 3 OR afterMs<0 OR length(evidence)>524288
                    LIMIT 1""").use { check(!it.moveToFirst()) }
                db.execSQL("UPDATE personal_lookups SET state='held' WHERE state='queued' OR evidence IS NOT NULL")
                db.execSQL("UPDATE personal_deletions SET stage='held' WHERE stage IN ('intent','consent','provider')")
                db.execSQL("UPDATE personal_documents SET state='held'")
                db.execSQL("UPDATE personal_subjects SET reserved=NULL WHERE reserved IS NOT NULL")
                db.execSQL("""UPDATE personal_effects SET state='held'
                    WHERE state IN ('queued','intent')""")
                db.execSQL("""UPDATE personal_operations SET state='held', consent=NULL
                    WHERE state IN ('queued','running','consent') OR
                        (kind='audio-v1' AND state NOT IN ('disposed','stale')) OR
                        (kind='flac-v1' AND state NOT IN ('disposed','cancelled'))""")
                integrity(db)
            }
        }
        return seal()
    }

    private fun validateHistory(file: File) {
        JsonReader(file.bufferedReader()).use { reader ->
            reader.beginArray()
            while (reader.hasNext()) {
                val event = JsonParser.parseReader(reader).asJsonObject
                require(event.getValueString("songId").isNotBlank())
                require(event.has("timestamp"))
                require(event["timestamp"].isJsonNull || event["timestamp"].toString().toLongOrNull() != null)
                require(event["durationMs"].toString().toLongOrNull() != null)
                for (key in listOf("startTimestamp", "endTimestamp")) {
                    event[key]?.takeUnless { it.isJsonNull }?.let { require(it.toString().toLongOrNull() != null) }
                }
            }
            reader.endArray()
        }
    }

    private fun records(name: String, visit: (JsonObject) -> Unit) {
        root.resolve(name).bufferedReader().useLines { lines ->
            lines.forEach {
                require(it.isNotBlank() && !containsCredentials(it))
                visit(strictObject(it))
            }
        }
    }

    private fun JsonObject.getValueString(key: String): String {
        require(get(key).asJsonPrimitive.isString)
        return get(key).asString
    }

    private fun JsonElement.sqlValue(): Any? = when {
        isJsonNull -> null
        asJsonPrimitive.isString -> asString
        asJsonPrimitive.isNumber -> asString.toLongOrNull() ?: asString.toDouble().also { require(it.isFinite()) }
        else -> error("Unsupported Room value")
    }

    private fun verifyReferences(values: Map<String, Any>) {
        fun ids(name: String): List<String>? = values[name]?.let {
            strictObject("""{"ids":${it as String}}""")["ids"].asJsonArray.map { id ->
                require(id.asJsonPrimitive.isString && id.asString.isNotBlank())
                id.asString
            }
        }
        val queue = ids("saved_queue")
        ids("saved_original_queue")
        ids("favorite_songs")?.let { require(it.size == it.toSet().size) }
        values["saved_queue_index"]?.let { require(it == -1 || queue != null && it as Int in queue.indices) }
    }

    companion object {
        private val runtimeStores = setOf("library_scan_metadata", "rhythm_stats_db_bridge", "widget_prefs")
        private val runtimeKey = Regex("(?i)auto_play|auto_connect|auto_fetch|scrobble|notification|sync_uri|grant|pending_|widget_auto|playback_position|_completed$")
        private val heldTables = setOf("offline_tracks", "pending_scrobbles")

        fun integrity(db: SupportSQLiteDatabase) {
            db.query("PRAGMA integrity_check").use { check(it.moveToFirst() && it.getString(0) == "ok") }
            db.query("PRAGMA foreign_key_check").use { check(!it.moveToFirst()) }
            db.query("SELECT 1 FROM playlist_songs GROUP BY playlistId,orderIndex HAVING count(*)>1 OR orderIndex<0").use {
                check(!it.moveToFirst())
            }
            db.query("""SELECT 1 FROM personal_operations o WHERE
                (o.kind='edit' AND NOT EXISTS (SELECT 1 FROM personal_subjects s
                    JOIN personal_lyrics l ON s.subject=l.recordingId AND l.revision=o.generation
                    WHERE s.operation=o.id AND l.part=0))
                OR NOT EXISTS (SELECT 1 FROM personal_subjects WHERE operation=o.id)
                OR NOT EXISTS (SELECT 1 FROM personal_effects WHERE operation=o.id)
                OR EXISTS (SELECT 1 FROM personal_subjects s WHERE s.operation=o.id AND
                    ((s.reserved IS NOT NULL) != (o.state='running') OR s.reserved!=1))
                OR EXISTS (SELECT 1 FROM personal_effects e WHERE e.operation=o.id AND
                    ((o.state='verified' AND e.state!='verified') OR
                     (e.state='verified' AND e.observed IS NOT e.expected) OR
                     (o.state IN ('held','cancelled','stale') AND e.state IN ('queued','intent'))))
                LIMIT 1""").use { check(!it.moveToFirst()) }
            db.query("SELECT slot,revision,epoch,payload FROM personal_checkpoint").use { rows ->
                if (rows.moveToFirst()) {
                    check(rows.count == 1 && rows.getLong(0) == 1L && rows.getLong(1) >= 0 && rows.getLong(2) >= 0)
                    if (!rows.isNull(3)) SavedQueue.decode(rows.getString(3))
                }
            }
            db.query("SELECT songId,ordinal FROM personal_favorites ORDER BY ordinal").use { rows ->
                // Confirmed deletion removes a favorite without renumbering the survivors.
                var previous = -1L
                while (rows.moveToNext()) {
                    val ordinal = rows.getLong(1)
                    check(rows.getString(0).isNotBlank() && ordinal > previous)
                    previous = ordinal
                }
            }
            db.query("""SELECT 1 FROM personal_recordings r
                LEFT JOIN personal_bindings b ON b.recordingId=r.id AND b.active=1
                LEFT JOIN songs s ON s.id=r.id
                WHERE (r.status='active') != (b.recordingId IS NOT NULL)
                    OR (r.status='active' AND (s.id IS NULL OR b.locator != s.uri
                        OR r.uri != s.uri OR s.dateAdded != COALESCE(r.originalMs, 0)))
                LIMIT 1""").use { check(!it.moveToFirst()) }
            db.query("""SELECT 1 FROM personal_bindings
                WHERE (active IS NOT NULL AND active != 1) OR (active IS NULL) != (validUntil IS NOT NULL)
                    OR length(sha256) != 64 OR version < 1 LIMIT 1""").use { check(!it.moveToFirst()) }
            db.execSQL("INSERT INTO songs_fts(songs_fts) VALUES('integrity-check')")
        }
    }
}
