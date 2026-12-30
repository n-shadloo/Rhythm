package chromahub.rhythm.app.core.domain.backup

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import java.io.File

// Device-local selection is never portable. Only this one row can publish a
// generation. A crash while filling a new directory cannot change either ID.
@Entity(tableName = "personal_restore")
internal data class RestoreState(
    @PrimaryKey val slot: Int = 1,
    val active: String? = null,
    val rescue: String? = null,
    val pending: String? = null,
    val checkpoint: String = "original"
)

@Dao
internal interface RestoreSelection {
    @Query("SELECT * FROM personal_restore WHERE slot = 1")
    fun read(): RestoreState?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun write(state: RestoreState)
}

@Database(
    entities = [RestoreState::class, SetupRun::class, SetupJob::class],
    version = 3, exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3)]
)
internal abstract class RestoreCatalog : RoomDatabase() {
    abstract fun selection(): RestoreSelection
    abstract fun setup(): SetupDao

    companion object {
        fun open(context: Context, directory: File) = Room.databaseBuilder(
            context, RestoreCatalog::class.java, directory.resolve("selection.db").absolutePath
        ).setJournalMode(JournalMode.TRUNCATE).build()
    }
}
