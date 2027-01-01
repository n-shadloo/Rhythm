/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.repository

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.backup.BackupArchive
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.core.domain.scan.RecordingJournal
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.LyricPart
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject
import chromahub.rhythm.app.shared.data.model.LyricsData
import chromahub.rhythm.app.core.domain.backup.sha256
import chromahub.rhythm.app.core.domain.scan.UpgradeReceipt
import chromahub.rhythm.app.shared.data.repository.historyHash
import com.google.gson.Gson
import java.io.File
import java.util.Base64
import org.json.JSONObject

internal class LyricsRepositoryDelegate(
    private val context: Context,
    private val db: RhythmDatabase = RhythmDatabase.getInstance(context)
) {
    private val dao = db.workDao()

    // Only successful provider results are disposable. Never cache misses,
    // embedded text or sidecars, which can change independently of tags.
    private data class Cached(val data: LyricsData, val expires: Long)
    private val cache = android.util.LruCache<List<Any?>, Cached>(150)
    val size get() = cache.size()
    fun getCached(key: List<Any?>): LyricsData? = cache.get(key)
        ?.takeIf { it.expires > android.os.SystemClock.elapsedRealtime() }?.data
    fun putCached(key: List<Any?>, data: LyricsData) {
        cache.put(key, Cached(data, android.os.SystemClock.elapsedRealtime() + 900_000))
    }
    fun clearAll() = cache.evictAll()
    fun clearSong(id: String) {
        cache.snapshot().keys.filter { it.first() == id }.forEach { cache.remove(it) }
    }

    suspend fun save(id: String, raw: String, data: LyricsData, offsetMs: Int): LyricsData {
        val installation = snapshotSourceId(context)
        val bytes = JSONObject().put("original", raw).put("plain", data.plainLyrics)
            .put("synced", data.syncedLyrics).put("words", data.wordByWordLyrics).toString().toByteArray()
        val digest = BackupArchive.sha256Hex(bytes)
        val parts = Base64.getEncoder().encodeToString(bytes).chunked(65536)
        return RecordingJournal.locked(listOf(id)) {
            db.withTransaction {
                val record = checkNotNull(db.recordingDao().active(listOf(id)).singleOrNull())
                val binding = checkNotNull(db.recordingDao().binding(id))
                check(binding.asset.installation == installation && dao.owner(id) == null)
                val revision = dao.lyricRevision(id) + 1
                val timing = dao.timing(id, binding.asset.sha256) ?: binding.asset.sha256
                val key = "edit/$id/$revision"
                val work = RecordingWork(key, "edit", installation, revision.toString())
                val child = WorkEffect(key, "lyrics", digest)
                // Private edits have no external effect. Intent, content and
                // receipt commit together, independent of scan/cache lifetimes.
                RecordingJournal(db, installation).enqueue(work,
                    listOf(WorkSubject(key, id, record.revision, record.metadataRevision, binding.version)),
                    listOf(child))
                dao.append(parts.mapIndexed { index, text ->
                    LyricPart(id, revision, index, timing, offsetMs, digest, text)
                })
                val saved = checkNotNull(read(id))
                dao.update(child.copy(state = "verified", attempts = 1, observed = digest))
                dao.update(work.copy(state = "verified"))
                clearSong(id)
                saved
            }
        }
    }

    // A change of filename must not disconnect an existing sidecar or embedded lyric.
    suspend fun original(id: String, digest: String, custom: String?, embedded: Boolean): Pair<File, String>? {
        val row = dao.activeUpgrade(id) ?: return null
        val effects = dao.children(row.id)
        val data = effects.single { it.name == "manifest" }.expected
        check(effects.single { it.name == "receipt" }.expected == data.historyHash())
        val receipt = Gson().fromJson(data, UpgradeReceipt::class.java)
        if (receipt.winner != digest) return null
        val copy = receipt.originals.singleOrNull { it.id == id } ?: return null
        val root = context.filesDir.resolve("tag_rescue/${java.util.UUID.fromString(row.id)}/${copy.index}")
        if (embedded) return root.resolve("audio").takeIf { it.isFile && it.sha256() == copy.hash }?.let { it to "audio" }
        val names = copy.sidecars.keys.sorted()
        val name = if (custom != null) custom else listOf("lrc", "elrc", "ttml", "srt", "xml", "txt")
            .firstNotNullOfOrNull { ext -> names.singleOrNull { it.endsWith(".$ext", true) } } ?: return null
        val index = names.indexOf(name)
        if (index < 0) return null
        return root.resolve("side-$index").takeIf {
            it.isFile && it.length() <= 2 * 1024 * 1024 && it.sha256() == copy.sidecars[name]
        }?.let { it to name.substringAfterLast('.').lowercase() }
    }

    suspend fun read(id: String): LyricsData? {
        val parts = dao.lyrics(id)
        val first = parts.firstOrNull() ?: return null
        val bytes = Base64.getDecoder().decode(parts.joinToString("") { it.payload })
        check(BackupArchive.sha256Hex(bytes) == first.digest)
        val json = JSONObject(bytes.decodeToString())
        val audio = db.recordingDao().binding(id)?.asset?.sha256
        val sameTiming = audio != null && (audio == first.timing || dao.timing(id, audio) == first.timing)
        return LyricsData(
            json.opt("plain") as? String,
            if (sameTiming) json.opt("synced") as? String else null,
            if (sameTiming) json.opt("words") as? String else null,
            source = "Private edit", isCorrected = true,
            editOffsetMs = if (sameTiming) first.offsetMs else 0
        )
    }
}
