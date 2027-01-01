/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import android.system.Os
import androidx.annotation.Keep
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.backup.sha256
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.core.domain.scan.MediaScanEngine
import chromahub.rhythm.app.core.domain.scan.RecordingJournal
import chromahub.rhythm.app.core.domain.scan.approvedTags
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.*
import chromahub.rhythm.app.infrastructure.service.player.AudioCacheManager
import chromahub.rhythm.app.infrastructure.service.player.AudioLeases
import chromahub.rhythm.app.shared.data.model.AppSettings
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

@Keep
internal data class TagReceipt(
    val fields: Map<String, String>, val sidecars: Map<String, String>, val original: String, val staged: String
) {
    fun files() = listOf("original.flac" to original) +
        sidecars.toSortedMap().values.mapIndexed { index, digest -> "side-$index" to digest }
}

internal data class TagPreview(
    val record: Recording, val binding: AssetBinding, val fields: Map<String, String>,
    val work: RecordingWork?, val live: AssetEvidence, val custom: String?
)

/** One outstanding physical revision per recording. Never replay a write on startup.
 * A running reservation quarantines an uncertain file until its bytes are accounted for. */
internal class SongMetadataWriteBack(
    private val context: Context, private val db: RhythmDatabase, private val settings: AppSettings,
    private val target: TagTarget = TagTarget(context), private val checkpoint: (String) -> Unit = {}
) {
    private val dao = db.workDao()
    private val records = db.recordingDao()
    private val installation = snapshotSourceId(context)
    private val root = File(context.filesDir, "tag_rescue")

    private fun RecordingWork.directory() = root.resolve(UUID.fromString(id).toString())
    private fun RecordingWork.receipt() = Gson().fromJson(generation, TagReceipt::class.java)

    private suspend fun unique(binding: AssetBinding) {
        val asset = binding.asset
        check(asset.qualified() && asset.installation == installation)
        val owners = listOf(binding.recordingId)
        check(records.owners(asset.locator) == owners && records.ownersAtPath(checkNotNull(asset.path)) == owners &&
            records.ownersOfFile(checkNotNull(asset.fileKey)) == owners && dao.deleting(binding.recordingId) == 0)
    }

    suspend fun preview(id: String): TagPreview? = withContext(Dispatchers.IO) {
        val record = records.active(listOf(id)).singleOrNull() ?: return@withContext null
        val binding = records.binding(id) ?: return@withContext null
        val asset = binding.asset
        if (!asset.qualified()) return@withContext null
        unique(binding)
        check(record.song.uri == asset.locator && record.song.path == asset.path)
        val work = dao.tags(installation, id).firstOrNull()
        val fields = if (work == null) db.approvedTags(record, binding.version) else work.receipt().fields
        if (fields.isEmpty()) return@withContext null
        val approved = if (work == null) {
            requireCapacity(asset.size, target.freeSpace())
            val scratch = File.createTempFile("inspect", ".flac", context.cacheDir)
            try {
                check(target.read(asset, scratch) == asset && scratch.sha256() == asset.sha256)
                target.checkCodec(scratch)
                val tags = FlacTags.read(scratch)
                fields.filter { (name, value) ->
                    tags.values(name) != listOf(value) && runCatching { tags.patch(mapOf(name to value)) }.isSuccess
                }.ifEmpty { return@withContext null }
            } finally {
                scratch.delete()
            }
        } else fields
        val live = if (work == null) asset else target.read(asset)
        if (work?.state != "running") check(live == asset)
        TagPreview(record, binding, approved, work, live, settings.getSongCustomLrcFile(id))
    }

    suspend fun permission(input: TagPreview) = withContext(Dispatchers.IO) {
        check(preview(input.record.song.id) == input)
        target.permission(input.live)
    }

    private suspend fun validate(input: TagPreview, owner: String?) {
        val id = input.record.song.id
        unique(input.binding)
        check(records.binding(id) == input.binding && records.recording(id) == input.record &&
            db.songDao().getSongById(id) == input.record.song && dao.owner(id) == owner &&
            settings.getSongCustomLrcFile(id) == input.custom)
    }

    private fun verifyFiles(work: RecordingWork) {
        check(work.installation == installation && work.kind == "flac-v1")
        work.receipt().files().forEach { (name, digest) ->
            check(work.directory().resolve(name).sha256() == digest)
        }
    }

    private fun originalBytes(file: File, tags: FlacTags) = RandomAccessFile(file, "r").use {
        it.seek(tags.offset)
        ByteArray(tags.extent).also(it::readFully)
    }

    private fun stage(original: File, staged: File, digest: String, fields: Map<String, String>): FlacTags {
        copyVerified(original, staged, digest)
        checkpoint("restore-proof")
        val tags = FlacTags.read(original)
        check(fields.any { (name, value) -> tags.values(name) != listOf(value) })
        RandomAccessFile(staged, "rw").use {
            it.seek(tags.offset)
            it.write(tags.patch(fields))
            it.fd.sync()
        }
        target.checkCodec(staged)
        tags.verify(FlacTags.read(staged), fields)
        check(staged.length() == original.length())
        checkpoint("reparsed")
        return tags
    }

    suspend fun publish(input: TagPreview, tree: Uri, selected: Set<String>) = serialized(input) {
        val id = input.record.song.id
        val fields = input.fields.filterKeys { it in selected }
        check(input.work == null && selected.isNotEmpty() && fields.keys == selected)
        val asset = input.live
        requireCapacity(asset.size, target.freeSpace())
        val key = UUID.randomUUID().toString()
        val scratch = context.cacheDir.resolve(key)
        check(scratch.mkdir())
        val staged = context.cacheDir.resolve("$key.flac")
        try {
            val original = scratch.resolve("original.flac")
            check(target.read(asset, original) == asset && original.sha256() == asset.sha256)
            checkpoint("original")
            val sidecars = target.sidecars(asset, tree, input.custom, scratch)
            sidecars.toSortedMap().values.forEachIndexed { index, hash ->
                copyVerified(scratch.resolve("side-$index"), staged, hash)
            }
            syncDirectory(scratch)
            checkpoint("sidecars")
            val tags = stage(original, staged, asset.sha256, fields)
            val receipt = TagReceipt(fields, sidecars, asset.sha256, staged.sha256())
            val row = RecordingWork(key, "flac-v1", installation, Gson().toJson(receipt))
            val binding = input.binding.version
            val parent = WorkSubject(key, id, input.record.revision, input.record.metadataRevision, binding)
            val timing = dao.timing(id, asset.sha256) ?: asset.sha256
            val effects = listOf(WorkEffect(key, "staged", receipt.staged), WorkEffect(key, "timing", timing))
            db.withTransaction {
                validate(input, null)
                check(dao.tags(installation, id).isEmpty())
                RecordingJournal(db, installation).enqueue(row, listOf(parent), effects)
                dao.reserve(key, true)
                dao.update(row.copy(state = "running", consent = "prepare"))
            }
            checkpoint("reserved")
            check(root.isDirectory || root.mkdir())
            check(scratch.renameTo(row.directory()))
            syncDirectory(root)
            syncDirectory(context.filesDir)
            checkpoint("durable")
            write(input, row, tree, tags, tags.patch(fields), "publish")
        } finally {
            staged.delete()
            scratch.deleteRecursively()
        }
    }

    private suspend fun <T> serialized(input: TagPreview, action: suspend () -> T): T = withContext(Dispatchers.IO) {
        val id = input.record.song.id
        MediaScanEngine.scanLock.withLock {
            RecordingJournal.locked(listOf(id)) {
                check(preview(id) == input)
                validate(input, input.work?.takeIf { it.state == "running" }?.id)
                action()
            }
        }
    }

    // Never truncate. Bind approval to the descriptor actually being patched.
    private suspend fun write(input: TagPreview, row: RecordingWork, tree: Uri, tags: FlacTags,
                              bytes: ByteArray, action: String) {
        val live = input.live
        val id = input.record.song.id
        val receipt = row.receipt()
        val intent = row.copy(state = "running", consent = action)
        db.withTransaction {
            val previous = checkNotNull(dao.work(row.id))
            check(previous == (input.work ?: row.copy(state = "running", consent = "prepare")))
            validate(input, previous.takeIf { it.state == "running" }?.id)
            dao.reserve(row.id, true)
            dao.update(intent)
            dao.children(row.id).forEach { dao.update(it.copy(state = "intent", attempts = it.attempts + 1)) }
        }
        checkpoint("intent")
        verifyFiles(intent)
        val stat = target.open(live, "r").use {
            val before = Os.fstat(it.fileDescriptor)
            check(target.digest(it.fileDescriptor, live) == live.sha256)
            before
        }
        checkpoint("validated")
        check(target.sidecars(live, tree, input.custom, null) == receipt.sidecars)
        AudioLeases.exclusive(id, live.locator) {
            db.withTransaction { validate(input, row.id) }
            requireCapacity(live.size, target.freeSpace())
            check(target.version(live) == live)
            target.open(live, "rw").use {
                val fd = it.fileDescriptor
                target.unchanged(fd, stat)
                currentCoroutineContext().ensureActive()
                var offset = 0
                while (offset < bytes.size) {
                    val n = Os.pwrite(fd, bytes, offset, minOf(4096, bytes.size - offset), tags.offset + offset)
                    check(n > 0)
                    offset += n
                    checkpoint("patch")
                }
                Os.fsync(fd)
                checkpoint("synced")
            }
            checkpoint("closed")
            check(target.sidecars(live, tree, input.custom, null) == receipt.sidecars)
            val result = observe(intent, input.binding)
            check(result == if (action == "publish") "verified" else "restored")
        }
    }

    private suspend fun observe(work: RecordingWork, binding: AssetBinding): String {
        verifyFiles(work)
        val receipt = work.receipt()
        val original = work.directory().resolve("original.flac")
        val live = File.createTempFile("readback", ".flac", context.cacheDir)
        val observed: AssetEvidence
        val state: String
        try {
            observed = target.read(binding.asset, live)
            check(live.sha256() == observed.sha256)
            target.checkCodec(live)
            state = when (observed.sha256) {
                receipt.staged -> {
                    FlacTags.read(original).verify(FlacTags.read(live), receipt.fields)
                    "verified"
                }
                receipt.original -> "restored"
                else -> error("Conflicting audio readback")
            }
            checkpoint("readback")
        } finally {
            live.delete()
        }
        val id = binding.recordingId
        db.withTransaction {
            check(dao.work(work.id) == work && records.binding(id) == binding && dao.owner(id) == work.id)
            val record = checkNotNull(records.recording(id))
            if (observed != binding.asset) {
                val now = System.currentTimeMillis()
                records.close(id, now)
                records.bind(listOf(AssetBinding(id, binding.version + 1, observed, now, null, true)))
                val song = record.song.copy(dateModified = observed.modifiedMs)
                records.update(listOf(record.copy(song = song, revision = record.revision + 1)))
                db.songDao().upsertAll(listOf(song))
            }
            dao.children(work.id).forEach {
                dao.update(if (state == "verified") it.copy(state = "verified", observed = it.expected)
                    else it.copy(state = "restored", observed = observed.sha256))
            }
            dao.reserve(work.id, null)
            dao.update(work.copy(state = state, consent = work.consent.takeUnless { it == "prepare" }))
        }
        AudioCacheManager.evict(observed.locator.toUri())
        checkpoint("committed")
        return state
    }

    suspend fun restore(input: TagPreview, tree: Uri) = serialized(input) {
        val work = checkNotNull(input.work)
        check(work.state in setOf("verified", "running"))
        verifyFiles(work)
        val receipt = work.receipt()
        val parent = dao.subjects(work.id).single()
        val prior = checkNotNull(records.historicalBinding(parent.subject, parent.binding)).asset
        val live = input.live
        check(prior.copy(sha256 = live.sha256, modifiedMs = live.modifiedMs,
            generationModified = live.generationModified) == live)
        val original = work.directory().resolve("original.flac")
        val proof = File.createTempFile("restore", ".flac", context.cacheDir)
        try {
            requireCapacity(live.size, target.freeSpace())
            copyVerified(original, proof, receipt.original)
            val tags = FlacTags.read(proof)
            val bytes = originalBytes(proof, tags)
            if (live.sha256 != receipt.staged) {
                // Only an interrupted patch of these exact bytes can be repaired.
                check(work.state == "running" && work.consent in setOf("publish", "restore"))
                check(target.read(live, proof) == live)
                val partial = originalBytes(proof, tags)
                val patch = tags.patch(receipt.fields)
                // A sequential write leaves a staged prefix. A subsequent torn undo
                // can shorten it from the left, but cannot create two staged runs.
                var staged = false
                var ended = false
                for (i in partial.indices) {
                    if (partial[i] == bytes[i]) {
                        if (staged && bytes[i] != patch[i]) ended = true
                    } else {
                        check(!ended && partial[i] == patch[i])
                        staged = true
                    }
                }
                RandomAccessFile(proof, "rw").use { it.seek(tags.offset); it.write(bytes) }
                check(proof.sha256() == receipt.original)
            }
            write(input, work, tree, tags, bytes, "restore")
        } finally {
            proof.delete()
        }
    }

    suspend fun dispose(input: TagPreview) = serialized(input) {
        val work = checkNotNull(input.work)
        check(work.state == "restored" && input.live.sha256 == work.receipt().original)
        verifyFiles(work)
        val intent = work.copy(state = "disposing")
        dao.update(intent)
        checkpoint("disposing")
        finishDisposal(intent)
    }

    private suspend fun finishDisposal(work: RecordingWork) {
        check(work.state == "disposing" && work.installation == installation)
        val directory = work.directory()
        work.receipt().files().forEach { (name, _) ->
            val file = directory.resolve(name)
            check(!file.exists() || file.delete())
        }
        check(!directory.exists() || directory.delete())
        syncDirectory(root)
        dao.update(work.copy(state = "disposed"))
    }

    // Called under scanLock. A crash or revoked grant never authorizes another physical write.
    suspend fun recover() {
        for (work in dao.interruptedTags(installation)) {
            try {
                if (work.state == "disposing") {
                    finishDisposal(work)
                    continue
                }
                val id = dao.subjects(work.id).single().subject
                if (work.consent == "prepare" && !work.directory().exists()) {
                    db.withTransaction {
                        dao.stopChildren(work.id, "cancelled")
                        dao.reserve(work.id, null)
                        dao.update(work.copy(state = "cancelled"))
                    }
                } else observe(work, checkNotNull(records.binding(id)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep both versions and the reservation for explicit recovery.
            }
        }
    }
}
