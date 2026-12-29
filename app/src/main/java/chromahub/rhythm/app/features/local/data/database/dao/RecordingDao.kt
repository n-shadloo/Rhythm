package chromahub.rhythm.app.features.local.data.database.dao

import androidx.room.Dao
import chromahub.rhythm.app.features.local.data.database.MetadataRevision
import chromahub.rhythm.app.features.local.data.database.ReleaseFront
import chromahub.rhythm.app.features.local.data.database.CreditRevision
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.features.local.data.database.entity.VolumeInventory

@Dao
interface RecordingDao {
    @Insert suspend fun recordMetadata(row: MetadataRevision)

    @Query("SELECT * FROM personal_metadata WHERE recordingId=:id AND revision<:before ORDER BY revision DESC LIMIT 1")
    suspend fun metadata(id: String, before: Long = Long.MAX_VALUE): MetadataRevision?

    @Query("SELECT DISTINCT recordingId FROM personal_metadata")
    suspend fun metadataIds(): List<String>

    @Insert suspend fun insertFront(row: ReleaseFront)

    @Query("SELECT * FROM personal_fronts WHERE digest=:digest")
    suspend fun front(digest: String): ReleaseFront?

    @Insert suspend fun recordCredits(rows: List<CreditRevision>)

    @Query("SELECT * FROM personal_credit_revisions ORDER BY recordingId,revision")
    suspend fun credits(): List<CreditRevision>

    @Query("SELECT * FROM personal_credit_revisions WHERE recordingId=:id ORDER BY revision DESC LIMIT 1")
    suspend fun lastCredits(id: String): CreditRevision?

    @Query("SELECT * FROM personal_recordings WHERE id=:id")
    suspend fun recording(id: String): Recording?

    @Query("SELECT * FROM personal_bindings WHERE recordingId=:id ORDER BY version DESC LIMIT 1")
    suspend fun lastBinding(id: String): AssetBinding?

    @Query("SELECT * FROM personal_bindings WHERE recordingId=:id AND active=1")
    suspend fun binding(id: String): AssetBinding?

    @Query("SELECT * FROM personal_bindings WHERE recordingId=:id AND version=:version")
    suspend fun historicalBinding(id: String, version: Long): AssetBinding?

    @Query("SELECT recordingId FROM personal_bindings WHERE active=1 AND fileKey=:key")
    suspend fun ownersOfFile(key: String): List<String>

    @Query("SELECT recordingId FROM personal_bindings WHERE locator=:uri AND active=1")
    suspend fun owners(uri: String): List<String>

    @Query("SELECT recordingId FROM personal_bindings WHERE path=:path AND active=1")
    suspend fun ownersAtPath(path: String): List<String>

    data class Playable(@Embedded val song: SongEntity, val version: Long, val volume: String)

    @Query("""SELECT s.*,b.version,b.volume FROM songs s JOIN personal_recordings r ON r.id=s.id
        JOIN personal_bindings b ON b.recordingId=s.id AND b.active=1
        WHERE r.status='active' AND s.id IN (:ids) AND s.uri=b.locator AND s.path IS b.path""")
    suspend fun playableChunk(ids: List<String>): List<Playable>

    suspend fun playable(ids: List<String>) = ids.chunked(450).flatMap { playableChunk(it) }

    @Query("SELECT COALESCE(SUM(revision), 0) FROM personal_recordings")
    suspend fun revision(): Long

    @Query("SELECT * FROM personal_recordings WHERE id IN (:ids) AND status='active'")
    suspend fun active(ids: List<String>): List<Recording>

    @Query("SELECT * FROM personal_recordings")
    suspend fun recordings(): List<Recording>

    @Query("SELECT * FROM personal_recordings WHERE id IN (:ids)")
    suspend fun forStats(ids: List<String>): List<Recording>

    data class Origin(val recordingId: String, val firstSeen: Long)

    @Query("SELECT recordingId,validFrom AS firstSeen FROM personal_bindings WHERE version=1")
    suspend fun origins(): List<Origin>

    @Query("SELECT * FROM personal_bindings ORDER BY recordingId,version")
    suspend fun history(): List<AssetBinding>

    @Query("""SELECT b.* FROM personal_bindings b JOIN
        (SELECT recordingId, MAX(version) AS version FROM personal_bindings GROUP BY recordingId)
        USING (recordingId, version)""")
    suspend fun latest(): List<AssetBinding>

    // Closed versions named by an approved group remain aliases, even when the
    // preferred file subsequently moves to a different recording key.
    @Query("""SELECT DISTINCT b.* FROM personal_bindings b
        JOIN personal_subjects s ON s.subject=b.recordingId
        JOIN personal_operations o ON o.id=s.operation
        WHERE b.active IS NULL AND (
            (o.kind='merge-v1' AND o.state='verified' AND b.version=s.binding)
            OR (o.kind='audio-v1' AND EXISTS(SELECT 1 FROM personal_effects e
                WHERE e.operation=o.id AND e.name='staged')
                AND (b.version=s.binding OR (b.recordingId=o.generation AND b.version=s.binding+1))))""")
    suspend fun protectedAliases(): List<AssetBinding>

    @Query("SELECT * FROM personal_inventory ORDER BY volume")
    suspend fun inventory(): List<VolumeInventory>

    @Upsert
    suspend fun publish(volumes: List<VolumeInventory>)

    @Insert
    suspend fun insert(recordings: List<Recording>)

    // The update statement never includes originalRaw, originalMs or dateSource.
    data class Change(
        @Embedded val song: SongEntity,
        val status: String,
        val revision: Long,
        val metadataRevision: Long
    )

    @Update(entity = Recording::class)
    suspend fun applyChanges(changes: List<Change>)

    suspend fun update(recordings: List<Recording>) = applyChanges(recordings.map {
        Change(it.song, it.status, it.revision, it.metadataRevision)
    })

    @Insert
    suspend fun bind(bindings: List<AssetBinding>)

    @Query("""UPDATE personal_bindings SET active=NULL, validUntil=:until
        WHERE recordingId=:id AND active=1""")
    suspend fun close(id: String, until: Long)
}
