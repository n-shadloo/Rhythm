package chromahub.rhythm.app.features.local.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import chromahub.rhythm.app.features.local.data.database.entity.LyricPart
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject

@Dao
interface WorkDao {
    @Insert suspend fun insert(work: RecordingWork)
    @Insert suspend fun enroll(subjects: List<WorkSubject>)
    @Insert suspend fun attach(children: List<WorkEffect>)
    @Update suspend fun update(work: RecordingWork)
    @Update suspend fun update(child: WorkEffect)

    data class Merge(val operation: String, val subject: String, val incumbent: String)

    @Query("""SELECT s.operation,s.subject,o.generation AS incumbent FROM personal_operations o
        JOIN personal_subjects s ON o.id=s.operation WHERE o.kind='merge-v1' AND o.state='verified'
        ORDER BY o.rowid DESC,s.subject""")
    suspend fun merges(): List<Merge>

    @Query("""SELECT generation FROM personal_operations WHERE kind='audio-v1'
        AND state IN ('switched','active','restoring','rebound','interrupted')""")
    suspend fun switched(): List<String>

    @Query("SELECT * FROM personal_operations WHERE kind='audio-v1' AND installation=:source ORDER BY rowid DESC")
    suspend fun upgrades(source: String): List<RecordingWork>

    @Query("""SELECT * FROM personal_operations WHERE kind='audio-v1' AND generation=:id
        AND state='active' ORDER BY rowid DESC LIMIT 1""")
    suspend fun activeUpgrade(id: String): RecordingWork?

    @Query("SELECT * FROM personal_operations WHERE id=:id")
    suspend fun work(id: String): RecordingWork?

    @Query("SELECT * FROM personal_subjects WHERE operation=:id ORDER BY subject")
    suspend fun subjects(id: String): List<WorkSubject>

    @Query("SELECT * FROM personal_effects WHERE operation=:id ORDER BY name")
    suspend fun children(id: String): List<WorkEffect>

    @Query("SELECT operation FROM personal_subjects WHERE subject=:subject AND reserved=1")
    suspend fun owner(subject: String): String?

    @Query("UPDATE personal_subjects SET reserved=:reserved WHERE operation=:id")
    suspend fun reserve(id: String, reserved: Boolean?)

    @Query("""UPDATE personal_effects SET state=:state WHERE operation=:id AND state!='verified'""")
    suspend fun stopChildren(id: String, state: String)

    @Query("""SELECT * FROM personal_operations WHERE state IN ('queued','running')
        AND kind=:kind AND installation=:installation ORDER BY rowid LIMIT 32""")
    suspend fun pending(installation: String, kind: String = "inventory"): List<RecordingWork>

    @Query("""SELECT DISTINCT s.subject FROM personal_operations o
        JOIN personal_subjects s ON s.operation=o.id JOIN personal_effects e ON e.operation=o.id
        WHERE o.kind='inventory' AND e.name='arrival' AND o.generation LIKE :run || '/%'""")
    suspend fun introduced(run: String): List<String>

    @Query("""SELECT count(*) FROM personal_operations WHERE generation=:generation AND state!='verified'""")
    suspend fun unfinished(generation: String): Int

    @Query("""SELECT o.* FROM personal_operations o JOIN personal_subjects s ON s.operation=o.id
        WHERE o.kind='flac-v1' AND o.installation=:installation AND s.subject=:id
        AND o.state IN ('running','verified','restored','disposing') ORDER BY o.rowid DESC""")
    suspend fun tags(installation: String, id: String): List<RecordingWork>

    @Query("""SELECT count(*) FROM personal_deletions WHERE songId=:id
        AND stage IN ('intent','consent','provider')""")
    suspend fun deleting(id: String): Int

    data class Timing(val id: String, val digest: String, val original: String)

    @Query("""SELECT s.subject AS id, e.expected AS digest, t.expected AS original
        FROM personal_operations o JOIN personal_subjects s ON o.id=s.operation
        JOIN personal_effects e ON o.id=e.operation AND e.name='staged'
        JOIN personal_effects t ON o.id=t.operation AND t.name='timing'
        WHERE s.subject IN (:ids) AND (o.kind='flac-v1' OR (o.kind='audio-v1' AND s.subject=o.generation))
        AND e.state='verified'
        AND t.state='verified' ORDER BY o.rowid""")
    suspend fun timings(ids: List<String>): List<Timing>

    suspend fun timing(id: String, digest: String) = timings(listOf(id)).lastOrNull { it.digest == digest }?.original

    @Query("""SELECT * FROM personal_operations WHERE kind='flac-v1' AND installation=:installation
        AND state IN ('running','disposing')""")
    suspend fun interruptedTags(installation: String): List<RecordingWork>

    @Insert suspend fun append(parts: List<LyricPart>)

    @Query("SELECT COALESCE(MAX(revision),0) FROM personal_lyrics WHERE recordingId=:id")
    suspend fun lyricRevision(id: String): Long

    @Query("""SELECT * FROM personal_lyrics WHERE recordingId=:id AND revision=(
        SELECT MAX(revision) FROM personal_lyrics WHERE recordingId=:id) ORDER BY part""")
    suspend fun lyrics(id: String): List<LyricPart>
}
