package chromahub.rhythm.app.features.local.data.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert

/** Immutable input tuples. A missing recording is deliberately not a foreign key violation. */
@Entity(tableName = "personal_links", primaryKeys = ["source", "ordinal"])
data class SavedLink(val source: String, val ordinal: Int, val songId: String?, val original: String)

@Entity(tableName = "personal_favorites")
data class Favorite(@PrimaryKey val songId: String, val ordinal: Int)

@Entity(tableName = "personal_checkpoint")
data class PlaybackCheckpoint(
    @PrimaryKey val slot: Int = 1,
    val revision: Long,
    val epoch: Long,
    val payload: String?
)

@Dao
interface SavedStateDao {
    @Insert
    suspend fun preserve(links: List<SavedLink>)

    @Query("SELECT original FROM personal_links WHERE source=:source ORDER BY ordinal")
    suspend fun parts(source: String): List<String>

    @Query("SELECT * FROM personal_links ORDER BY source, ordinal")
    suspend fun links(): List<SavedLink>

    @Query("SELECT songId FROM personal_favorites ORDER BY ordinal")
    suspend fun favorites(): List<String>

    @Query("DELETE FROM personal_favorites WHERE songId=:id")
    suspend fun removeFavorite(id: String)

    @Query("DELETE FROM personal_favorites")
    suspend fun clearFavorites()

    @Insert
    suspend fun insertFavorites(rows: List<Favorite>)

    @Query("SELECT * FROM personal_checkpoint WHERE slot=1")
    suspend fun checkpoint(): PlaybackCheckpoint?

    @Upsert
    suspend fun save(row: PlaybackCheckpoint)
}
