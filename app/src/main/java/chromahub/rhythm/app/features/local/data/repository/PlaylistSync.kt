package chromahub.rhythm.app.features.local.data.repository

import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.backup.containsCredentials
import chromahub.rhythm.app.core.domain.backup.hex
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.features.local.data.database.ManagedDocument
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.SavedLink
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.infrastructure.service.player.isCatalogItem
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.util.GsonUtils
import chromahub.rhythm.app.util.M3uDocument
import chromahub.rhythm.app.util.PlaylistSerializer
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal interface PlaylistDocument {
    val uri: String
    val directory: String?
    fun granted(): Boolean
    fun read(): ByteArray
    fun write(bytes: ByteArray)
}

internal class PlaylistSync(private val db: RhythmDatabase, private val assets: CurrentAsset) {
    private val store = PlaylistStore(db)
    private val state = db.playlistState()
    private val gson = GsonUtils.gson

    companion object {
        private val lock = Mutex()
        fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).hex()
    }

    private fun baseline(uri: String, playlist: Playlist, sha: String) = ManagedDocument(
        uri, playlist.id, sha, playlist.revision, gson.toJson(playlist.songs.map { it.id }),
        gson.toJson(playlist.songs.map { PlaylistSerializer.location(it) }), "ready"
    )

    private suspend fun verify(songs: List<Song>) {
        check(songs.all { song ->
            !containsCredentials(PlaylistSerializer.location(song)) && (!song.isCatalogItem() ||
                assets.resolve(song.id)?.let { it.uri == song.uri && it.path == song.path } == true)
        })
    }

    // A document has no row-generation evidence. Refuse recycled paths and URIs
    // even when the new recording is itself playable.
    suspend fun resolve(entries: List<PlaylistSerializer.ParsedTrackEntry>, directory: String?): List<Song> {
        val available = db.songDao().storedSongs().map { it.toSong() }
        val songs = PlaylistSerializer.resolveEntries(entries, available, directory)
        require(songs.size == entries.size) { "Unresolved or repeated playlist location" }
        verify(songs)
        val aliases = db.recordingDao().protectedAliases().toSet()
        val bindings = db.recordingDao().history()
        val active = bindings.filter { it.active == true }.associateBy { it.recordingId }
        val history = bindings.filter { it.active != true }
        val paths = history.groupBy { it.asset.path }
        val locators = history.groupBy { it.asset.locator }
        check(songs.none { song ->
            val current = active[song.id]?.asset
            (locators[song.uri.toString()].orEmpty() + song.path?.let { paths[it] }.orEmpty()).any {
                it.recordingId != song.id && (it !in aliases || it.asset != current)
            }
        })
        return songs
    }

    private suspend fun backup(bytes: ByteArray, key: String, sha: String) {
        val saved = db.savedStateDao()
        if (saved.parts(key).isEmpty()) {
            val encoded = Base64.getEncoder().encodeToString(bytes)
            saved.preserve(encoded.chunked(128 * 1024).mapIndexed { i, part -> SavedLink(key, i, null, part) })
        }
        check(digest(Base64.getDecoder().decode(saved.parts(key).joinToString(""))) == sha)
    }

    suspend fun canCreate(id: String): Boolean {
        val local = store.read(id).singleOrNull() ?: return false
        if (local.unavailableCount != 0) return false
        verify(local.songs)
        return true
    }

    suspend fun sync(doc: PlaylistDocument, id: String, created: Boolean, exportOnly: Boolean = false) = lock.withLock {
        check(doc.granted())
        val prior = state.document(doc.uri)
        if (prior == null && !created) return@withLock false
        if (prior != null && (prior.playlistId != id || prior.state != "ready" &&
                !(exportOnly && prior.state == "writing"))) return@withLock false
        val local = store.read(id).singleOrNull() ?: return@withLock false
        if (local.unavailableCount != 0) return@withLock false
        val bytes = doc.read()
        if (prior == null && bytes.isNotEmpty()) return@withLock false
        val sha = digest(bytes)
        val key = "m3u/${digest(doc.uri.toByteArray())}/$sha"
        val current = baseline(doc.uri, local, sha)
        val remoteChanged = prior != null && sha != prior.digest
        val localChanged = current.copy(digest = prior?.digest ?: sha) != prior
        if (!remoteChanged && !localChanged) return@withLock true

        suspend fun unchanged() = doc.granted() && state.document(doc.uri) == prior &&
            store.read(id).singleOrNull() == local && digest(doc.read()) == sha

        fun decode(value: String?) = value?.let { gson.fromJson(it, Array<String>::class.java).toList() }.orEmpty()
        if (exportOnly && remoteChanged) {
            // After death only acknowledge a byte-exact result rendered from the durable backup.
            if (prior.state != "writing") return@withLock false
            val saved = db.savedStateDao().parts("m3u/${digest(doc.uri.toByteArray())}/${prior.digest}")
            val old = Base64.getDecoder().decode(saved.joinToString(""))
            check(digest(old) == prior.digest)
            check(bytes.contentEquals(M3uDocument(old).render(decode(prior.members), decode(prior.locations), local)))
            verify(local.songs)
            db.withTransaction {
                check(unchanged())
                backup(bytes, key, sha)
                state.save(current)
            }
            return@withLock true
        }
        val document = M3uDocument(bytes)
        check(!containsCredentials(document.text))
        verify(local.songs)
        if (remoteChanged) {
            if (localChanged || local.isDefault || db.savedStateDao().parts(key).isNotEmpty())
                return@withLock false
            val entries = PlaylistSerializer.parseM3u(document.text).entries
            val songs = resolve(entries, doc.directory)
            if (songs.isEmpty() && local.songs.isNotEmpty()) return@withLock false
            db.withTransaction {
                check(unchanged())
                backup(bytes, key, sha)
                store.replace(id, local.revision, songs.map { it.id })
                val after = store.read(id).single()
                check(after.songs == songs && doc.granted() && digest(doc.read()) == sha)
                state.save(baseline(doc.uri, after, sha))
            }
        } else {
            val output = document.render(decode(prior?.members), decode(prior?.locations), local)
            check(!containsCredentials(M3uDocument(output).text))
            // Commit a verified recovery copy before truncation. An interrupted or
            // short write must never look like a subsequent independent edit.
            val intent = (prior ?: current).copy(state = "writing")
            db.withTransaction {
                check(unchanged())
                if (bytes.isNotEmpty()) backup(bytes, key, sha)
                state.save(intent)
            }
            db.withTransaction {
                check(state.document(doc.uri) == intent && store.read(id).singleOrNull() == local)
                check(doc.granted() && digest(doc.read()) == sha)
                if (!bytes.contentEquals(output)) doc.write(output)
                check(doc.granted() && doc.read().contentEquals(output))
                val written = digest(output)
                backup(output, "m3u/${digest(doc.uri.toByteArray())}/$written", written)
                state.save(current.copy(digest = written))
            }
        }
        true
    }
}
