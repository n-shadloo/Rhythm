package chromahub.rhythm.app.core.domain.backup

import android.content.Context
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import java.time.ZoneId
import java.util.UUID

// Local authority lives only in noBackupFilesDir. Portable snapshots carry the
// library and evidence, never a run, a grant, a decision or a publication.
@Entity(tableName = "setup_run")
internal data class SetupRun(
    @PrimaryKey val slot: Int = 1,
    val id: String = UUID.randomUUID().toString(),
    val installation: String,
    val source: String?,
    val zone: String = ZoneId.systemDefault().id,
    val search: Boolean,
    val cutoff: Long,
    val revision: String,
    val enrollment: String? = null,
    val published: String? = null
)

@Entity(tableName = "setup_job")
internal data class SetupJob(
    @PrimaryKey val name: String,
    val runId: String,
    val revision: String,
    val parent: String? = null,
    val outcome: String? = null,
    val attempts: Int = 0
)

internal val SetupJob.finished get() = outcome in setOf("verified", "kept", "excluded", "no-match")

@Dao
internal abstract class SetupDao {
    @Query("SELECT * FROM setup_run WHERE slot=1")
    abstract fun run(): SetupRun?

    @Query("SELECT * FROM personal_restore WHERE slot=1")
    abstract fun selection(): RestoreState?

    @Query("SELECT * FROM setup_job ORDER BY name")
    abstract fun jobs(): List<SetupJob>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun save(run: SetupRun)

    @Insert
    protected abstract fun enroll(jobs: List<SetupJob>)

    @Query("DELETE FROM setup_job")
    abstract fun clearJobs()

    @Query("DELETE FROM setup_run")
    abstract fun reset()

    @Query("""UPDATE setup_job SET outcome=:result, attempts=attempts+1
        WHERE name=:name AND runId=:id AND revision=:revision AND (outcome IS NULL OR outcome IN ('offline','review','rights'))
        AND EXISTS(SELECT 1 FROM setup_run WHERE id=:id AND published IS NULL)""")
    abstract fun settle(name: String, id: String, revision: String, result: String?): Int

    @Transaction
    open fun begin(next: SetupRun) {
        val old = run()
        check(old == null || old.published == null && old.id == next.id && old.source == next.source)
        check(next.published == null && next.enrollment == null)
        clearJobs()
        save(next)
        enroll(listOf("source", "scan", "artists", "history", "playlists", "references", "preferences", "verify").map {
            SetupJob(it, next.id, next.revision)
        })
    }

    @Transaction
    open fun closeEnrollment(expected: SetupRun, children: List<SetupJob>): SetupRun {
        check(expected == run() && expected.enrollment == null && expected.published == null)
        check(children.all { it.parent == "scan" && it.runId == expected.id && it.revision == expected.revision })
        enroll(children)
        val closed = expected.copy(enrollment = fingerprint(jobs()))
        save(closed)
        return closed
    }

    @Transaction
    open fun publish(expected: SetupRun, revision: String, source: String?) {
        check(expected == run() && expected.published == null && revision == expected.revision && source == expected.source)
        val selected = selection() ?: RestoreState()
        check(selected.active == source && selected.pending == null &&
            selected.checkpoint == if (source == null) "original" else "active")
        val all = jobs()
        check(expected.enrollment == fingerprint(all) && all.isNotEmpty())
        check(all.all {
            it.runId == expected.id && it.revision == revision &&
                (it.outcome == "verified" || it.name.startsWith("lyrics/") &&
                    it.outcome in setOf("excluded", "no-match", "kept"))
        })
        save(expected.copy(published = publication(expected)))
    }

    private fun fingerprint(jobs: List<SetupJob>) =
        BackupArchive.sha256Hex(jobs.joinToString("\n") { "${it.name}:${it.parent}" }.toByteArray())

    private fun publication(run: SetupRun) =
        BackupArchive.sha256Hex(listOf(run.id, run.installation, run.source, run.zone, run.search,
            run.cutoff, run.revision, run.enrollment).joinToString("|").toByteArray())

    fun admitted(identity: String, source: String?): SetupRun? = run()?.takeIf {
        it.installation == identity && it.source == source && it.enrollment != null && it.published == publication(it)
    }
}

internal fun installedRun(context: Context): SetupRun? {
    val directory = context.noBackupFilesDir.resolve("restore-v1")
    val identity = context.noBackupFilesDir.resolve("installation")
    if (!identity.isFile || !directory.resolve("selection.db").isFile) return null
    val catalog = RestoreCatalog.open(context, directory)
    return try {
        val run = catalog.setup().admitted(identity.readText(), catalog.selection().read()?.active) ?: return null
        val db = if (run.source == null) context.getDatabasePath("rhythm_database")
            else directory.resolve(run.id).resolve("library.db")
        run.takeIf { db.isFile }
    } finally { catalog.close() }
}
