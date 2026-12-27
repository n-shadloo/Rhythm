package chromahub.rhythm.app.features.local.data.repository

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.features.local.data.database.Favorite
import chromahub.rhythm.app.features.local.data.database.PlaybackCheckpoint
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.SavedLink
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistEntity
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistSongEntity
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Playlist
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.util.GsonUtils
import com.google.gson.JsonParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** No reverse numeric alias matching. The existing ID is a durable key or an unresolved reference. */
internal class SavedLibrary(
    private val context: Context,
    private val settings: AppSettings = AppSettings.getInstance(context),
    private val db: RhythmDatabase = RhythmDatabase.getInstance(context)
) {
    private val state = db.savedStateDao()
    private val playlists = db.playlistDao()
    private val gson = GsonUtils.gson

    private suspend fun importOnce(): PlaybackCheckpoint {
        state.checkpoint()?.let { return it }
        val links = mutableListOf<SavedLink>()
        val prefs = settings.prefs.all
        fun ids(key: String): List<String> {
            val raw = prefs[key] as? String ?: return emptyList()
            return JsonParser.parseString(raw).asJsonArray.mapIndexed { i, item ->
                require(item.asJsonPrimitive.isString && item.asString.isNotBlank())
                links.add(SavedLink(key, i, item.asString, item.toString()))
                item.asString
            }
        }

        val favorites = ids("favorite_songs")
        ids("recently_played")
        ids("blacklisted_songs")
        ids("whitelisted_songs")
        for (key in listOf("recently_played_song_cache", "song_custom_lrc_files", "song_lyrics_preferences",
                "song_play_counts", "blacklisted_folders", "whitelisted_folders", "playlists")) {
            val raw = prefs[key] as? String ?: continue
            links.add(SavedLink(key, -1, null, raw))
            val data = JsonParser.parseString(raw)
            if (data.isJsonObject) data.asJsonObject.entrySet().forEachIndexed { i, (id, value) ->
                links.add(SavedLink(key, i, id, value.toString()))
            }
            if (key == "recently_played_song_cache") data.asJsonArray.forEachIndexed { i, item ->
                links.add(SavedLink(key, i, item.asJsonObject["id"].asString, item.toString()))
            }
        }
        for (key in listOf("mood_preferences", "time_based_preferences")) {
            val raw = prefs[key] as? String ?: continue
            links.add(SavedLink(key, -1, null, raw))
            JsonParser.parseString(raw).asJsonObject.entrySet().forEach { (group, values) ->
                values.asJsonArray.forEachIndexed { i, id ->
                    links.add(SavedLink("$key/$group", i, id.asString, id.toString()))
                }
            }
        }
        for (name in listOf("artwork_overrides", "genre_cache")) {
            context.getSharedPreferences(name, 0).all.toSortedMap().entries.forEachIndexed { i, (key, value) ->
                links.add(SavedLink(name, i, key.substringAfter('_'), gson.toJson(mapOf(key to value))))
            }
        }
        val legacy = (prefs["playlists"] as? String)?.let { gson.fromJson(it, Array<Playlist>::class.java) }
        for (playlist in legacy.orEmpty()) {
            if (playlists.getPlaylistById(playlist.id) != null) continue
            playlists.insertPlaylist(PlaylistEntity(playlist.id, playlist.name, playlist.dateCreated,
                playlist.dateModified, playlist.artworkUri?.toString()))
            db.songDao().storeStreams(playlist.songs)
            playlists.insertPlaylistSongs(playlist.songs.distinctBy { it.id }.mapIndexed { i, song ->
                PlaylistSongEntity(playlist.id, song.id, i)
            })
        }
        for (playlist in playlists.getAllPlaylists()) {
            val source = "playlist/" + playlist.id
            links.add(SavedLink(source, -1, null, gson.toJson(playlist)))
            playlists.members(playlist.id).forEachIndexed { i, row ->
                links.add(SavedLink(source, i, row.songId, gson.toJson(row)))
            }
        }
        db.audioBookmarkDao().getAllBookmarks().forEachIndexed { i, row ->
            links.add(SavedLink("bookmark", i, row.songId, gson.toJson(row)))
        }
        db.transitionRuleDao().getAllRules().forEachIndexed { i, rule ->
            links.add(SavedLink("transition/from", i, rule.fromSongId, gson.toJson(rule)))
            links.add(SavedLink("transition/to", i, rule.toSongId, rule.id))
            links.add(SavedLink("transition/" + rule.scopeType, i, rule.scopeId, rule.id))
        }
        val liked = playlists.getSongIdsForPlaylist("1")
        val membership = favorites.toSet()
        val ordered = if ("favorite_songs" in prefs) liked.filter { it in membership } + favorites else liked
        writeFavorites(ordered.distinct())
        val queue = if (settings.queuePersistenceEnabled.value) {
            for (key in listOf("saved_queue_index", "saved_playback_position", "saved_original_queue_source",
                    "saved_shuffle_state", "saved_repeat_mode")) {
                prefs[key]?.let { links.add(SavedLink(key, -1, null, gson.toJson(it))) }
            }
            SavedQueue.import(ids("saved_queue"), ids("saved_original_queue"), settings.savedQueueIndex.value,
                settings.savedPlaybackPosition.value, settings.savedOriginalQueueSource.value,
                settings.savedShuffleState.value, settings.savedRepeatMode.value)
        } else null
        state.preserve(links)
        return PlaybackCheckpoint(revision = 0, epoch = settings.queueEpoch, payload = queue?.encode()).also {
            state.save(it)
        }
    }

    private suspend fun writeFavorites(ids: List<String>) {
        state.clearFavorites()
        state.insertFavorites(ids.mapIndexed { i, id -> Favorite(id, i) })
        if (playlists.getPlaylistById("1") != null) {
            playlists.updatePlaylistSongs("1", ids.mapIndexed { i, id -> PlaylistSongEntity("1", id, i) })
        }
    }

    suspend fun favorites(
        streams: List<Song> = emptyList(),
        change: ((MutableSet<String>) -> Unit)? = null
    ): Set<String> = lock.withLock {
        val updated = db.withTransaction {
            importOnce()
            val ids = state.favorites().toMutableSet()
            if (change == null && playlists.getPlaylistById("1") != null &&
                playlists.getSongIdsForPlaylist("1") != ids.toList()) writeFavorites(ids.toList())
            if (change != null) {
                db.songDao().storeStreams(streams)
                change(ids)
                writeFavorites(ids.toList())
            }
            ids
        }
        settings.setFavoriteSongs(gson.toJson(updated))
        updated
    }

    suspend fun load(): PlaybackCheckpoint = lock.withLock {
        val row = db.withTransaction {
            val current = importOnce()
            val epoch = settings.queueEpoch
            if (current.epoch == epoch && (settings.queuePersistenceEnabled.value || current.payload == null)) current
            else current.copy(payload = null, epoch = epoch, revision = current.revision + 1).also { state.save(it) }
        }
        // Recover a crash between committing Room and replacing either compatibility export.
        settings.publishQueue(row.epoch, row.payload?.let(SavedQueue::decode))
        settings.setFavoriteSongs(gson.toJson(state.favorites()))
        row
    }

    suspend fun save(expected: PlaybackCheckpoint, queue: SavedQueue?, streams: List<Song>): PlaybackCheckpoint? =
        lock.withLock {
            val next = db.withTransaction {
                val current = importOnce()
                if (current != expected || settings.queueEpoch != expected.epoch ||
                    !settings.queuePersistenceEnabled.value) return@withTransaction null
                db.songDao().storeStreams(streams)
                current.copy(revision = current.revision + 1, payload = queue?.encode()).also { state.save(it) }
            }
            if (next != null) settings.publishQueue(next.epoch, queue)
            next
        }

    companion object {
        // Covers publication after the Room commit too, across service, widget and UI instances.
        private val lock = Mutex()
    }
}
