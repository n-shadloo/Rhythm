package chromahub.rhythm.app.features.local.data.database.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "personal_operations", indices = [Index("state", "kind")])
data class RecordingWork(
    @PrimaryKey val id: String,
    val kind: String,
    val installation: String,
    val generation: String,
    val state: String = "queued",
    val consent: String? = null,
    val cancelled: Boolean = false
)

@Entity(tableName = "personal_subjects", primaryKeys = ["operation", "subject"],
    foreignKeys = [ForeignKey(entity = RecordingWork::class, parentColumns = ["id"], childColumns = ["operation"])],
    indices = [Index("subject", "reserved", unique = true)])
data class WorkSubject(
    val operation: String,
    val subject: String,
    val revision: Long,
    val metadataRevision: Long,
    val binding: Long,
    val reserved: Boolean? = null
)

@Entity(tableName = "personal_effects", primaryKeys = ["operation", "name"],
    foreignKeys = [ForeignKey(entity = RecordingWork::class, parentColumns = ["id"], childColumns = ["operation"])])
data class WorkEffect(
    val operation: String,
    val name: String,
    val expected: String,
    val state: String = "queued",
    val attempts: Int = 0,
    val observed: String? = null
)

// Bounded parts keep even expanded word timings below Android's CursorWindow limit.
@Entity(tableName = "personal_lyrics", primaryKeys = ["recordingId", "revision", "part"],
    foreignKeys = [ForeignKey(entity = Recording::class, parentColumns = ["id"], childColumns = ["recordingId"])])
data class LyricPart(
    val recordingId: String,
    val revision: Long,
    val part: Int,
    val timing: String,
    val offsetMs: Int,
    val digest: String,
    val payload: String
)
