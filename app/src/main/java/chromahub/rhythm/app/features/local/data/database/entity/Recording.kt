package chromahub.rhythm.app.features.local.data.database.entity

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/** The last effective metadata survives eviction from the searchable catalog. */
@Suppress("ROOM_EMBEDDED_ENTITY_INDEX_IS_DROPPED", "ROOM_EMBEDDED_PRIMARY_KEY_IS_DROPPED")
@Entity(tableName = "personal_recordings", primaryKeys = ["id"])
data class Recording(
    @Embedded val song: SongEntity,
    val originalRaw: Long?,
    val originalMs: Long?,
    val dateSource: String,
    val status: String,
    val revision: Long,
    val metadataRevision: Long
)

/**
 * Each binding is also the scoped alias history. Only an open binding has
 * active = 1. SQLite permits multiple NULLs in each of the unique indexes.
 */
@Entity(
    tableName = "personal_bindings",
    primaryKeys = ["recordingId", "version"],
    foreignKeys = [ForeignKey(entity = Recording::class, parentColumns = ["id"],
        childColumns = ["recordingId"], onDelete = ForeignKey.RESTRICT)],
    indices = [
        Index(value = ["recordingId", "active"], unique = true),
        Index(value = ["installation", "volume", "fileKey", "active"], unique = true),
        Index(value = ["installation", "namespace", "volume", "locator", "active"], unique = true),
        Index(value = ["installation", "namespace", "volume", "epoch", "alias", "active"], unique = true),
        Index(value = ["sha256"])
    ]
)
data class AssetBinding(
    val recordingId: String,
    val version: Long,
    @Embedded val asset: AssetEvidence,
    val validFrom: Long,
    val validUntil: Long?,
    val active: Boolean?
)

data class AssetEvidence(
    val installation: String,
    val namespace: String,
    val volume: String,
    val epoch: String,
    val alias: String,
    val locator: String,
    val path: String?,
    val generationAdded: Long?,
    val generationModified: Long?,
    val size: Long,
    val modifiedMs: Long,
    val rawAdded: Long?,
    val fileKey: String?,
    val sha256: String
)

@Entity(tableName = "personal_inventory", primaryKeys = ["volume"])
data class VolumeInventory(
    val volume: String,
    val epoch: String,
    val generation: Long?,
    val rawCount: Int,
    val eligibleCount: Int,
    val scannedAt: Long
)
