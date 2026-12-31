package chromahub.rhythm.app.core.domain.scan

import androidx.room.withTransaction
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** All normal app components run in one process. Room owns the reservations
 * across death. Ordered, bounded locks prevent two live executors from both
 * resuming the same intent, even through different database handles. */
internal class RecordingJournal(private val db: RhythmDatabase, private val installation: String) {
    private val dao = db.workDao()

    companion object {
        private val locks = Array(64) { Mutex() }

        suspend fun <T> locked(keys: Collection<String>, action: suspend () -> T): T {
            val order = keys.map { it.hashCode().and(63) }.distinct().sorted()
            suspend fun acquire(index: Int): T = if (index == order.size) action()
                else locks[order[index]].withLock { acquire(index + 1) }
            return acquire(0)
        }
    }

    suspend fun catalog(settings: AppSettings, before: SongEntity, next: SongEntity) = locked(listOf(before.id)) {
        db.withTransaction {
            val records = db.recordingDao()
            val current = records.active(listOf(before.id)).single()
            val binding = checkNotNull(records.binding(before.id))
            // The UI may resolve a different thumbnail for the same stored artwork.
            val artworkChanged = before.artworkUri != next.artworkUri
            val expected = if (artworkChanged) before else before.copy(artworkUri = current.song.artworkUri)
            val edit = if (artworkChanged) next else next.copy(artworkUri = current.song.artworkUri)
            check(binding.asset.installation == installation && current.song == expected && before.id == next.id &&
                db.songDao().getSongById(before.id) == expected && dao.owner(before.id) == null)
            if (edit == expected) return@withTransaction
            check(db.editCatalog(settings, records.revision(), listOf(edit), CatalogEdit.MANUAL))
            val revision = checkNotNull(records.metadata(before.id))
            check(revision.revision == current.metadataRevision + 1)
            val key = "catalog/${before.id}/${revision.revision}"
            val work = RecordingWork(key, "catalog", installation, revision.revision.toString())
            val effect = WorkEffect(key, "metadata", revision.digest)
            enqueue(work, listOf(WorkSubject(key, before.id, current.revision, current.metadataRevision,
                binding.version)), listOf(effect))
            check(records.recording(before.id)?.song == edit)
            dao.update(effect.copy(state = "verified", attempts = 1, observed = revision.digest))
            dao.update(work.copy(state = "verified"))
        }
    }

    suspend fun enqueue(
        work: RecordingWork, subjects: List<WorkSubject>, children: List<WorkEffect>
    ) = db.withTransaction {
        require(work.installation == installation && work.state in setOf("queued", "consent") &&
            work.consent == null && !work.cancelled)
        require(subjects.isNotEmpty() && subjects.all { it.operation == work.id && it.reserved == null })
        require(children.isNotEmpty() && children.all {
            it.operation == work.id && it.state == "queued" && it.observed == null && it.attempts == 0
        })
        val existing = dao.work(work.id)
        if (existing == null) {
            dao.insert(work)
            dao.enroll(subjects.sortedBy { it.subject })
            dao.attach(children)
        } else {
            // A duplicate enqueue cannot change the target, approval or effect.
            check(existing.kind == work.kind && existing.generation == work.generation &&
                existing.installation == installation)
            check(dao.subjects(work.id).map { it.copy(reserved = null) } == subjects.sortedBy { it.subject })
            check(dao.children(work.id).map { WorkEffect(it.operation, it.name, it.expected) } ==
                children.sortedBy { it.name })
            // A new inventory can recheck the same read-only observation.
            if (existing.kind == "inventory" && existing.state == "held" && !existing.cancelled) {
                dao.update(existing.copy(state = "queued"))
            }
        }
    }

    private suspend fun current(subjects: List<WorkSubject>) = subjects.all { target ->
        if (target.subject.startsWith("legacy:")) return@all target.binding == 0L
        val row = db.recordingDao().active(listOf(target.subject)).singleOrNull()
        val asset = db.recordingDao().binding(target.subject)
        row?.revision == target.revision && row.metadataRevision == target.metadataRevision &&
            asset?.version == target.binding && asset.asset.installation == installation
    }

    private suspend fun stop(work: RecordingWork, state: String) {
        dao.stopChildren(work.id, state)
        dao.reserve(work.id, null)
        dao.update(work.copy(state = state))
    }

    suspend fun approve(preview: RecordingWork, receipt: String): Boolean = db.withTransaction {
        if (preview.installation != installation || preview.state != "consent" ||
            receipt.isBlank() || dao.work(preview.id) != preview) return@withTransaction false
        if (!current(dao.subjects(preview.id))) {
            stop(preview, "stale")
            return@withTransaction false
        }
        dao.update(preview.copy(state = "queued", consent = receipt))
        true
    }

    suspend fun cancel(id: String) = db.withTransaction {
        val work = dao.work(id) ?: return@withTransaction
        if (work.installation != installation) return@withTransaction
        val cancelled = work.copy(cancelled = true)
        when (work.state) {
            "queued", "consent" -> stop(cancelled, "cancelled")
            // An outstanding intent must still be observed before releasing it.
            "running" -> dao.update(cancelled)
        }
    }

    /** null means definitely absent. Unavailable evidence must throw, never
     * authorize a repeat. A conflicting result is held for review. */
    suspend fun execute(
        id: String,
        observe: suspend (WorkEffect) -> String?,
        apply: suspend (WorkEffect) -> Unit
    ): Boolean {
        val subjects = dao.subjects(id)
        require(subjects.isNotEmpty())
        return locked(subjects.map { it.subject }) {
            val claimed = db.withTransaction {
                val work = checkNotNull(dao.work(id))
                if (work.installation != installation || work.state !in setOf("queued", "running")) {
                    return@withTransaction false
                }
                if (subjects.any { dao.owner(it.subject)?.let { owner -> owner != id } == true }) {
                    return@withTransaction false
                }
                if (!current(subjects)) {
                    stop(work, "stale")
                    return@withTransaction false
                }
                dao.reserve(id, true)
                dao.update(work.copy(state = "running"))
                true
            }
            if (!claimed) return@locked dao.work(id)?.state == "verified"
            for (child in dao.children(id)) {
                if (child.state == "verified") continue
                currentCoroutineContext().ensureActive()
                var effect = child
                var actual = observe(effect)
                if (actual == null) {
                    val allowed = db.withTransaction {
                        val work = checkNotNull(dao.work(id))
                        if (work.cancelled || !current(subjects)) return@withTransaction false
                        effect = child.copy(state = "intent", attempts = child.attempts + 1)
                        dao.update(effect)
                        true
                    }
                    if (allowed) {
                        currentCoroutineContext().ensureActive()
                        apply(effect)
                        actual = observe(effect)
                        checkNotNull(actual) { "Effect not yet observable" }
                    }
                }
                val proceed = db.withTransaction {
                    val work = checkNotNull(dao.work(id))
                    if (actual != null) dao.update(effect.copy(observed = actual,
                        state = if (actual == child.expected) "verified" else "held"))
                    when {
                        work.cancelled -> stop(work, "cancelled")
                        !current(subjects) -> stop(work, "stale")
                        actual != child.expected -> stop(work, "held")
                        else -> return@withTransaction true
                    }
                    false
                }
                if (!proceed) return@locked false
            }
            db.withTransaction {
                val work = checkNotNull(dao.work(id))
                check(dao.children(id).all { it.state == "verified" })
                val state = when {
                    work.cancelled -> "cancelled"
                    !current(subjects) -> "stale"
                    else -> "verified"
                }
                stop(work, state)
                state == "verified"
            }
        }
    }
}
