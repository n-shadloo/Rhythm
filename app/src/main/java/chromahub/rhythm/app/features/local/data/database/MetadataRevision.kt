package chromahub.rhythm.app.features.local.data.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.core.domain.backup.BackupArchive
import chromahub.rhythm.app.core.domain.backup.SnapshotStores
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.network.validateFront
import chromahub.rhythm.app.shared.data.repository.historyHash
import java.util.Base64

@Entity(tableName = "personal_metadata", primaryKeys = ["recordingId", "revision"],
    foreignKeys = [ForeignKey(entity = Recording::class, parentColumns = ["id"], childColumns = ["recordingId"])])
data class MetadataRevision(
    val recordingId: String, val revision: Long, val payload: String, val digest: String
) {
    fun verify() {
        check(revision > 0 && digest == "$recordingId/$revision/$payload".historyHash())
    }
}

// Content-addressed, private thumbnails. A later edit or undo can refer to an earlier image.
@Entity(tableName = "personal_fronts", primaryKeys = ["digest"])
data class ReleaseFront(val digest: String, val data: String) {
    fun bytes() = Base64.getDecoder().decode(data).also {
        check(BackupArchive.sha256Hex(it) == digest)
        validateFront(it)
    }
}

internal val metadataMigration = object : Migration(18, 19) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (db.version == 18) db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
            check(it.moveToFirst() && it.getString(0) == SnapshotStores.schemas[18])
        }
        db.execSQL("""CREATE TABLE personal_metadata (recordingId TEXT NOT NULL, revision INTEGER NOT NULL,
            payload TEXT NOT NULL, digest TEXT NOT NULL, PRIMARY KEY(recordingId,revision),
            FOREIGN KEY(recordingId) REFERENCES personal_recordings(id))""")
        db.execSQL("CREATE TABLE personal_fronts (digest TEXT NOT NULL PRIMARY KEY, data TEXT NOT NULL)")
    }
}
