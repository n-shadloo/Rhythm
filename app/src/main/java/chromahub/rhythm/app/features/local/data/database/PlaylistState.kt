package chromahub.rhythm.app.features.local.data.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

// Keep revisions after removal. A stale edit cannot recreate a deleted parent.
@Entity(tableName = "personal_playlist_versions")
data class PlaylistVersion(@PrimaryKey val id: String, val revision: Long)

@Entity(tableName = "personal_deletions")
data class Deletion(
    @PrimaryKey val operation: String, val songId: String, val version: Long,
    val installation: String, val locator: String, val digest: String, val stage: String
)

@Entity(tableName = "personal_missing")
data class Missing(@PrimaryKey val songId: String, val checks: Int)

@Entity(tableName = "personal_documents")
data class ManagedDocument(
    @PrimaryKey val uri: String, val playlistId: String, val digest: String, val revision: Long,
    val members: String, val locations: String, val state: String
)

@Dao
interface PlaylistState {
    @Query("SELECT revision FROM personal_playlist_versions WHERE id=:id")
    suspend fun revision(id: String): Long?

    @Upsert suspend fun save(row: PlaylistVersion)
    @Upsert suspend fun save(row: ManagedDocument)
    @Query("SELECT * FROM personal_documents ORDER BY uri")
    suspend fun documents(): List<ManagedDocument>

    @Query("SELECT * FROM personal_documents WHERE playlistId=:id")
    suspend fun documents(id: String): List<ManagedDocument>

    @Query("SELECT * FROM personal_documents WHERE uri=:uri")
    suspend fun document(uri: String): ManagedDocument?

    @Insert suspend fun begin(row: Deletion)
    @Query("SELECT * FROM personal_deletions WHERE operation=:op")
    suspend fun operation(op: String): Deletion?

    @Query("UPDATE personal_deletions SET stage=:next WHERE operation=:op AND stage=:expected")
    suspend fun advance(op: String, expected: String, next: String): Int

    @Query("SELECT * FROM personal_deletions WHERE stage='provider'")
    suspend fun pending(): List<Deletion>

    @Query("SELECT id FROM personal_recordings WHERE status='deleted'")
    suspend fun deleted(): List<String>

    @Query("SELECT id FROM personal_recordings WHERE status IN ('deleted','merged','superseded')")
    suspend fun retired(): List<String>

    @Query("SELECT DISTINCT songId FROM playlist_songs WHERE songId NOT IN (SELECT id FROM songs)")
    suspend fun unavailable(): List<String>

    @Query("SELECT * FROM personal_missing")
    suspend fun missing(): List<Missing>

    @Query("DELETE FROM personal_missing")
    suspend fun clearMissing()

    @Insert suspend fun track(rows: List<Missing>)
}

internal val playlistMigration = object : Migration(17, 18) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE personal_playlist_versions (id TEXT NOT NULL PRIMARY KEY,
            revision INTEGER NOT NULL)""")
        db.execSQL("""CREATE TABLE personal_deletions (operation TEXT NOT NULL PRIMARY KEY,
            songId TEXT NOT NULL, version INTEGER NOT NULL, installation TEXT NOT NULL,
            locator TEXT NOT NULL, digest TEXT NOT NULL, stage TEXT NOT NULL)""")
        db.execSQL("""CREATE TABLE personal_missing (songId TEXT NOT NULL PRIMARY KEY, checks INTEGER NOT NULL)""")
        db.execSQL("""CREATE TABLE personal_documents (uri TEXT NOT NULL PRIMARY KEY,
            playlistId TEXT NOT NULL, digest TEXT NOT NULL, revision INTEGER NOT NULL,
            members TEXT NOT NULL, locations TEXT NOT NULL, state TEXT NOT NULL)""")
    }
}
