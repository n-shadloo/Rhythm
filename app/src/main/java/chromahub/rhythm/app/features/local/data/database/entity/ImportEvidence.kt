package chromahub.rhythm.app.features.local.data.database.entity

import androidx.room.Entity

/**
 * A manifest and one inventory record per source store. Unmodified Room keys
 * (including rowid), preference keys and ordered file offsets retain identity
 * within that store. Held rows carry their original record instead of a job.
 */
@Entity(tableName = "personal_evidence", primaryKeys = ["archive", "store", "sourceKey"])
data class ImportEvidence(
    val archive: String,
    val store: String,
    val sourceKey: String,
    val payload: String
)
