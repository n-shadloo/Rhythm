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

    @Query("""SELECT count(*) FROM personal_operations WHERE generation=:generation AND state!='verified'""")
    suspend fun unfinished(generation: String): Int

    @Insert suspend fun append(parts: List<LyricPart>)

    @Query("SELECT COALESCE(MAX(revision),0) FROM personal_lyrics WHERE recordingId=:id")
    suspend fun lyricRevision(id: String): Long

    @Query("""SELECT * FROM personal_lyrics WHERE recordingId=:id AND revision=(
        SELECT MAX(revision) FROM personal_lyrics WHERE recordingId=:id) ORDER BY part""")
    suspend fun lyrics(id: String): List<LyricPart>
}
