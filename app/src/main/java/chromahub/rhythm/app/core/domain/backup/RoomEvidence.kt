package chromahub.rhythm.app.core.domain.backup

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import com.google.gson.JsonObject

/** Query an already-open, isolated source. Do not open an old file through the live Room builder. */
object RoomEvidence {
    data class Inventory(val version: Int, val identity: String, val counts: Map<String, Long>)

    fun inspect(db: SupportSQLiteDatabase, visit: (String, JsonObject) -> Unit): Inventory =
        scan(db) { table, _, rows ->
            while (rows.moveToNext()) visit(table, row(rows))
        }

    internal fun export(db: SupportSQLiteDatabase, writer: ForkArchive.Writer): Inventory {
        require(db.version == 10)
        return scan(db) { table, mark, rows ->
            writer.entry("room/$table", mark) { sink ->
                var count = 0L
                while (rows.moveToNext()) {
                    val record = row(rows).toString()
                    require(!containsCredentials(record)) { "Credential-bearing Room reference" }
                    sink.write(record.toByteArray())
                    sink.write(10)
                    count++
                }
                count
            }
        }
    }

    private fun scan(db: SupportSQLiteDatabase, read: (String, Long, Cursor) -> Unit): Inventory {
        val version = db.version
        val identity = db.query("SELECT identity_hash FROM room_master_table WHERE id = 42").use {
            require(it.moveToFirst())
            it.getString(0)
        }
        require(identity == SnapshotStores.schemas[version]) { "Unsupported Room schema" }
        val tables = if (version == 9) SnapshotStores.base else SnapshotStores.current
        val present = db.query("SELECT name FROM sqlite_master WHERE type = 'table'").use { cursor ->
            buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }
        require(present.containsAll(tables.keys)) { "Incomplete Room schema" }
        val counts = mutableMapOf<String, Long>()
        for ((table, order) in tables) {
            val mark = db.query("SELECT MAX(rowid) FROM $table").use {
                check(it.moveToFirst())
                it.getLong(0)
            }
            db.query("SELECT rowid AS _rowid, * FROM $table ORDER BY $order").use { rows ->
                read(table, mark, rows)
                counts[table] = rows.count.toLong()
            }
        }
        return Inventory(version, identity, counts)
    }

    private fun row(rows: Cursor) = JsonObject().apply {
        for (i in 0 until rows.columnCount) {
            val key = rows.getColumnName(i)
            when (rows.getType(i)) {
                Cursor.FIELD_TYPE_NULL -> add(key, null)
                Cursor.FIELD_TYPE_INTEGER -> addProperty(key, rows.getLong(i))
                Cursor.FIELD_TYPE_FLOAT -> addProperty(key, rows.getDouble(i))
                Cursor.FIELD_TYPE_STRING -> addProperty(key, rows.getString(i))
                else -> error("Unsupported Room value")
            }
        }
    }
}
