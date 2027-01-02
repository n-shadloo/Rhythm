package chromahub.rhythm.app.features.local.data.repository

import android.net.Uri
import androidx.room.withTransaction
import chromahub.rhythm.app.features.local.data.database.Favorite
import chromahub.rhythm.app.features.local.data.database.PlaylistVersion
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistEntity
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistSongEntity
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.infrastructure.service.player.isCatalogItem
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.data.model.Song

/** All checks and edits share the Room transaction with scans, favorites and retirement. */
internal class PlaylistStore(private val db: RhythmDatabase) {
    private val dao = db.playlistDao()
    private val state = db.playlistState()
    val changes get() = db.invalidationTracker.createFlow("playlists", "playlist_songs", "personal_bindings",
        "personal_playlist_versions", "personal_missing", "songs", "personal_recordings")

    suspend fun revision(id: String) = state.revision(id) ?: 0L

    suspend fun read(id: String? = null, volumes: Set<String>? = null): List<Playlist> = db.withTransaction {
        val parents = if (id == null) dao.getAllPlaylists() else listOfNotNull(dao.getPlaylistById(id))
        val members = parents.associate { it.id to dao.getSongIdsForPlaylist(it.id) }
        val keys = members.values.flatten().distinct()
        val playable = db.recordingDao().playable(keys).filter {
            volumes == null || it.volume in volumes
        }.map { it.song.toSong() }
        val streams = db.songDao().getSongsByIds(keys).map { it.toSong() }
            .filter { it.uri.scheme in setOf("http", "https", "streaming") }
        val byId = (streams + playable).associateBy { it.id }
        val review = state.missing().filter { it.checks >= 2 }.mapTo(hashSetOf()) { it.songId }
        parents.map { row ->
            val ids = members.getValue(row.id)
            val songs = ids.mapNotNull { byId[it] }
            // An official app-private URI cannot survive import. Resolve only a
            // single validated image name under the selected generation.
            val artwork = row.artworkUri?.let { raw ->
                if (!raw.startsWith("playlist-image:")) Uri.parse(raw) else {
                    val name = raw.removePrefix("playlist-image:")
                    require(chromahub.rhythm.app.core.domain.backup.safeSegment(name))
                    val database = java.io.File(checkNotNull(db.openHelper.readableDatabase.path))
                    val file = database.resolveSibling("files/playlist_images").resolve(name)
                    file.takeIf { it.isFile }?.let(Uri::fromFile)
                }
            }
            Playlist(row.id, row.name, songs, row.dateCreated, row.dateModified, artwork,
                revision(row.id), ids.size - songs.size, ids.filter { it in review && it !in byId })
        }
    }

    suspend fun create(playlist: Playlist, legacy: Boolean = false) = db.withTransaction {
        val id = playlist.id
        check(dao.getPlaylistById(id) == null && state.revision(id) == null)
        dao.insertPlaylist(PlaylistEntity(id, playlist.name, playlist.dateCreated,
            playlist.dateModified, playlist.artworkUri?.toString()))
        db.songDao().storeStreams(playlist.songs)
        val ids = playlist.songs.map { it.id }
        if (!legacy) requireAvailable(playlist.songs)
        replace(id, 0, ids, touch = false)
    }

    private suspend fun requireAvailable(songs: List<Song>) {
        val local = songs.filter { it.isCatalogItem() }
        val records = db.recordingDao().playable(local.map { it.id }).associateBy { it.song.id }
        check(local.all { records[it.id]?.song?.uri == it.uri.toString() })
        check(songs.filterNot { it.isCatalogItem() }.chunked(450).all { chunk ->
            db.songDao().reservedIds(chunk.map { it.id }).isEmpty()
        })
    }

    // Targeted add/remove commands rebase on the latest committed order.
    suspend fun add(id: String, songs: List<Song>) = db.withTransaction {
        val before = dao.getSongIdsForPlaylist(id)
        val existing = before.toSet()
        val added = songs.distinctBy { it.id }.filterNot { it.id in existing }
        requireAvailable(added)
        db.songDao().storeStreams(added)
        replace(id, revision(id), before + added.map { it.id })
        added.size
    }

    suspend fun remove(id: String, keys: Set<String>) = db.withTransaction {
        val before = dao.getSongIdsForPlaylist(id)
        val after = before.filterNot { it in keys }
        replace(id, revision(id), after)
        before.size - after.size
    }

    suspend fun reorder(before: Playlist, order: List<String>) = db.withTransaction {
        val visible = before.songs.mapTo(hashSetOf()) { it.id }
        check(order.size == visible.size && order.toSet() == visible)
        val current = read(before.id).single()
        check(current.songs.map { it.id } == before.songs.map { it.id })
        val next = order.iterator()
        replace(before.id, before.revision, dao.getSongIdsForPlaylist(before.id).map {
            if (it in visible) next.next() else it
        })
    }

    suspend fun regenerate(before: Playlist, songs: List<Song>) = db.withTransaction {
        if (revision(before.id) != before.revision) return@withTransaction
        val keys = songs.map { it.id }.distinct()
        val previous = dao.getSongIdsForPlaylist(before.id)
        val available = db.recordingDao().playable((keys + previous).distinct()).mapTo(hashSetOf()) { it.song.id }
        val next = keys.filterTo(mutableListOf()) { it in available }
        previous.forEachIndexed { index, key ->
            if (key !in available) next.add(minOf(index, next.size), key)
        }
        replace(before.id, before.revision, next)
    }

    suspend fun replace(id: String, expected: Long, ids: List<String>, touch: Boolean = true) = db.withTransaction {
        val parent = checkNotNull(dao.getPlaylistById(id))
        check(revision(id) == expected)
        check(ids.toSet().size == ids.size)
        val deleted = state.retired().toSet()
        val existing = dao.getSongIdsForPlaylist(id)
        if (existing == ids) return@withTransaction
        check(ids.none { it in deleted && it !in existing })
        dao.updatePlaylistSongs(id, ids.mapIndexed { i, key -> PlaylistSongEntity(id, key, i) })
        if (id == "1") {
            db.savedStateDao().clearFavorites()
            db.savedStateDao().insertFavorites(ids.mapIndexed { i, key -> Favorite(key, i) })
        }
        if (touch) dao.insertPlaylist(parent.copy(dateModified = System.currentTimeMillis()))
        state.save(PlaylistVersion(id, expected + 1))
    }

    suspend fun update(before: Playlist, name: String? = before.name, artwork: Uri? = before.artworkUri) =
        db.withTransaction {
            val row = checkNotNull(dao.getPlaylistById(before.id))
            check(revision(row.id) == before.revision)
            if (name == null) {
                check(!before.isDefault)
                dao.deletePlaylistById(row.id)
            } else dao.insertPlaylist(row.copy(name = name, artworkUri = artwork?.toString(),
                dateModified = System.currentTimeMillis()))
            state.save(PlaylistVersion(row.id, before.revision + 1))
        }
}
