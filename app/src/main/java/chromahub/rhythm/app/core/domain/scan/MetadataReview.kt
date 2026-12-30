package chromahub.rhythm.app.core.domain.scan

import android.content.Context
import androidx.annotation.Keep
import androidx.room.withTransaction
import chromahub.rhythm.app.BuildConfig
import chromahub.rhythm.app.core.domain.backup.BackupArchive
import chromahub.rhythm.app.features.local.data.database.CreditRevision
import chromahub.rhythm.app.features.local.data.database.Credits
import chromahub.rhythm.app.features.local.data.database.MetadataRevision
import chromahub.rhythm.app.features.local.data.database.ReleaseFront
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.network.*
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.repository.historyHash
import com.google.gson.Gson
import java.util.Base64

@Keep
internal enum class Decision { ACCEPT, KEEP, DEFER, REJECT }

@Keep
internal data class Review(
    val edition: Edition, val offers: List<FieldOffer>, val coverSource: String?,
    val recordingId: String, val revision: Long, val binding: Long?, val rules: Int = 1
)

@Keep
internal data class ReviewState(
    val locked: Set<Field> = emptySet(), val rejected: Set<String> = emptySet(),
    val pending: Review? = null, val date: String? = null, val undo: Long? = null
)

@Keep
private data class Entry(
    val binding: Long?, val before: Credits, val track: Int, val disc: Int,
    val review: Review?, val decisions: Map<Field, Decision>, val state: ReviewState,
    val action: String, val time: Long = System.currentTimeMillis(),
    val artwork: Map<String, String> = emptyMap()
)

private val gson = Gson()
private fun MetadataRevision.read(): Entry {
    verify()
    return gson.fromJson(payload, Entry::class.java)
}

// A deferred candidate or an older binding cannot supply aliases for a different edition.
internal suspend fun RhythmDatabase.confirmedEdition(record: Recording, binding: Long?): Edition? {
    val prior = recordingDao().metadata(record.song.id) ?: return null
    if (prior.revision != record.metadataRevision) return null
    val entry = prior.read()
    val edition = entry.review?.edition ?: return null
    return edition.takeIf {
        entry.binding == binding && Decision.ACCEPT in entry.decisions.values &&
            RecordingComparison.same(record.song.album, it.album) &&
            (it.aliases + it.title).any { name -> RecordingComparison.same(record.song.title, name) } &&
            it.artists.matches(record.song.artist)
    }
}

internal data class ReviewTarget(
    val record: Recording, val binding: Long?, val state: ReviewState, val manualArt: Boolean
) {
    val song get() = record.song

    fun review(edition: Edition, candidates: List<Edition>, front: Front? = null): Review {
        require(edition in candidates && (front == null || front.release == edition.release))
        val image = front?.let { BackupArchive.sha256Hex(it.bytes) }
        val offers = edition.compare(song, candidates, image).filterNot {
            it.field in state.locked || it.key(edition) in state.rejected ||
                it.field == Field.FRONT && manualArt
        }
        return Review(edition, offers, front?.source, song.id, record.revision, binding)
    }
}

private fun FieldOffer.key(edition: Edition) = "${edition.track}/$field/$proposed".historyHash()

internal suspend fun RhythmDatabase.reviewTarget(context: Context, id: String): ReviewTarget? = withTransaction {
    val dao = recordingDao()
    val record = dao.recording(id) ?: return@withTransaction null
    val prior = dao.metadata(id)
    val state = prior?.read()?.state ?: ReviewState()
    val overrides = context.getSharedPreferences("artwork_overrides", Context.MODE_PRIVATE)
    val uri = record.song.artworkUri
    val manualArt = overrides.getBoolean("removed_$id", false) || overrides.contains("uri_$id") ||
        (uri != null && !uri.contains(".albumart/") && !uri.contains("/audio/albumart/"))
    val current = if (prior == null || prior.revision == record.metadataRevision) state
        else state.copy(pending = null, undo = null)
    val binding = dao.binding(id)?.version
    val pending = current.pending?.takeIf { it.binding == binding }
    ReviewTarget(record, binding, current.copy(pending = pending), manualArt)
}

private suspend fun RhythmDatabase.logMetadata(before: Recording, entry: Entry) {
    val id = before.song.id
    val revision = before.metadataRevision + 1
    val payload = gson.toJson(entry)
    require(payload.toByteArray().size <= 512 * 1024)
    recordingDao().recordMetadata(MetadataRevision(id, revision, payload, "$id/$revision/$payload".historyHash()))
}

internal fun SongEntity.changedFields(next: SongEntity): Set<Field> {
    val before = fields()
    val changed = next.fields().filter { before[it.key] != it.value }.keys
    return if (albumId == next.albumId) changed else changed + Field.ALBUM
}

private suspend fun RhythmDatabase.previousArtwork(song: SongEntity, next: SongEntity) =
    if (next.artist != song.artist || next.albumArtist != song.albumArtist)
        artistDao().lastArtwork(song.id).associate {
            (if (it.groupByAlbumArtist) "1" else "0") + it.name to checkNotNull(it.artworkUri)
        } else emptyMap()

internal suspend fun RhythmDatabase.lockManual(before: Recording, song: SongEntity) {
    val changed = before.song.changedFields(song)
    if (before.song == song) return
    val dao = recordingDao()
    val old = dao.metadata(song.id)?.read()?.state ?: ReviewState()
    val state = old.copy(locked = old.locked + changed, pending = null, undo = before.metadataRevision + 1,
        date = old.date.takeUnless { Field.DATE in changed })
    logMetadata(before, Entry(dao.binding(song.id)?.version, Credits(before.song), before.song.trackNumber,
        before.song.discNumber, null, emptyMap(), state, "manual", artwork = previousArtwork(before.song, song)))
}

internal suspend fun RhythmDatabase.lockedFields(id: String) =
    recordingDao().metadata(id)?.read()?.state?.locked.orEmpty()

private fun SongEntity.project(edition: Edition, accepted: Map<Field, String>): SongEntity {
    val track = accepted[Field.TRACK]?.toInt()
    val disc = accepted[Field.DISC]?.toInt()
    val packed = trackNumber >= 1000
    return copy(
        title = accepted[Field.TITLE] ?: title,
        artist = accepted[Field.ARTIST] ?: artist,
        album = accepted[Field.ALBUM] ?: album,
        albumId = if (Field.ALBUM in accepted) "mb_${edition.release}" else albumId,
        albumArtist = accepted[Field.ALBUM_ARTIST] ?: albumArtist,
        year = accepted[Field.DATE]?.take(4)?.toInt() ?: year,
        genre = accepted[Field.GENRE] ?: genre,
        trackNumber = track ?: if (packed && disc != null) trackNumber % 1000 else trackNumber,
        discNumber = disc ?: if (packed && track != null) trackNumber / 1000 else discNumber,
        artworkUri = accepted[Field.FRONT]?.let { "content://${BuildConfig.APPLICATION_ID}.albumart/front/$it" } ?: artworkUri
    )
}

// A transferred offer is evidence, never authorization. Reopen it for review only
// after the import has proven the new binding and the exact prior bytes.
internal suspend fun RhythmDatabase.transferredReview(target: ReviewTarget): Review? {
    val dao = recordingDao()
    val row = dao.metadata(target.song.id) ?: return null
    val pending = row.read().state.pending ?: return null
    if (row.revision != target.record.metadataRevision) {
        val change = dao.lastCredits(target.song.id) ?: return null
        if (row.revision + 1 != target.record.metadataRevision || change.revision != row.revision + 1 ||
            change.previous().copy(artworkUri = target.song.artworkUri) != Credits(target.song)) return null
    }
    val previous = checkNotNull(dao.historicalBinding(target.song.id, checkNotNull(pending.binding)))
    val current = checkNotNull(dao.binding(target.song.id))
    check(previous.asset.sha256 == current.asset.sha256 && previous.asset.size == current.asset.size)
    return pending.copy(binding = current.version, revision = target.record.revision)
}

internal suspend fun RhythmDatabase.approvedSetupSong(song: SongEntity, prior: Long): SongEntity {
    val revision = recordingDao().metadata(song.id)?.takeIf { it.revision > prior } ?: return song
    val entry = revision.read()
    val review = checkNotNull(entry.review)
    check(entry.action == "review" && entry.before == Credits(song) && entry.track == song.trackNumber &&
        entry.disc == song.discNumber && entry.binding == recordingDao().binding(song.id)?.version)
    val accepted = review.offers.filter { entry.decisions[it.field] == Decision.ACCEPT }
    check(accepted.none { it.preserve })
    return song.project(review.edition, accepted.associate { it.field to it.proposed })
}

private suspend fun RhythmDatabase.publish(
    settings: AppSettings, old: Recording, next: SongEntity, entry: Entry
) {
    val dao = recordingDao()
    logMetadata(old, entry)
    if (old.status == "active") {
        check(editCatalog(settings, dao.revision(), listOf(next), CatalogEdit.REVIEW))
    } else {
        val updated = old.copy(song = next, revision = old.revision + 1, metadataRevision = old.metadataRevision + 1)
        dao.recordCredits(listOfNotNull(CreditRevision.between(old, updated)))
        dao.update(listOf(updated))
    }
}

/** Compare the whole reviewed revision, including binding and locks, inside the publication transaction. */
internal suspend fun RhythmDatabase.decide(
    context: Context, settings: AppSettings, target: ReviewTarget, review: Review,
    choices: Map<Field, Decision>, front: Front? = null
): Boolean = withTransaction {
    val song = target.song
    if (target.record.status != "active" || target.binding == null || workDao().owner(song.id) != null ||
        reviewTarget(context, song.id) != target || songDao().getSongById(song.id) != song) return@withTransaction false
    if (review.recordingId != song.id || review.binding != target.binding ||
        (review.revision != target.record.revision && review != target.state.pending)) return@withTransaction false
    val edition = review.edition
    val offers = review.offers
    val available = offers.map { it.field }.toSet()
    if (offers.isEmpty() || available.size != offers.size || !available.containsAll(choices.keys) ||
        available.any { it in target.state.locked } || target.manualArt && Field.FRONT in available ||
        offers.any { it.key(edition) in target.state.rejected }) return@withTransaction false
    val decisions = available.associateWith { choices[it] ?: Decision.DEFER }
    val accepted = offers.filter { decisions[it.field] == Decision.ACCEPT }
    if (accepted.any { it.preserve }) return@withTransaction false
    if (review == target.state.pending && decisions.values.all { it == Decision.DEFER }) return@withTransaction true
    val values = accepted.associate { it.field to it.proposed }
    val next = song.project(edition, values)
    val pending = offers.filter { decisions[it.field] == Decision.DEFER }
    val revision = target.record.metadataRevision + 1
    val state = ReviewState(
        locked = target.state.locked + decisions.filterValues { it == Decision.KEEP || it == Decision.ACCEPT }.keys,
        rejected = target.state.rejected + offers.filter { decisions[it.field] == Decision.REJECT }.map { it.key(edition) },
        pending = if (pending.isEmpty()) null else review.copy(offers = pending),
        date = values[Field.DATE] ?: target.state.date, undo = revision
    )
    val image = offers.singleOrNull { it.field == Field.FRONT }
    if (image != null && decisions[Field.FRONT] in setOf(Decision.ACCEPT, Decision.DEFER)) {
        val dao = recordingDao()
        if (front == null || front.release != edition.release || front.source != review.coverSource ||
            BackupArchive.sha256Hex(front.bytes) != image.proposed) return@withTransaction false
        validateFront(front.bytes)
        if (dao.front(image.proposed) == null) {
            dao.insertFront(ReleaseFront(image.proposed, Base64.getEncoder().encodeToString(front.bytes)))
        }
    }
    publish(settings, target.record, next, Entry(target.binding, Credits(song), song.trackNumber, song.discNumber,
        review, decisions, state, "review", artwork = previousArtwork(song, next)))
    true
}

internal suspend fun RhythmDatabase.undoReview(context: Context, settings: AppSettings, target: ReviewTarget): Boolean =
    withTransaction {
        val song = target.song
        val revision = target.state.undo ?: return@withTransaction false
        if (workDao().owner(song.id) != null || reviewTarget(context, song.id) != target ||
            target.record.status == "active" && songDao().getSongById(song.id) != song) return@withTransaction false
        val dao = recordingDao()
        val entry = checkNotNull(dao.metadata(song.id, revision + 1)?.takeIf { it.revision == revision }).read()
        val state = dao.metadata(song.id, revision)?.read()?.state ?: ReviewState()
        check(entry.action in setOf("review", "manual"))
        val previous = entry.before.applyTo(song).copy(trackNumber = entry.track, discNumber = entry.disc)
        publish(settings, target.record, previous, Entry(target.binding, Credits(song), song.trackNumber,
            song.discNumber, null, emptyMap(), state, "undo/$revision"))
        if (target.record.status == "active") entry.artwork.forEach { (key, uri) ->
            artistDao().restoreArtwork(key.drop(1), key.startsWith('1'), uri)
        }
        true
    }

// Only changes from the reviewed revision can be proposed for the physical file.
internal suspend fun RhythmDatabase.approvedTags(record: Recording, binding: Long): Map<String, String> {
    val revision = recordingDao().metadata(record.song.id) ?: return emptyMap()
    if (revision.revision != record.metadataRevision) return emptyMap()
    val entry = revision.read()
    if (entry.binding != binding || entry.action !in setOf("manual", "review")) return emptyMap()
    val changed = entry.before.applyTo(record.song).changedFields(record.song)
    return changed.filter { it in setOf(Field.TITLE, Field.ALBUM) &&
        (entry.action == "manual" || entry.decisions[it] == Decision.ACCEPT) }
        .associate { it.name to checkNotNull(record.song.fields()[it]) }.filterValues { it.isNotBlank() }
}
