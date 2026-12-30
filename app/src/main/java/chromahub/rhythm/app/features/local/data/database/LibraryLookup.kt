package chromahub.rhythm.app.features.local.data.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.core.domain.backup.SnapshotStores
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import kotlinx.coroutines.flow.Flow

// One current input per stage. No credentials, audio fingerprints or lyric bodies.
@Entity(tableName = "personal_lookups", primaryKeys = ["recordingId", "kind"],
    indices = [Index("state", "afterMs")],
    foreignKeys = [ForeignKey(entity = Recording::class, parentColumns = ["id"], childColumns = ["recordingId"])])
data class LibraryLookup(
    val recordingId: String, val kind: String, val input: String,
    val state: String = "queued", val attempts: Int = 0, val afterMs: Long = 0,
    val evidence: String? = null
)

@Dao
interface LookupDao {
    @Query("SELECT * FROM personal_lookups WHERE recordingId=:id")
    suspend fun rows(id: String): List<LibraryLookup>

    @Query("SELECT * FROM personal_lookups WHERE recordingId IN (:ids)")
    suspend fun rows(ids: List<String>): List<LibraryLookup>

    data class Edit(val recordingId: String, val revision: Long)

    @Query("SELECT recordingId,MAX(revision) AS revision FROM personal_lyrics WHERE recordingId IN (:ids) GROUP BY recordingId")
    suspend fun edits(ids: List<String>): List<Edit>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(rows: List<LibraryLookup>)

    @Query("DELETE FROM personal_lookups WHERE recordingId NOT IN (SELECT id FROM personal_recordings WHERE status='active')")
    suspend fun prune()

    @Query("""SELECT * FROM personal_lookups WHERE state='queued' AND afterMs<=:now
        ORDER BY afterMs,rowid LIMIT 32""")
    suspend fun pending(now: Long): List<LibraryLookup>

    @Query("""UPDATE personal_lookups SET state='queued',afterMs=0,attempts=0,evidence=NULL
        WHERE recordingId=:id AND kind='review' AND state!='queued'""")
    suspend fun revisit(id: String)

    @Query("""SELECT COUNT(*) FROM personal_lookups
        WHERE state NOT IN ('local','kept','excluded','unsupported','miss','timed','plain','instrumental')""")
    suspend fun unsettled(): Int

    @Query("SELECT MIN(afterMs) FROM personal_lookups WHERE state='queued'")
    suspend fun next(): Long?

    @Query("SELECT COUNT(*) FROM personal_lookups WHERE state='queued'")
    fun remaining(): Flow<Int>

    @Query("""UPDATE personal_lookups SET state=:state, attempts=attempts+1, afterMs=:after, evidence=:evidence
        WHERE recordingId=:id AND kind=:kind AND input=:input AND state='queued' AND attempts=:attempts""")
    suspend fun settle(id: String, kind: String, input: String, attempts: Int, state: String, after: Long,
                       evidence: String?): Int
}

internal val lookupMigration = object : Migration(19, 20) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (db.version == 19) db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
            check(it.moveToFirst() && it.getString(0) == SnapshotStores.schemas[19])
        }
        db.execSQL("""CREATE TABLE personal_lookups (recordingId TEXT NOT NULL, kind TEXT NOT NULL,
            input TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL, afterMs INTEGER NOT NULL,
            evidence TEXT, PRIMARY KEY(recordingId,kind), FOREIGN KEY(recordingId) REFERENCES personal_recordings(id))""")
        db.execSQL("CREATE INDEX index_personal_lookups_state_afterMs ON personal_lookups(state,afterMs)")
    }
}
