package chromahub.rhythm.app.features.local.data.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.core.domain.backup.SnapshotStores

/** A frozen comparison, scoped to one library or one immutable input archive. */
@Entity(tableName = "personal_history")
data class HistoryBatch(
    @PrimaryKey val batch: String, val lineage: String?, val cutoff: Long?, val zone: String?,
    val policy: Int, val coverage: String, val digest: String
)

@Entity(tableName = "personal_history_rows", primaryKeys = ["batch", "store", "ordinal"],
    foreignKeys = [ForeignKey(entity = HistoryBatch::class, parentColumns = ["batch"], childColumns = ["batch"])],
    indices = [Index("batch", "store", "sourceKey")])
data class HistoryRow(
    val batch: String, val store: String, val ordinal: Long, val sourceKey: String,
    val raw: String, val digest: String
)

// Original IDs are historical values, never foreign keys to the current song cache.
@Entity(tableName = "personal_occurrences", primaryKeys = ["batch", "token"],
    foreignKeys = [ForeignKey(entity = HistoryBatch::class, parentColumns = ["batch"], childColumns = ["batch"])],
    indices = [Index("batch", "jsonOrdinal", unique = true), Index("batch", "spanOrdinal", unique = true),
        Index("recordingId", "timestamp"), Index("batch", "originalId", "timestamp")])
data class HistoryOccurrence(
    val batch: String, val token: String, val jsonOrdinal: Long?, val spanOrdinal: Long?,
    val originalId: String?, val timestamp: Long?, val recordingId: String?, val binding: Long?,
    val metadataRevision: Long?, val segment: String?
)

@Entity(tableName = "personal_intervals", primaryKeys = ["batch", "token", "sequence"],
    foreignKeys = [ForeignKey(entity = HistoryOccurrence::class,
        parentColumns = ["batch", "token"], childColumns = ["batch", "token"])],
    indices = [Index("startMs")])
data class HistoryInterval(
    val batch: String, val token: String, val sequence: Long, val startMs: Long?,
    val endMs: Long?, val declaredMs: Long?, val checkpoint: Long
)

@Entity(tableName = "personal_balances", primaryKeys = ["batch", "store", "ordinal", "subject"],
    foreignKeys = [ForeignKey(entity = HistoryRow::class, parentColumns = ["batch", "store", "ordinal"],
        childColumns = ["batch", "store", "ordinal"])])
data class HistoryBalance(
    val batch: String, val store: String, val ordinal: Long, val subject: String, val plays: Long?,
    val durationMs: Long?, val undatedPlays: Long?, val undatedMs: Long?
)

@Entity(tableName = "personal_history_reviews", primaryKeys = ["batch", "proof", "revision"],
    foreignKeys = [ForeignKey(entity = HistoryBatch::class, parentColumns = ["batch"], childColumns = ["batch"])])
data class HistoryDecision(
    val batch: String, val proof: String, val revision: Long, val decision: String, val decidedAt: Long
)

@Dao
interface HistoryDao {
    @Query("SELECT * FROM personal_history ORDER BY batch")
    suspend fun batches(): List<HistoryBatch>

    @Query("SELECT * FROM personal_history_rows WHERE batch=:batch ORDER BY store,ordinal")
    suspend fun rows(batch: String): List<HistoryRow>

    @Query("SELECT * FROM personal_occurrences WHERE batch=:batch ORDER BY token")
    suspend fun occurrences(batch: String): List<HistoryOccurrence>

    @Query("SELECT * FROM personal_intervals WHERE batch=:batch ORDER BY token,sequence")
    suspend fun intervals(batch: String): List<HistoryInterval>

    @Query("SELECT * FROM personal_balances WHERE batch=:batch ORDER BY store,ordinal,subject")
    suspend fun balances(batch: String): List<HistoryBalance>

    @Query("SELECT * FROM personal_history_reviews WHERE batch=:batch ORDER BY proof,revision")
    suspend fun decisions(batch: String): List<HistoryDecision>

    @Insert suspend fun insert(value: HistoryBatch)
    @Insert suspend fun preserve(rows: List<HistoryRow>)
    @Insert suspend fun indexOccurrences(rows: List<HistoryOccurrence>)
    @Insert suspend fun indexIntervals(rows: List<HistoryInterval>)
    @Insert suspend fun indexBalances(rows: List<HistoryBalance>)
    @Insert suspend fun record(value: HistoryDecision)
}

internal val historyMigration = object : Migration(14, 15) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (db.version == 14) {
            db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                check(it.moveToFirst() && it.getString(0) == SnapshotStores.schemas[14])
            }
        }
        val parent = "FOREIGN KEY(batch) REFERENCES personal_history(batch)"
        db.execSQL("""CREATE TABLE personal_history (batch TEXT NOT NULL PRIMARY KEY, lineage TEXT,
            cutoff INTEGER, zone TEXT, policy INTEGER NOT NULL, coverage TEXT NOT NULL, digest TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE personal_history_rows (batch TEXT NOT NULL, store TEXT NOT NULL,
            ordinal INTEGER NOT NULL, sourceKey TEXT NOT NULL, raw TEXT NOT NULL, digest TEXT NOT NULL,
            PRIMARY KEY(batch,store,ordinal), $parent)""")
        db.execSQL("""CREATE INDEX index_personal_history_rows_batch_store_sourceKey
            ON personal_history_rows(batch,store,sourceKey)""")
        db.execSQL("""CREATE TABLE personal_occurrences (batch TEXT NOT NULL, token TEXT NOT NULL,
            jsonOrdinal INTEGER, spanOrdinal INTEGER, originalId TEXT, timestamp INTEGER, recordingId TEXT,
            binding INTEGER, metadataRevision INTEGER, segment TEXT, PRIMARY KEY(batch,token), $parent)""")
        for (column in listOf("jsonOrdinal", "spanOrdinal")) {
            db.execSQL("CREATE UNIQUE INDEX index_personal_occurrences_batch_$column ON personal_occurrences(batch,$column)")
        }
        db.execSQL("CREATE INDEX index_personal_occurrences_recordingId_timestamp ON personal_occurrences(recordingId,timestamp)")
        db.execSQL("CREATE INDEX index_personal_occurrences_batch_originalId_timestamp ON personal_occurrences(batch,originalId,timestamp)")
        db.execSQL("""CREATE TABLE personal_intervals (batch TEXT NOT NULL, token TEXT NOT NULL,
            sequence INTEGER NOT NULL, startMs INTEGER, endMs INTEGER, declaredMs INTEGER, checkpoint INTEGER NOT NULL,
            PRIMARY KEY(batch,token,sequence), FOREIGN KEY(batch,token) REFERENCES personal_occurrences(batch,token))""")
        db.execSQL("CREATE INDEX index_personal_intervals_startMs ON personal_intervals(startMs)")
        db.execSQL("""CREATE TABLE personal_balances (batch TEXT NOT NULL, store TEXT NOT NULL,
            ordinal INTEGER NOT NULL, subject TEXT NOT NULL, plays INTEGER, durationMs INTEGER,
            undatedPlays INTEGER, undatedMs INTEGER, PRIMARY KEY(batch,store,ordinal,subject),
            FOREIGN KEY(batch,store,ordinal) REFERENCES personal_history_rows(batch,store,ordinal))""")
        db.execSQL("""CREATE TABLE personal_history_reviews (batch TEXT NOT NULL, proof TEXT NOT NULL,
            revision INTEGER NOT NULL, decision TEXT NOT NULL, decidedAt INTEGER NOT NULL,
            PRIMARY KEY(batch,proof,revision), $parent)""")
    }
}
