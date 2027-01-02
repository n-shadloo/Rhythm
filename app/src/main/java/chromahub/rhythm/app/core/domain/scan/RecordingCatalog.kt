package chromahub.rhythm.app.core.domain.scan

import chromahub.rhythm.app.infrastructure.provider.RhythmAlbumArtProvider
import androidx.room.withTransaction
import chromahub.rhythm.app.features.local.data.database.Missing
import chromahub.rhythm.app.features.local.data.database.CreditRevision
import chromahub.rhythm.app.features.local.data.database.Credits
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.core.domain.backup.indexArtists
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.features.local.data.database.entity.VolumeInventory
import chromahub.rhythm.app.network.Field
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.MediaScanMode
import chromahub.rhythm.app.util.StoragePathUtils
import java.util.UUID
import chromahub.rhythm.app.shared.data.repository.historyHash

internal data class Candidate(val song: SongEntity, val asset: AssetEvidence)

/** Require a second, independent continuity signal in the same installation and volume. */
private fun AssetEvidence.continues(old: AssetEvidence): Boolean {
    if (installation != old.installation || volume != old.volume || sha256 != old.sha256 ||
        size != old.size || sha256.isBlank()) return false
    val sameRow = namespace == old.namespace && epoch == old.epoch && alias == old.alias &&
        generationAdded != null && generationAdded > 0 && generationAdded == old.generationAdded
    return sameRow || (path != null && path == old.path) || (fileKey != null && fileKey == old.fileKey)
}

internal fun SongEntity.rebindImport(asset: AssetEvidence, lossless: Boolean): SongEntity =
    rebindAudio(asset, lossless).copy(codec = codec, bitrate = bitrate, channels = channels, sampleRate = sampleRate)

internal data class CatalogResult(val songs: List<SongEntity>, val report: ScanReport)

internal suspend fun RhythmDatabase.publishInventory(
    settings: AppSettings,
    previous: Map<String, SongEntity>,
    report: ScanReport,
    candidates: List<Candidate>,
    setup: Boolean,
    generation: String,
    restored: Boolean = false,
    retags: Map<String, String> = emptyMap()
): CatalogResult = withTransaction {
    check(report.complete)
    check(generation.substringBefore('/') != "import" || !settings.manualLibraryScanOnly.value)
    val dao = recordingDao()
    check(songDao().storedSongs().associateBy { it.id } == previous) { "Catalog changed during inventory" }
    val records = dao.recordings().associateBy { it.song.id }
    val latest = dao.latest().associateBy { it.recordingId }
    val hidden = setOf("deleted", "merged", "superseded")
    val aliases = dao.protectedAliases()
    val superseded = (aliases + latest.values.filter {
        records.getValue(it.recordingId).status in setOf("merged", "superseded")
    }).groupBy { it.asset.sha256 }
    val switched = workDao().switched().toSet()
    val byHash = latest.values.filter { records.getValue(it.recordingId).status !in hidden }
        .groupBy { it.asset.sha256 }
    // Only an isolated, verified import may cross installation lineages. Require
    // the same scoped path AND full bytes. Never trust the provider's numeric ID.
    fun AssetEvidence.matches(old: AssetEvidence) = continues(old) ||
        (restored && setup && installation != old.installation && volume == old.volume &&
            path != null && path == old.path && size == old.size && sha256 == old.sha256)
    // Only pairs verified on the Mac and included in the signed build may carry
    // identity across a retag. Never infer continuity from path or title alone.
    val changes = mutableMapOf<String, String>()
    val byPath = if (retags.isEmpty()) emptyMap() else latest.values.groupBy { it.asset.path }
    val counts = candidates.groupingBy { it.asset.sha256 }.eachCount()
    val matches = candidates.associateWith { candidate ->
        val next = candidate.asset
        val prior = byPath[next.path]?.singleOrNull()
        val old = prior?.asset
        if (prior != null && old != null && old.path != null && prior.active == true &&
            next.installation == old.installation && next.volume == old.volume && next.namespace == old.namespace &&
            next.epoch == old.epoch && next.sha256 !in byHash && next.sha256 !in superseded &&
            old.sha256 !in counts && counts[next.sha256] == 1 && byHash[old.sha256]?.size == 1 &&
            records.getValue(prior.recordingId).status == "active") {
            val fields = retags[(old.sha256 + next.sha256).historyHash()]
            if (fields != null) {
                changes[prior.recordingId] = fields
                return@associateWith listOf(prior)
            }
        }
        byHash[next.sha256].orEmpty().filter { next.matches(it.asset) }
    }
    val claims = matches.values.flatten().groupingBy { it.recordingId }.eachCount()
    val physicalClaims = candidates.mapNotNull { candidate ->
        candidate.asset.fileKey?.let { candidate.asset.volume to it }
    }.groupingBy { it }.eachCount()
    // An in-place rewrite can leave DATE_ADDED from the previous contents.
    val priorDates = latest.values.mapTo(hashSetOf()) {
        Triple(it.asset.installation, it.asset.locator, it.asset.rawAdded)
    }
    val visible = mutableListOf<SongEntity>()
    val additions = mutableListOf<Recording>()
    val updates = mutableListOf<Recording>()
    val bindings = mutableListOf<AssetBinding>()
    val close = mutableSetOf<String>()
    val unresolved = mutableSetOf<String>()
    val conflicts = mutableSetOf<String>()
    val seen = mutableSetOf<String>()
    val excluded = report.observations.filterNot { it.eligible }.mapTo(hashSetOf()) { it.locator }
    val filter = report.scope
    val now = System.currentTimeMillis()
    for ((candidate, possible) in matches) {
        val (fresh, asset) = candidate
        val binding = possible.singleOrNull()
        val duplicateFile = asset.fileKey != null && physicalClaims[asset.volume to asset.fileKey] != 1
        if (duplicateFile || (possible.isNotEmpty() && (binding == null || claims[binding.recordingId] != 1))) {
            conflicts.addAll(possible.map { it.recordingId })
            unresolved.add(asset.locator)
            continue
        }
        if (binding == null && superseded[asset.sha256].orEmpty().any { asset.matches(it.asset) }) continue
        val old = binding?.let { records.getValue(it.recordingId) }
        val id = old?.song?.id ?: "local_${UUID.randomUUID()}"
        if (id in filter.excludedSongs || (filter.mode == MediaScanMode.WHITELIST &&
                id !in filter.includedSongs && !StoragePathUtils.isPathInFolders(asset.path, filter.includedFolders))) {
            excluded.add(asset.locator)
            continue
        }
        check(seen.add(id))
        val last = previous[id] ?: old?.song
        val reusedDate = Triple(asset.installation, asset.locator, asset.rawAdded) in priorDates
        val art = fresh.artworkUri?.let { uri ->
            if (uri.contains(".albumart/song/")) RhythmAlbumArtProvider.buildSongUri(
                id, fresh.path, fresh.albumId, android.net.Uri.parse(fresh.uri),
                settings.isLosslessArtworkActive.value
            ).toString() else uri
        }
        val transfer = setup && restored && binding != null && binding.asset.installation != asset.installation
        val base = if (transfer) checkNotNull(last).rebindImport(asset, settings.isLosslessArtworkActive.value)
        else last?.copy(uri = fresh.uri, path = fresh.path, dateModified = fresh.dateModified,
            dateAdded = old?.originalMs ?: 0L,
            albumId = last.albumId.takeIf {
                id in switched || it == fresh.albumId || it.startsWith("mb_") || Field.ALBUM in lockedFields(id)
            } ?: fresh.albumId,
            artworkUri = when {
                id in switched && last.path == fresh.path && last.uri == fresh.uri -> last.artworkUri
                last.artworkUri?.contains(".albumart/front/") == true -> last.artworkUri
                last.artworkUri == null && Field.FRONT in lockedFields(id) -> null
                else -> last.artworkUri?.takeUnless { it.contains(".albumart/") || it.contains("/audio/albumart/") } ?: art
            })
            ?: fresh.copy(id = id, artworkUri = art, dateAdded = if (reusedDate) 0L else fresh.dateAdded)
        val fields = changes[id]
        val song = if (fields == null) base else {
            val locked = lockedFields(id)
            base.copy(
                title = if ('t' in fields && Field.TITLE !in locked) fresh.title else base.title,
                artist = if ('a' in fields && Field.ARTIST !in locked) fresh.artist else base.artist,
                album = if ('b' in fields && Field.ALBUM !in locked) fresh.album else base.album,
                albumArtist = if ('c' in fields && Field.ALBUM_ARTIST !in locked) fresh.albumArtist else base.albumArtist,
                genre = if ('g' in fields && Field.GENRE !in locked) fresh.genre else base.genre
            )
        }
        visible.add(song)
        if (old == null) {
            val added = song.dateAdded.takeIf { it > 0 }
            additions.add(Recording(song, asset.rawAdded, added,
                if (added != null) "mediastore_seconds" else "unknown", "active", 1, 1))
        } else if (old.song != song || old.status != "active" || binding.asset != asset) {
            updates.add(old.copy(song = song, status = "active", revision = old.revision + 1,
                metadataRevision = old.metadataRevision + if (last != old.song || Credits(song) != Credits(old.song)) 1 else 0))
        }
        if (binding?.active != true || binding.asset != asset) {
            if (binding?.active == true) close.add(id)
            bindings.add(AssetBinding(id, (binding?.version ?: 0) + 1, asset, now, null, true))
        }
    }

    for ((id, old) in records) {
        if (id in seen || old.status in hidden) continue
        val binding = latest[id]
        val state = when {
            binding == null || id in conflicts -> "unresolved"
            binding.asset.locator in excluded -> "excluded"
            else -> "missing"
        }
        val last = previous[id] ?: old.song
        if (binding?.active == true) close.add(id)
        if (state != old.status || old.song != last) {
            updates.add(old.copy(song = last, status = state, revision = old.revision + 1,
                metadataRevision = old.metadataRevision + if (last != old.song) 1 else 0))
        }
    }
    val local = previous.filterKeys { it in records }
    val provisional = if (setup) workDao().introduced(generation.substringBefore('/')).toSet() else emptySet()
    if (setup) {
        // A new arrival can change or disappear before the cutoff. Never relax
        // the binding requirement for a recording present in the source library.
        check(unresolved.isEmpty() && seen.containsAll(local.keys - provisional)) { "Unverified setup binding" }
    }
    check(updates.none { workDao().owner(it.song.id) != null }) { "Recording still reserved" }
    close.forEach { dao.close(it, now) }
    dao.insert(additions)
    dao.recordCredits(updates.mapNotNull { CreditRevision.between(records.getValue(it.song.id), it) })
    dao.update(updates)
    dao.bind(bindings)
    // Commit enrollment with publication. No gap between a visible change
    // and a recoverable worker request, even if scheduling is interrupted.
    val changed = (additions + updates).associateBy { it.song.id }
    val targets = if (setup) dao.latest().filter { it.active == true } else bindings
    for (binding in targets) {
        val key = binding.recordingId
        val record = changed[key] ?: records.getValue(key)
        val source = binding.asset.installation
        val id = "inventory/$source/$generation/$key/${binding.version}/${record.revision}"
        val arrival = setup && binding.version == 1L && (key !in records || key in provisional)
        RecordingJournal(this, source).enqueue(RecordingWork(id, "inventory", source, generation),
            listOf(WorkSubject(id, key, record.revision, record.metadataRevision, binding.version)),
            listOf(WorkEffect(id, if (arrival) "arrival" else "audio", binding.asset.sha256)))
    }
    if (!setup) {
        val active = latest + bindings.associateBy { it.recordingId }
        lookups().prune()
        enrollLookups(settings, visible, active, visible.associate { it.id to settings.sidecars(it) },
            refresh = generation.substringBefore('/') == "refresh")
    }
    val diff = LocalLibraryChangeTracker.computeIncrementalDiff(local, visible)
    songDao().deleteByIds(diff.removedIds)
    songDao().upsertAll(diff.toUpsert)
    if (diff.hasChanges || updates.any { it.status == "active" }) indexArtists(this, settings, visible)
    val observations = report.observations.map {
        if (it.locator in excluded) it.copy(eligible = false) else it
    }
    if (!setup) {
        val state = playlistState()
        val before = state.missing().associate { it.songId to it.checks }
        val absent = state.unavailable().toSet()
        val deleted = state.deleted().toSet()
        for (id in absent.intersect(deleted)) removeReferences(id, UUID.randomUUID().toString())
        val possibleMoves = candidates.mapTo(hashSetOf()) { it.asset.sha256 }
        val review = absent.filter { id ->
            val prior = latest[id]?.asset
            id !in deleted && id !in conflicts && id !in switched && workDao().owner(id) == null &&
                (prior == null || (prior.locator !in excluded && prior.sha256 !in possibleMoves &&
                    report.volumes.any { it.volume == prior.volume && it.epoch == prior.epoch }))
        }
        val missing = review.associateWith { minOf(2, (before[it] ?: 0) + 1) }
        if (before != missing) {
            state.clearMissing()
            state.track(missing.map { Missing(it.key, it.value) })
        }
    }
    val rows = observations.groupBy { it.volume }
    dao.publish(report.volumes.map {
        val volume = rows[it.volume].orEmpty()
        VolumeInventory(it.volume, it.epoch, it.generation, volume.count { row -> row.source == "media" },
            volume.count { row -> row.eligible }, now)
    })
    CatalogResult(visible, report.copy(observations = observations, unresolved = unresolved,
        catalogRevision = dao.revision()))
}

internal enum class CatalogEdit { BACKGROUND, MANUAL, REVIEW }

/** Only a scan can insert, remove or rebind a song. Other writers must edit the version they read. */
internal suspend fun RhythmDatabase.editCatalog(
    settings: AppSettings,
    expectedRevision: Long,
    changes: List<SongEntity>,
    source: CatalogEdit = CatalogEdit.BACKGROUND
): Boolean = withTransaction {
    val dao = recordingDao()
    if (changes.any { workDao().owner(it.id) != null }) return@withTransaction false
    if (dao.revision() != expectedRevision) return@withTransaction false
    val current = changes.map { it.id }.chunked(450).flatMap { dao.active(it) }.associateBy { it.song.id }
    val updated = changes.map { next ->
        val old = current[next.id] ?: return@withTransaction false
        if (old.song.uri != next.uri || old.song.path != next.path ||
            old.song.dateModified != next.dateModified || old.song.dateAdded != next.dateAdded) {
            return@withTransaction false
        }
        if (source == CatalogEdit.BACKGROUND) {
            val changed = old.song.changedFields(next)
            if (changed.isNotEmpty() && lockedFields(next.id).any { it in changed }) return@withTransaction false
        }
        val technical = source == CatalogEdit.BACKGROUND && old.song.copy(
            bitrate = next.bitrate, sampleRate = next.sampleRate, channels = next.channels, codec = next.codec) == next
        old.copy(song = next, revision = old.revision + 1, metadataRevision = old.metadataRevision + if (technical) 0 else 1)
    }
    if (source == CatalogEdit.MANUAL) updated.forEach { lockManual(current.getValue(it.song.id), it.song) }
    dao.recordCredits(updated.mapNotNull { CreditRevision.between(current.getValue(it.song.id), it) })
    dao.update(updated)
    songDao().upsertAll(changes)
    val artistsChanged = changes.any {
        val before = current.getValue(it.id).song
        before.artist != it.artist || before.albumArtist != it.albumArtist || before.album != it.album
    }
    if (artistsChanged) indexArtists(this, settings, songDao().getAllSongs())
    true
}

/** A deleted recording has no searchable song row. Its protected identity and credits survive. */
internal suspend fun RhythmDatabase.reviseCredits(
    settings: AppSettings, id: String, expected: Long, credits: Credits
): Boolean = withTransaction {
    val dao = recordingDao()
    val old = dao.recording(id) ?: return@withTransaction false
    if (old.metadataRevision != expected || workDao().owner(id) != null) return@withTransaction false
    val song = credits.applyTo(old.song)
    if (song == old.song) return@withTransaction true
    if (old.status == "active") return@withTransaction editCatalog(settings, dao.revision(), listOf(song))
    val next = old.copy(song = song, revision = old.revision + 1, metadataRevision = expected + 1)
    dao.recordCredits(listOf(checkNotNull(CreditRevision.between(old, next))))
    dao.update(listOf(next))
    true
}

internal suspend fun RhythmDatabase.undoCredits(settings: AppSettings, id: String, revision: Long) = withTransaction {
    val last = recordingDao().lastCredits(id) ?: return@withTransaction false
    last.checkIntegrity()
    last.revision == revision && reviseCredits(settings, id, revision, last.previous())
}

/** Only a confirmed device deletion can retire the binding and its live memberships. */
internal suspend fun RhythmDatabase.retireDeletedAsset(
    settings: AppSettings, id: String, locator: String, version: Long, operation: String = UUID.randomUUID().toString()
): Boolean = withTransaction {
    val dao = recordingDao()
    if (workDao().owner(id) != null) return@withTransaction false
    // A provider notification can publish a complete scan before the consent callback.
    val record = dao.recording(id) ?: return@withTransaction false
    if (record.status !in setOf("active", "missing") || record.song.uri != locator ||
        dao.lastBinding(id)?.version != version) return@withTransaction false
    dao.close(id, System.currentTimeMillis())
    dao.update(listOf(record.copy(status = "deleted", revision = record.revision + 1)))
    songDao().deleteByIds(listOf(id))
    removeReferences(id, operation)
    indexArtists(this, settings, songDao().getAllSongs())
    true
}
