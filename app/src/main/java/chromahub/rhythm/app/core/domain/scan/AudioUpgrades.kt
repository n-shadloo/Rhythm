package chromahub.rhythm.app.core.domain.scan

import android.content.Context
import android.content.IntentSender
import android.net.Uri
import androidx.annotation.Keep
import androidx.core.net.toUri
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.backup.indexArtists
import chromahub.rhythm.app.core.domain.backup.snapshotSourceId
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.AssetEvidence
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject
import chromahub.rhythm.app.features.local.data.repository.PlaylistSync
import chromahub.rhythm.app.features.local.data.repository.SavedLibrary
import chromahub.rhythm.app.features.local.domain.library.DuplicateFinder
import chromahub.rhythm.app.infrastructure.provider.RhythmAlbumArtProvider
import chromahub.rhythm.app.infrastructure.service.player.AudioCacheManager
import chromahub.rhythm.app.infrastructure.service.player.AudioLeases
import chromahub.rhythm.app.infrastructure.service.player.ListeningRecorder
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.infrastructure.service.player.ServiceQueue
import chromahub.rhythm.app.infrastructure.service.player.RhythmMediaDataSourceFactory
import chromahub.rhythm.app.infrastructure.service.player.queueItem
import chromahub.rhythm.app.infrastructure.service.player.resolveQueue
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.repository.historyHash
import chromahub.rhythm.app.util.AudioQualityDetector
import chromahub.rhythm.app.util.qualifiedAudio
import chromahub.rhythm.app.util.syncDirectory
import com.google.gson.Gson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

@Keep
internal data class AudioChoice(
    val incumbent: String, val preferred: String, val merge: String?, val revisions: Map<String, Long>
) {
    companion object {
        fun arrival(group: DuplicateFinder.DuplicateGroup): AudioChoice {
            val a = group.copies.first()
            val b = group.copies.last()
            require(group.copies.size == 2 && group.recommendedKeepId == b.id && a.firstSeen < b.firstSeen)
            return AudioChoice(a.id, b.id, null, group.copies.associate { it.id to it.revision })
        }
    }
}

@Keep
internal data class UpgradeReceipt(
    val choice: AudioChoice, val tree: String, val originals: List<Original>,
    val proof: AudioProof?, val winner: String, val pcm: String
)

internal fun SongEntity.rebindAudio(asset: AssetEvidence, lossless: Boolean): SongEntity {
    val art = artworkUri?.let {
        if (it.contains(".albumart/song/") || it.contains("/audio/albumart/"))
            RhythmAlbumArtProvider.buildSongUri(id, asset.path, albumId, asset.locator.toUri(),
                lossless).toString() else it
    }
    return copy(uri = asset.locator, path = asset.path, dateModified = asset.modifiedMs,
        artworkUri = art, codec = null, bitrate = null, channels = null, sampleRate = null)
}

internal data class Retirement(val operation: String, val subject: String, val attempt: Int, val sender: IntentSender)

/** Only an explicitly authorized pair or an approved merge can enter the scan coordinator.
 * A merge receipt names a preference, never authority to switch or delete anything. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AudioUpgrades(
    private val context: Context, private val db: RhythmDatabase, private val settings: AppSettings,
    private val inventory: MediaInventory = MediaInventory(context),
    private val files: UpgradeFiles = UpgradeFiles(context, settings, inventory),
    private val checkpoint: suspend (String) -> Unit = {}
) {
    private val work = db.workDao()
    private val catalog = db.recordingDao()
    private val source = snapshotSourceId(context)
    private val gson = Gson()
    private val current = CurrentAsset(context, db, inventory)
    private val sync = PlaylistSync(db, current)
    private val library = SavedLibrary(context, settings, db)

    private fun root(op: String) = File(context.filesDir, "tag_rescue/${UUID.fromString(op)}")
    private suspend fun operation(op: String) = checkNotNull(work.work(op)).also {
        check(it.installation == source && it.kind == "audio-v1" && it.state != "held")
    }

    suspend fun pending() = work.upgrades(source).filter { it.state !in setOf("held", "stale", "disposed") }

    suspend fun preferred(merge: String): AudioChoice {
        val row = checkNotNull(work.work(merge))
        check(row.kind == "merge-v1" && row.state == "verified" && row.installation == source)
        val data = db.savedStateDao().parts(merge).joinToString("")
        check(data.historyHash() == row.consent)
        val prior = gson.fromJson(data, MergeReceipt::class.java)
        val subjects = work.subjects(merge)
        return AudioChoice(prior.incumbent, prior.preferred, merge, subjects.associate {
            val record = checkNotNull(catalog.recording(it.subject))
            check(catalog.lastBinding(it.subject)?.asset == catalog.historicalBinding(it.subject, it.binding)?.asset)
            it.subject to record.revision
        })
    }

    private suspend fun bindings(op: String) = work.subjects(op).associate {
        it.subject to checkNotNull(catalog.historicalBinding(it.subject, it.binding))
    }

    private suspend fun validate(choice: AudioChoice, op: String?) {
        val id = choice.incumbent
        val next = choice.preferred
        val ids = choice.revisions.keys
        check(id in ids && next in ids && ids.size > 1)
        if (choice.merge != null) check(preferred(choice.merge) == choice) else {
            check(ids.size == 2 && id != next && work.merges().none { it.subject in ids })
            val first = catalog.origins().associate { it.recordingId to it.firstSeen }
            check(first.getValue(id) < first.getValue(next) && catalog.binding(next)?.version == 1L)
            check(db.unusedArrival(next) && settings.getSongLyricsPreference(next) == null &&
                settings.getSongCustomLrcFile(next) == null)
        }
        for ((key, revision) in choice.revisions) {
            val row = checkNotNull(catalog.recording(key))
            val status = if (choice.merge == null || key == id) "active" else "merged"
            check(row.revision == revision && row.status == status && work.owner(key) == op && work.deleting(key) == 0)
            check(work.tags(source, key).none { it.state != "restored" })
        }
    }

    // The folder grant is for sidecar reads only. Bind authority to this exact set of revisions.
    suspend fun authorize(choice: AudioChoice, tree: Uri): String = withContext(Dispatchers.IO) {
        MediaScanEngine.scanLock.withLock {
            library.load()
            val op = UUID.randomUUID().toString()
            db.withTransaction {
                validate(choice, null)
                check(pending().none { it.generation == choice.incumbent && it.state != "restored" })
                val subjects = choice.revisions.map { (key, revision) ->
                    val binding = checkNotNull(catalog.lastBinding(key))
                    check(binding.asset.qualifiedAudio() && binding.asset.installation == source)
                    WorkSubject(op, key, revision, checkNotNull(catalog.recording(key)).metadataRevision, binding.version)
                }
                val auth = gson.toJson(choice)
                work.insert(RecordingWork(op, "audio-v1", source, choice.incumbent, "queued", auth))
                work.enroll(subjects)
                work.attach(listOf(WorkEffect(op, "authorization", auth.historyHash(), "verified", 1, auth.historyHash()),
                    WorkEffect(op, "folder", tree.toString(), "verified", 1, tree.toString())))
            }
            op
        }
    }

    suspend fun activate(choice: AudioChoice, tree: Uri): String {
        val op = authorize(choice, tree)
        serialized(op) {
            if (it.state == "queued") start(it)
            check(operation(op).state == "active")
        }
        return op
    }

    private suspend fun <T> serialized(op: String, block: suspend (RecordingWork) -> T) = withContext(Dispatchers.IO) {
        MediaScanEngine.scanLock.withLock {
            RecordingJournal.locked(work.subjects(op).map { it.subject }) { block(operation(op)) }
        }
    }

    private suspend fun start(row: RecordingWork) {
        val op = row.id
        val auth = checkNotNull(row.consent)
        val choice = gson.fromJson(auth, AudioChoice::class.java)
        val effects = work.children(op).associateBy { it.name }
        check(effects.getValue("authorization").expected == auth.historyHash() && choice.incumbent == row.generation)
        val tree = effects.getValue("folder").expected.toUri()
        val sources = bindings(op)
        val root = root(op)
        try {
            db.withTransaction {
                validate(choice, null)
                work.reserve(op, true)
                work.update(row.copy(state = "running"))
            }
            checkpoint("reserved")
            val copies = sources.map { (id, binding) ->
                val record = checkNotNull(catalog.recording(id))
                val asset = binding.asset
                check(catalog.lastBinding(id) == binding && record.song.uri == asset.locator &&
                    record.song.path == asset.path && files.read(asset) == asset)
                db.measuredCopy(record, binding.copy(active = true, validUntil = null), files.decode(asset), binding.validFrom)
            }
            val comparison = AudioQualityDetector.compare(copies)
            check(comparison.equivalent && (comparison.winner == choice.preferred ||
                comparison.winner == null && choice.merge != null))
            val winner = sources.getValue(choice.preferred).asset
            val pcm = checkNotNull(copies.single { it.id == choice.preferred }.audio).pcm
            val originals = sources.filterKeys { it != choice.preferred }.entries.mapIndexed { i, (id, binding) ->
                files.rescue(id, i, binding.asset, tree, root)
            }
            syncDirectory(checkNotNull(root.parentFile))
            syncDirectory(context.filesDir)
            // An external loss between staging and publication must not discard the only copy.
            val staged = UpgradeReceipt(choice, tree.toString(), originals, null, winner.sha256, pcm)
            fun manifest(proof: AudioProof?): List<WorkEffect> {
                val data = gson.toJson(staged.copy(proof = proof))
                val hash = data.historyHash()
                return listOf(WorkEffect(op, "receipt", hash, "verified", 1, hash),
                    WorkEffect(op, "manifest", data, "saved"))
            }
            work.attach(manifest(null))
            checkpoint("rescued")
            ServiceQueue.switchAudio(db, op, sources.mapValues { it.value.asset.locator }) {
                originals.forEach { checkOriginal(it, sources.getValue(it.id).asset, tree, root) }
                check(files.read(winner) == winner)
                db.withTransaction {
                    validate(choice, op)
                    check(bindings(op) == sources && sources.all { catalog.lastBinding(it.key) == it.value })
                    val proof = db.audioProof(row.generation)
                    manifest(proof).forEach { work.update(it) }
                    val timing = sources.getValue(row.generation).asset.sha256.let { work.timing(row.generation, it) ?: it }
                    fun verified(name: String, value: String) = WorkEffect(op, name, value, "verified", 1, value)
                    work.attach(listOf(verified("staged", winner.sha256),
                        verified("timing", timing)) + originals.map { WorkEffect(op, "retire/${it.id}", it.hash, "pending") })
                    if (choice.merge == null) {
                        val donor = checkNotNull(catalog.recording(choice.preferred))
                        catalog.close(choice.preferred, System.currentTimeMillis())
                        catalog.update(listOf(donor.copy(status = "superseded", revision = donor.revision + 1)))
                        db.songDao().deleteByIds(listOf(choice.preferred))
                    }
                    bind(row.generation, winner)
                    work.reserve(op, null)
                    work.update(row.copy(state = "switched", consent = null))
                    check(db.audioProof(row.generation).copy(cutoff = proof.cutoff) == proof)
                }
                checkpoint("switched")
                verify(operation(op), fixed = true)
            }
            checkpoint("acknowledged")
            finish(operation(op))
        } catch (e: Exception) {
            withContext(NonCancellable) {
                val now = operation(op)
                if (now.state in setOf("queued", "running")) abandon(now)
                else if (now.state == "switched") compensate(now)
            }
            throw e
        }
    }

    private suspend fun abandon(row: RecordingWork) {
        val staged = work.children(row.id).any { it.name == "manifest" }
        db.withTransaction {
            work.reserve(row.id, null)
            work.update(row.copy(state = if (staged) "interrupted" else "stale", consent = null))
        }
        // Only clean incomplete staging when all sources are still independently readable.
        val root = root(row.id)
        if (!staged && root.exists() && bindings(row.id).values.all { files.read(it.asset) == it.asset }) {
            root.deleteRecursively()
        }
    }

    private fun checkOriginal(original: Original, asset: AssetEvidence, tree: Uri, root: File) {
        check(original.hash == asset.sha256 && files.read(asset) == asset)
        check(files.sidecars(asset, tree, settings.getSongCustomLrcFile(original.id), null) == original.sidecars)
        files.prove(root, original)
    }

    private suspend fun bind(id: String, asset: AssetEvidence) {
        val row = checkNotNull(catalog.recording(id))
        val prior = checkNotNull(catalog.lastBinding(id))
        if (prior.active == true && prior.asset == asset) return
        val now = System.currentTimeMillis()
        val song = row.song
        val next = song.rebindAudio(asset, settings.isLosslessArtworkActive.value)
        catalog.close(id, now)
        catalog.bind(listOf(AssetBinding(id, prior.version + 1, asset, now, null, true)))
        catalog.update(listOf(row.copy(song = next, status = "active", revision = row.revision + 1)))
        db.songDao().upsertAll(listOf(next))
        indexArtists(db, settings, db.songDao().getAllSongs())
        val saved = db.savedStateDao()
        saved.checkpoint()?.let { saved.save(it.copy(revision = it.revision + 1)) }
        AudioCacheManager.evict(song.uri.toUri())
    }

    suspend fun receipt(row: RecordingWork): UpgradeReceipt {
        val effects = work.children(row.id)
        val data = effects.single { it.name == "manifest" }.expected
        check(effects.single { it.name == "receipt" }.expected == data.historyHash())
        return gson.fromJson(data, UpgradeReceipt::class.java).also { check(it.choice.incumbent == row.generation) }
    }

    private suspend fun verify(row: RecordingWork, fixed: Boolean = false) {
        val receipt = receipt(row)
        val id = row.generation
        val winner = bindings(row.id).getValue(receipt.choice.preferred).asset
        check(winner.sha256 == receipt.winner && catalog.binding(id)?.asset == winner)
        check(current.resolve(id)?.uri.toString() == winner.locator)
        if (!fixed) check(files.decode(winner).pcm == receipt.pcm)
        db.withTransaction {
            receipt.choice.merge?.let { check(work.work(it)?.state == "verified") }
            val prior = checkNotNull(receipt.proof)
            val observed = db.audioProof(id, if (fixed) null else prior)
            check(observed.details == prior.details) { "Recording changed at ${row.state}" }
            check(observed.membership == prior.membership && observed.lists == prior.lists) { "Playlist changed at ${row.state}" }
            check(observed.copy(cutoff = prior.cutoff) == prior) { "Listening evidence changed at ${row.state}" }
            val saved = db.savedStateDao().checkpoint()?.payload?.let(SavedQueue::decode)
            check(saved?.slots.orEmpty().none { it.id != id && it.id in receipt.choice.revisions })
            check(catalog.playable(listOf(id)).single().song.uri == winner.locator)
        }
    }

    // Verify the actual player data source and decoder without starting a listening occurrence.
    private suspend fun prepareWinner(id: String) {
        val song = checkNotNull(current.resolve(id))
        val item = db.resolveQueue(listOf(song.queueItem())).single()
        check(item.localConfiguration?.uri == song.uri)
        withContext(Dispatchers.Main.immediate) {
            val probe = ExoPlayer.Builder(context)
                .setMediaSourceFactory(RhythmMediaDataSourceFactory.createMediaSourceFactory(context, current)).build()
            try {
                probe.setMediaItem(item)
                probe.prepare()
                check(kotlinx.coroutines.withTimeoutOrNull(10000) {
                    while (probe.playbackState != Player.STATE_READY) {
                        check(probe.playerError == null)
                        kotlinx.coroutines.delay(20)
                    }
                    true
                } == true)
                check(probe.duration > 0 && probe.isCurrentMediaItemSeekable)
            } finally {
                probe.release()
            }
        }
    }

    private suspend fun documents(row: RecordingWork) {
        val ids = work.subjects(row.id).map { it.subject }
        val linked = db.playlistDao().linksTo(row.generation).map { it.playlistId }
        for (doc in db.playlistState().documents()) {
            if (doc.playlistId !in linked && gson.fromJson(doc.members, Array<String>::class.java).none { it in ids }) continue
            val file = files.document(doc.uri)
            check(file.uri == doc.uri && sync.sync(file, doc.playlistId, false, exportOnly = true))
            val after = checkNotNull(db.playlistState().document(doc.uri))
            check(after.state == "ready" && file.granted() && PlaylistSync.digest(file.read()) == after.digest)
        }
    }

    private suspend fun finish(row: RecordingWork) {
        check(row.state == "switched")
        prepareWinner(row.generation)
        documents(row)
        verify(row)
        checkpoint("verified")
        work.update(row.copy(state = "active"))
    }

    private suspend fun effect(op: String, id: String) = work.children(op).single { it.name == "retire/$id" }

    private suspend fun distinct(row: RecordingWork, original: Original): AssetEvidence {
        val receipt = receipt(row)
        val sources = bindings(row.id)
        val old = sources.getValue(original.id).asset
        val winner = sources.getValue(receipt.choice.preferred).asset
        check(old.qualifiedAudio() && winner.qualifiedAudio() && old.installation == source && winner.installation == source &&
            old.locator != winner.locator && old.path != winner.path && old.fileKey != winner.fileKey &&
            old.alias != winner.alias && catalog.binding(row.generation)?.asset == winner)
        check(catalog.owners(old.locator).isEmpty() && catalog.ownersOfFile(checkNotNull(old.fileKey)).isEmpty() &&
            catalog.ownersAtPath(checkNotNull(old.path)).isEmpty())
        check(sources.keys.all { work.owner(it) == null && work.deleting(it) == 0 })
        return old
    }

    suspend fun request(op: String, id: String): Retirement = serialized(op) { row ->
        check(row.state == "active")
        val receipt = receipt(row)
        val original = receipt.originals.single { it.id == id }
        val old = distinct(row, original)
        val before = effect(op, id)
        check(before.state in setOf("pending", "declined", "retained") && before.expected == old.sha256)
        check(!files.gone(old))
        prepareWinner(row.generation)
        documents(row)
        verify(row)
        AudioLeases.exclusive(mapOf("retired/$id" to old.locator), awaitReaders = true) {
            checkOriginal(original, old, receipt.tree.toUri(), root(op))
            val attempt = before.copy(state = "intent", attempts = before.attempts + 1)
            ListeningRecorder.withCutoff(db) {
                db.withTransaction {
                    check(effect(op, id) == before && operation(op) == row)
                    check(db.audioProof(row.generation, receipt.proof) == receipt.proof)
                    work.update(attempt)
                }
            }
            checkpoint("intent")
            documents(row)
            check(distinct(row, original) == old)
            checkOriginal(original, old, receipt.tree.toUri(), root(op))
            verify(row)
            val winner = bindings(op).getValue(receipt.choice.preferred).asset
            check(files.read(winner) == winner && files.read(old) == old && files.version(winner) == winner)
            Retirement(op, id, attempt.attempts, files.request(old))
        }
    }

    suspend fun result(op: String, id: String, attempt: Int, approved: Boolean) = serialized(op) { row ->
        val effect = effect(op, id)
        check(effect.attempts == attempt)
        if (effect.state in setOf("intent", "retained")) observe(row, id, approved)
    }

    private suspend fun observe(row: RecordingWork, id: String, approved: Boolean?) {
        val receipt = receipt(row)
        val original = receipt.originals.single { it.id == id }
        val old = distinct(row, original)
        val intent = effect(row.id, id)
        check(intent.state in setOf("intent", "retained") && intent.expected == old.sha256)
        files.prove(root(row.id), original)
        val state = if (files.gone(old)) "retired" else {
            check(files.read(old) == old)
            if (approved == false) "declined" else "retained"
        }
        verify(row)
        documents(row)
        checkpoint("observed")
        work.update(intent.copy(state = state))
    }

    private suspend fun compensate(row: RecordingWork) {
        try {
            rollback(row)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the pending operation and both sources pinned until they are accessible.
        }
    }

    suspend fun undo(op: String) = serialized(op) { row ->
        check(row.state in setOf("active", "switched", "restoring"))
        rollback(row)
    }

    // Compensate the pointer only. Never replay an old catalog, playlist or history snapshot.
    private suspend fun rollback(row: RecordingWork) {
        val id = row.generation
        val receipt = receipt(row)
        val sources = bindings(row.id)
        val winner = sources.getValue(receipt.choice.preferred).asset
        val current = checkNotNull(catalog.lastBinding(id))
        check(sources.keys.all { work.deleting(it) == 0 && work.owner(it) == null })
        check(current.asset == winner && catalog.recording(id)?.status in setOf("active", "missing"))
        val created = mutableListOf<AssetEvidence>()
        val restored = receipt.originals.associate { original ->
            val key = original.id
            val prior = sources.getValue(key).asset
            files.prove(root(row.id), original)
            val name = "restore/$key"
            val started = work.children(row.id).singleOrNull { it.name == name }
            val asset = when {
                started != null -> files.restored(prior, checkNotNull(started.observed).toUri())
                !files.gone(prior, created) -> prior
                else -> {
                    check(effect(row.id, key).state in setOf("retired", "intent"))
                    val intent = WorkEffect(row.id, name, prior.sha256, "intent", 1)
                    db.withTransaction {
                        work.update(row.copy(state = "restoring"))
                        work.attach(listOf(intent))
                    }
                    val uri = files.restore(prior, root(row.id).resolve("${original.index}/audio"), created) {
                        work.update(intent.copy(state = "created", observed = it.toString()))
                    }
                    files.restored(prior, uri)
                }
            }
            check(files.read(asset) == asset)
            files.decode(asset)
            if (asset != prior) created.add(asset)
            key to asset
        }
        val missingWinner = files.gone(winner, created)
        val old = restored[id] ?: if (missingWinner) restored.values.first() else winner
        val locators = restored.mapValues { it.value.locator } + ("winner" to winner.locator)
        ServiceQueue.switchAudio(db, row.id, locators) {
            check(files.read(old) == old)
            val returnArrival = receipt.choice.merge == null && !missingWinner && files.read(winner) == winner
            db.withTransaction {
                check(catalog.lastBinding(id) == current && sources.keys.all { work.deleting(it) == 0 && work.owner(it) == null })
                bind(id, old)
                for ((key, asset) in restored) {
                    if (key == id || asset == sources.getValue(key).asset) continue
                    val prior = checkNotNull(catalog.lastBinding(key))
                    check(prior.active == null && prior.asset == sources.getValue(key).asset)
                    val now = System.currentTimeMillis()
                    catalog.bind(listOf(AssetBinding(key, prior.version + 1, asset, now, now, null)))
                }
                if (returnArrival) {
                    val donor = checkNotNull(catalog.recording(receipt.choice.preferred))
                    check(donor.status == "superseded")
                    bind(donor.song.id, winner)
                }
                work.children(row.id).filter { it.state in setOf("intent", "created") }.forEach {
                    work.update(it.copy(state = "closed"))
                }
                work.update(row.copy(state = "rebound"))
            }
        }
        finishRollback(operation(row.id))
    }

    private suspend fun finishRollback(row: RecordingWork) {
        documents(row)
        checkNotNull(current.resolve(row.generation))
        work.update(row.copy(state = "restored"))
    }

    suspend fun dispose(op: String) = serialized(op) { row ->
        check(row.state in setOf("restored", "interrupted"))
        disposeFiles(row)
    }

    private suspend fun disposeFiles(row: RecordingWork) {
        val op = row.id
        val receipt = receipt(row)
        val root = root(op)
        // A crash may leave only some files. Recheck every restored source even on replay.
        for (original in receipt.originals) {
            val asset = checkNotNull(catalog.lastBinding(original.id)).asset
            check(original.hash == asset.sha256 && files.read(asset) == asset)
            check(files.sidecars(asset, receipt.tree.toUri(), settings.getSongCustomLrcFile(original.id), null) == original.sidecars)
            files.decode(asset)
            if (row.state != "disposing") files.prove(root, original)
        }
        if (row.state != "disposing") work.update(row.copy(state = "disposing"))
        for (original in receipt.originals) {
            val dir = root.resolve(original.index.toString())
            check(dir.canonicalFile == root.canonicalFile.resolve(original.index.toString()))
            for ((name, _) in original.files()) {
                val file = dir.resolve(name)
                check(!file.exists() || file.delete())
            }
            check(!dir.exists() || dir.delete())
        }
        check(!root.exists() || root.delete())
        work.update(row.copy(state = "disposed", consent = null))
    }

    /** Called under scanLock before orphan handling. Never launch consent or retry deletion here. */
    suspend fun recover() {
        for (row in pending()) RecordingJournal.locked(work.subjects(row.id).map { it.subject }) {
            try {
                when (row.state) {
                    "queued" -> start(row)
                    "running" -> abandon(row)
                    "switched" -> {
                        val locators = bindings(row.id).mapValues { it.value.asset.locator }
                        ServiceQueue.switchAudio(db, row.id, locators) { verify(row) }
                        finish(row)
                    }
                    "active" -> {
                        val receipt = receipt(row)
                        val winner = bindings(row.id).getValue(receipt.choice.preferred).asset
                        if (catalog.lastBinding(row.generation)?.asset == winner && files.gone(winner)) {
                            rollback(row)
                        } else {
                            for (original in receipt.originals) if (effect(row.id, original.id).state == "intent")
                                observe(row, original.id, null)
                        }
                    }
                    "restoring" -> rollback(row)
                    "rebound" -> finishRollback(row)
                    "disposing" -> disposeFiles(row)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // An unresolved external observation stays visible. No repeated destructive work.
                if (row.state == "switched") compensate(row)
            }
        }
    }
}
