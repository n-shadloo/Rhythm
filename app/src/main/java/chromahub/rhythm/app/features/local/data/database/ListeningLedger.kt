package chromahub.rhythm.app.features.local.data.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.core.domain.backup.SnapshotStores
import java.time.Instant
import java.time.ZoneId

internal const val PLAY_MS = 5_000L

// Policy 1 measured alongside the old counters. Only policy 2 follows the verified cutoff.
internal const val LIVE_POLICY = 2
@Entity(tableName = "personal_listens", indices = [Index("mediaId", "startedMs"), Index("qualifiedDay"), Index("playing")])
data class Listen(
    @PrimaryKey val token: String, val installation: String, val slot: String, val namespace: String,
    val mediaId: String, val title: String?, val artist: String?, val album: String?,
    val zone: String, val startedMs: Long, val policy: Int = 1,
    val sequence: Long = 0, val durationMs: Long = 0, val qualifiedMs: Long? = null,
    val qualifiedDay: String? = null, val playing: Boolean = false, val ended: Boolean = false,
    val incomplete: Boolean = false
)

@Entity(tableName = "personal_listen_deltas", primaryKeys = ["token", "sequence"],
    foreignKeys = [ForeignKey(entity = Listen::class, parentColumns = ["token"], childColumns = ["token"])],
    indices = [Index("day", "startMs")])
data class ListenDelta(
    val token: String, val sequence: Long, val day: String, val startMs: Long, val durationMs: Long,
    val elapsedStartMs: Long, val clockShiftMs: Long, val binding: Long?, val rebind: String?
)

data class ListenChange(val listen: Listen, val deltas: List<ListenDelta>, val trackDuration: Long = 0)

@Dao
interface ListeningDao {
    @Query("SELECT * FROM personal_listens ORDER BY rowid DESC LIMIT 1")
    suspend fun latest(): Listen?

    @Query("SELECT * FROM personal_listens WHERE token=:token")
    suspend fun find(token: String): Listen?

    @Query("SELECT * FROM personal_listen_deltas WHERE token=:token ORDER BY sequence")
    suspend fun deltas(token: String): List<ListenDelta>

    @Query("UPDATE personal_listens SET playing=0, incomplete=1 WHERE playing=1")
    suspend fun interrupt(): Int

    @Upsert suspend fun save(listen: Listen)
    @Insert suspend fun append(deltas: List<ListenDelta>)

    @Transaction
    suspend fun commit(changes: List<ListenChange>): List<ListenChange> {
        val inserted = mutableListOf<ListenChange>()
        for (change in changes) {
            val (next, deltas) = change
            val old = find(next.token)
            val sequence = old?.sequence ?: 0L
            if (sequence >= next.sequence) continue
            check(old?.ended != true && next.sequence == sequence + deltas.size &&
                deltas.withIndex().all { (i, d) -> d.token == next.token && d.sequence == sequence + i + 1 })
            check(next.durationMs == (old?.durationMs ?: 0) + deltas.sumOf { it.durationMs })
            check(old?.qualifiedMs == null || old.qualifiedMs == next.qualifiedMs)
            save(next)
            append(deltas)
            inserted.add(change)
        }
        return inserted
    }
}

/** Check the counters against ordered, original facts before activating a portable copy. */
internal fun verifyListening(db: SupportSQLiteDatabase) {
    db.query("""SELECT l.token,l.policy,l.zone,l.sequence,l.durationMs,l.qualifiedMs,l.qualifiedDay,
        d.sequence,d.day,d.startMs,d.durationMs FROM personal_listens l
        LEFT JOIN personal_listen_deltas d ON d.token=l.token ORDER BY l.token,d.sequence""").use { rows ->
        var token: String? = null
        var sequence = 0L
        var duration = 0L
        var qualified: Long? = null
        var expected = 0L
        var zone = ZoneId.of("UTC")
        while (rows.moveToNext()) {
            if (token != rows.getString(0)) {
                check(sequence == expected && rows.getInt(1) in 1..LIVE_POLICY)
                token = rows.getString(0)
                zone = ZoneId.of(rows.getString(2))
                sequence = 0
                duration = 0
                qualified = null
                expected = rows.getLong(3)
            }
            val start = rows.getLong(9)
            val length = rows.getLong(10)
            check(length >= 0 && rows.getLong(7) == ++sequence && sequence <= expected)
            val date = Instant.ofEpochMilli(start).atZone(zone).toLocalDate()
            check(rows.getString(8) == date.toString() &&
                Math.addExact(start, length) <= date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
            val remaining = PLAY_MS - duration
            if (remaining in 1..length) qualified = start + remaining
            duration = Math.addExact(duration, length)
            if (sequence == expected) {
                check(duration == rows.getLong(4) && qualified == rows.getLong(5).takeUnless { rows.isNull(5) })
                check(rows.getString(6) == qualified?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() })
            }
        }
        check(sequence == expected)
    }
}

internal val listeningMigration = object : Migration(15, 16) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (db.version == 15) {
            db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                check(it.moveToFirst() && it.getString(0) == SnapshotStores.schemas[15])
            }
        }
        db.execSQL("""CREATE TABLE personal_listens (token TEXT NOT NULL PRIMARY KEY,
            installation TEXT NOT NULL, slot TEXT NOT NULL, namespace TEXT NOT NULL, mediaId TEXT NOT NULL,
            title TEXT, artist TEXT, album TEXT, zone TEXT NOT NULL, startedMs INTEGER NOT NULL,
            policy INTEGER NOT NULL, sequence INTEGER NOT NULL, durationMs INTEGER NOT NULL,
            qualifiedMs INTEGER, qualifiedDay TEXT, playing INTEGER NOT NULL, ended INTEGER NOT NULL,
            incomplete INTEGER NOT NULL)""")
        db.execSQL("CREATE INDEX index_personal_listens_mediaId_startedMs ON personal_listens(mediaId,startedMs)")
        db.execSQL("CREATE INDEX index_personal_listens_qualifiedDay ON personal_listens(qualifiedDay)")
        db.execSQL("CREATE INDEX index_personal_listens_playing ON personal_listens(playing)")
        db.execSQL("""CREATE TABLE personal_listen_deltas (token TEXT NOT NULL, sequence INTEGER NOT NULL,
            day TEXT NOT NULL, startMs INTEGER NOT NULL, durationMs INTEGER NOT NULL, elapsedStartMs INTEGER NOT NULL,
            clockShiftMs INTEGER NOT NULL, binding INTEGER, rebind TEXT, PRIMARY KEY(token,sequence),
            FOREIGN KEY(token) REFERENCES personal_listens(token))""")
        db.execSQL("CREATE INDEX index_personal_listen_deltas_day_startMs ON personal_listen_deltas(day,startMs)")
    }
}
