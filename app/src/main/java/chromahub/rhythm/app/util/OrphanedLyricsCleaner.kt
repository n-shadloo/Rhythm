/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.util

import chromahub.rhythm.app.core.domain.backup.BackupArchive
import chromahub.rhythm.app.core.domain.backup.sha256
import chromahub.rhythm.app.core.domain.scan.RecordingJournal
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject
import java.io.File
import java.nio.file.Files

/** A sanitized name proves neither ownership nor disposability. Keep every
 * original and a content-addressed review copy, including unknown formats. */
internal object OrphanedLyricsCleaner {
    fun survivors(directory: File): List<File> {
        if (Files.notExists(directory.toPath())) return emptyList()
        check(!Files.isSymbolicLink(directory.toPath()))
        return checkNotNull(directory.listFiles()).filter {
            check(!Files.isSymbolicLink(it.toPath()))
            it.isFile
        }
    }

    suspend fun preserve(directory: File, db: RhythmDatabase, installation: String, generation: String) {
        val journal = RecordingJournal(db, installation)
        recover(directory, db, installation)
        for (file in survivors(directory)) {
            val digest = file.sha256()
            val key = BackupArchive.sha256Hex(file.name.toByteArray())
            // A later inventory can reuse an identical private copy, but must
            // still read it back and compare the live original.
            val id = "review/$installation/$key/$digest"
            val owner = db.workDao().work(id)?.generation ?: generation
            journal.enqueue(RecordingWork(id, "review", installation, owner),
                listOf(WorkSubject(id, "legacy:$digest", 0, 0, 0)),
                listOf(WorkEffect(id, file.name, digest)))
            check(copyForReview(directory, journal, id, digest))
            check(directory.resolve("review-v1/$digest").sha256() == digest && file.sha256() == digest)
        }
    }

    suspend fun recover(directory: File, db: RhythmDatabase, installation: String) {
        val journal = RecordingJournal(db, installation)
        while (true) {
            val pending = db.workDao().pending(installation, "review")
            if (pending.isEmpty()) return
            for (work in pending) {
                val digest = db.workDao().children(work.id).single().expected
                if (!copyForReview(directory, journal, work.id, digest)) {
                    check(db.workDao().work(work.id)?.state == "held")
                }
            }
        }
    }

    private suspend fun copyForReview(directory: File, journal: RecordingJournal, id: String, digest: String): Boolean {
        check(Regex("[0-9a-f]{64}").matches(digest))
        val copy = directory.resolve("review-v1/$digest")
        val pending = copy.resolveSibling("$digest.pending")
        check(!Files.isSymbolicLink(directory.toPath()) && !Files.isSymbolicLink(copy.parentFile!!.toPath()) &&
            !Files.isSymbolicLink(copy.toPath()) && !Files.isSymbolicLink(pending.toPath()))
        return journal.execute(id, observe = { child ->
            val source = directory.resolve(child.name)
            when {
                !Files.notExists(copy.toPath()) -> copy.sha256()
                source.parentFile != directory || Files.isSymbolicLink(source.toPath()) -> "unsafe"
                Files.notExists(source.toPath()) || source.sha256() != digest -> "changed"
                else -> null
            }
        }, apply = { child ->
            copy.parentFile!!.mkdirs()
            pending.outputStream().use { output ->
                directory.resolve(child.name).inputStream().use { it.copyTo(output) }
                output.fd.sync()
            }
            check(pending.sha256() == digest && pending.renameTo(copy))
        })
    }
}
