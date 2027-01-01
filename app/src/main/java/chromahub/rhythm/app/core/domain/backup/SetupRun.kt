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
    val published: String? = null,
    val baseline: String? = null,
    val manifest: String? = null,
    val provider: String? = null,
    val generated: String? = null
)

@Entity(tableName = "setup_job")
internal data class SetupJob(
    @PrimaryKey val name: String,
    val runId: String,
    val revision: String,
    val parent: String? = null,
    val outcome: String? = null,
    val attempts: Int = 0,
    val input: String? = null,
    val detail: String? = null
)

internal val SetupJob.finished get() = outcome in setOf("verified", "kept", "excluded", "no-match", "unsupported", "deferred")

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

    @Query("""UPDATE setup_job SET outcome=:result, detail=:detail, attempts=attempts+1
        WHERE name=:name AND runId=:id AND revision=:revision AND (outcome IS NULL OR outcome IN ('offline','review','rights'))
        AND EXISTS(SELECT 1 FROM setup_run WHERE id=:id AND published IS NULL)""")
    abstract fun settle(name: String, id: String, revision: String, result: String?, detail: String? = null): Int

    @Transaction
    open fun begin(next: SetupRun) {
        val old = run()
        check(old == null || old.published == null && old.id == next.id && old.source == next.source)
        check(next.published == null && next.enrollment == null)
        val previous = jobs().filter { it.finished }
        clearJobs()
        save(next)
        enroll(previous.filter { it.parent != null && it.input != null })
        enroll(listOf("source", "scan", "artists", "history", "playlists", "references", "preferences", "verify").map {
            val reuse = it == "source" || it == "history" && next.baseline != null
            if (reuse) previous.singleOrNull { row -> row.name == it }?.copy(revision = next.revision)
                ?: SetupJob(it, next.id, next.revision)
            else SetupJob(it, next.id, next.revision)
        })
    }

    @Transaction
    open fun planPlaylists(expected: SetupRun, ids: String): SetupRun {
        check(expected == run() && expected.published == null && expected.generated == null)
        return expected.copy(generated = ids).also(::save)
    }

    @Transaction
    open fun pin(expected: SetupRun, baseline: String): SetupRun {
        check(expected == run() && expected.published == null)
        if (expected.baseline != null) {
            check(expected.baseline == baseline)
            return expected
        }
        return expected.copy(baseline = baseline).also(::save)
    }

    @Transaction
    open fun closeEnrollment(expected: SetupRun, children: List<SetupJob>): SetupRun {
        check(expected == run() && expected.enrollment == null && expected.published == null)
        check(children.all { it.parent == "scan" && it.runId == expected.id && it.revision == expected.revision })
        val previous = jobs().associateBy { it.name }
        clearJobs()
        enroll(previous.values.filter { it.parent == null })
        enroll(children.map { child ->
            val prior = previous[child.name]
            if (child.input != null && child.input == prior?.input && prior.finished)
                prior.copy(revision = expected.revision) else child
        })
        val closed = expected.copy(enrollment = fingerprint(jobs()))
        save(closed)
        return closed
    }

    @Transaction
    open fun publish(expected: SetupRun, revision: String, source: String?, manifest: String? = null) {
        check(expected == run() && expected.published == null && revision == expected.revision && source == expected.source)
        val selected = selection() ?: RestoreState()
        check(selected.active == source && selected.pending == null &&
            selected.checkpoint == if (source == null) "original" else "active")
        val all = jobs()
        check(expected.enrollment == fingerprint(all) && all.isNotEmpty())
        val deferred = source != null && all.single { it.name == "source" }.detail == "defer-analysis"
        check(all.all {
            it.runId == expected.id && it.revision == revision && when (it.outcome) {
                "verified" -> true
                "deferred" -> deferred && it.parent == "scan" &&
                    (it.name.startsWith("quality/") || it.name == "duplicates")
                "unsupported" -> it.name.startsWith("quality/")
                "excluded", "no-match", "kept" -> it.name.substringBefore('/') in
                    setOf("lyrics", "review", "duplicates", "export", "identify", "cover")
                else -> false
            }
        })
        check((expected.baseline == null) == (manifest == null))
        val sealed = expected.copy(manifest = manifest)
        save(sealed.copy(published = publication(sealed)))
    }

    private fun fingerprint(jobs: List<SetupJob>) =
        BackupArchive.sha256Hex(jobs.joinToString("\n") { "${it.name}:${it.parent}:${it.input}" }.toByteArray())

    private fun publication(run: SetupRun): String {
        val fields = listOf(run.id, run.installation, run.source, run.zone, run.search,
            run.cutoff, run.revision, run.enrollment)
        // Preserve a valid v2 publication across an in-place upgrade.
        val proof = if (run.baseline == null) fields else fields + listOf(run.baseline, run.manifest, run.provider, run.generated)
        return BackupArchive.sha256Hex(proof.joinToString("|").toByteArray())
    }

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
        val state = catalog.selection().read() ?: RestoreState()
        if (state.pending != null || state.checkpoint != (if (state.active == null) "original" else "active")) return null
        val run = catalog.setup().admitted(identity.readText(), state.active) ?: return null
        if (run.baseline != null) {
            val seal = run.manifest ?: return null
            val lineage = context.noBackupFilesDir.resolve("snapshot-source")
            if (!lineage.isFile || !setupBox.isEncrypted(seal) ||
                !setupBox.decrypt(seal).startsWith("${run.id}/${lineage.readText()}/")) return null
        }
        val db = if (run.source == null) context.getDatabasePath("rhythm_database")
            else directory.resolve(run.id).resolve("library.db")
        run.takeIf { db.isFile && db.length() > 0 }
    } finally { catalog.close() }
}
