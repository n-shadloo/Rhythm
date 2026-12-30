package chromahub.rhythm.app.core.domain.scan

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder
import chromahub.rhythm.app.network.TagIds
import chromahub.rhythm.app.util.DecodedAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A disposable local index. No fingerprint, path or decoder output goes to a provider. */
internal class DuplicateScan(private val context: Context, private val db: RhythmDatabase) {
    private val current = CurrentAsset(context, db)

    suspend fun scan(ids: Set<String>, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        val (records, bindings, origins) = db.withTransaction {
            val catalog = db.recordingDao()
            Triple(catalog.recordings().filter { it.status == "active" && it.song.id in ids },
                catalog.latest().filter { it.active == true }.associateBy { it.recordingId },
                catalog.origins().associate { it.recordingId to it.firstSeen })
        }
        val copies = records.mapIndexed { i, record ->
            progress(i + 1)
            val song = record.song.toSong()
            val binding = bindings[song.id] ?: return@mapIndexed DuplicateFinder.Copy(song)
            val audio = if (current.readable(song)) LocalFingerprints.measure(context, db, binding) else null
            db.measuredCopy(record, binding, audio, origins[song.id] ?: binding.validFrom)
        }
        DuplicateFinder.index(copies)
    }
}

internal suspend fun RhythmDatabase.measuredCopy(
    record: Recording, binding: AssetBinding, audio: DecodedAudio?, firstSeen: Long
): DuplicateFinder.Copy {
    val edition = confirmedEdition(record, binding.version)
    val embedded = binding.tagIds()
    val tags = if (edition == null) embedded else TagIds(edition.recording, edition.release, edition.track)
    val conflict = embedded.recording?.let { tags.recording != it } == true ||
        embedded.release?.let { tags.release != it } == true || embedded.track?.let { tags.track != it } == true
    return DuplicateFinder.Copy(record.song.toSong(), record.revision, binding, tags, audio.takeUnless { conflict },
        edition != null, firstSeen)
}
