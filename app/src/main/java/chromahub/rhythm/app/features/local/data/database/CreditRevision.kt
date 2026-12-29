package chromahub.rhythm.app.features.local.data.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.core.domain.backup.SnapshotStores
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.shared.data.repository.historyHash
import com.google.gson.Gson

/** Only attribution fields are reversible. Never restore a retired URI, binding or file date. */
@androidx.annotation.Keep
data class Credits(
    val title: String, val artist: String, val album: String, val albumId: String, val albumArtist: String?,
    val genre: String?, val year: Int, val artworkUri: String?
) {
    constructor(s: SongEntity) : this(s.title, s.artist, s.album, s.albumId, s.albumArtist, s.genre, s.year, s.artworkUri)

    fun applyTo(song: SongEntity) = song.copy(title = title, artist = artist, album = album, albumId = albumId,
        albumArtist = albumArtist, genre = genre, year = year, artworkUri = artworkUri)
}

@Entity(tableName = "personal_credit_revisions", primaryKeys = ["recordingId", "revision"],
    foreignKeys = [ForeignKey(entity = Recording::class, parentColumns = ["id"], childColumns = ["recordingId"])])
data class CreditRevision(
    val recordingId: String, val revision: Long, val prior: String, val updated: String, val digest: String
) {
    fun checkIntegrity() {
        check(digest == "$recordingId/$revision/$prior/$updated".historyHash())
        check(previous() != gson.fromJson(updated, Credits::class.java))
    }

    fun previous(): Credits = gson.fromJson(prior, Credits::class.java)

    companion object {
        private val gson = Gson()
        fun between(before: Recording, after: Recording): CreditRevision? {
            val prior = gson.toJson(Credits(before.song))
            val updated = gson.toJson(Credits(after.song))
            if (prior == updated) return null
            val id = before.song.id
            val revision = after.metadataRevision
            check(id == after.song.id && revision > before.metadataRevision)
            return CreditRevision(id, revision, prior, updated, "$id/$revision/$prior/$updated".historyHash())
        }
    }
}

internal val creditMigration = object : Migration(16, 17) {
    override fun migrate(db: SupportSQLiteDatabase) {
        if (db.version == 16) {
            db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                check(it.moveToFirst() && it.getString(0) == SnapshotStores.schemas[16])
            }
        }
        db.execSQL("""CREATE TABLE personal_credit_revisions (recordingId TEXT NOT NULL, revision INTEGER NOT NULL,
            prior TEXT NOT NULL, updated TEXT NOT NULL, digest TEXT NOT NULL, PRIMARY KEY(recordingId,revision),
            FOREIGN KEY(recordingId) REFERENCES personal_recordings(id))""")
    }
}
