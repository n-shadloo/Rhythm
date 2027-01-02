package chromahub.rhythm.app.core.domain.backup

import chromahub.rhythm.app.shared.data.repository.HistoryIndex
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.scan.editCatalog
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.ArtistEntity
import chromahub.rhythm.app.features.local.data.database.entity.artistTileIds
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistEntity
import chromahub.rhythm.app.features.local.data.database.entity.SongArtistEntity
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.network.NetworkClient
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.util.ArtistSeparator
import chromahub.rhythm.app.util.AudioFormatDetector
import com.google.gson.Gson
import java.io.File
import java.security.MessageDigest

internal val audioPermission get() = if (Build.VERSION.SDK_INT >= 33)
    Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE

internal fun inventory(context: Context): String {
    check(context.checkSelfPermission(audioPermission) == PackageManager.PERMISSION_GRANTED)
    check(Environment.getExternalStorageState() in setOf(Environment.MEDIA_MOUNTED, Environment.MEDIA_MOUNTED_READ_ONLY))
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(value: String?) {
        digest.update("${value?.length}:$value".toByteArray())
    }
    val volumes = if (Build.VERSION.SDK_INT >= 29) MediaStore.getExternalVolumeNames(context)
        else setOf("external")
    check(volumes.isNotEmpty())
    for (volume in volumes.sorted()) {
        add(volume)
        if (Build.VERSION.SDK_INT >= 30) {
            add(checkNotNull(MediaStore.getVersion(context, volume)))
            add(MediaStore.getGeneration(context, volume).toString())
        } else add(checkNotNull(MediaStore.getVersion(context)))
        val fields = arrayOf("_id", "_data", "_size", "date_modified", "duration", "title", "artist", "album")
        checkNotNull(context.contentResolver.query(MediaStore.Audio.Media.getContentUri(volume),
            fields, null, null, "_id")).use { rows ->
            var count = 0
            while (rows.moveToNext()) {
                fields.indices.forEach { add(rows.getString(it)) }
                count++
            }
            check(count == rows.count)
        }
    }
    return digest.digest().hex()
}

// Materialize a writable generation separately from both sealed inputs. A
// partial copy is never selected and can be replayed from the immutable source.
internal fun RestoreGeneration.copyLibrary(target: RestoreGeneration) {
    for (name in listOf("library.db", "files", "cache")) {
        val input = root.resolve(name)
        if (!input.exists()) continue
        for (file in input.walkTopDown().onFail { _, error -> throw error }) {
            val output = target.root.resolve(file.relativeTo(root).path)
            if (file.isDirectory) output.mkdirs() else {
                output.outputStream().use { out ->
                    file.inputStream().use { it.copyTo(out) }
                    out.fd.sync()
                }
                check(output.sha256() == file.sha256())
            }
        }
    }
    target.filesDir.mkdirs()
    target.cacheDir.mkdirs()
    for (name in SnapshotStores.preferences) {
        val original = getSharedPreferences(name, 0).all
        val prefs = target.getSharedPreferences(name, 0)
        val editor = prefs.edit().clear()
        for ((key, value) in original) when (value) {
            is String -> editor.putString(key, value)
            is Set<*> -> editor.putStringSet(key, value.map { it as String }.toSet())
            is Boolean -> editor.putBoolean(key, value)
            is Float -> editor.putFloat(key, value)
            is Int -> editor.putInt(key, value)
            is Long -> editor.putLong(key, value)
            else -> error("Unsupported preference")
        }
        check(editor.commit() && prefs.all == original)
    }
}

internal suspend fun inspectAudio(context: Context, db: RhythmDatabase, settings: AppSettings, song: SongEntity) {
    val revision = db.recordingDao().revision()
    check(db.songDao().getSongById(song.id) == song)
    val uri = song.uri.toUri()
    check(uri.scheme == "file" || uri.authority == MediaStore.AUTHORITY && uri.scheme == "content")
    val format = AudioFormatDetector.detectFormat(context, uri)
    val reader = MediaMetadataRetriever()
    val genre = try {
        reader.setDataSource(context, uri)
        check(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes")
        song.genre ?: reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE)
    } finally {
        reader.release()
    }
    val updated = song.copy(genre = genre,
        bitrate = song.bitrate ?: if (format.bitrateKbps > 0) format.bitrateKbps * 1000 else -1,
        sampleRate = song.sampleRate ?: format.sampleRateHz.takeIf { it > 0 } ?: -1,
        channels = song.channels ?: format.channelCount.takeIf { it > 0 } ?: -1,
        codec = song.codec ?: format.codec)
    if (updated != song) check(db.editCatalog(settings, revision, listOf(updated)))
    check(db.songDao().getSongById(song.id) == updated)
}

internal fun inspectArtwork(context: Context, song: SongEntity) {
    val reader = MediaMetadataRetriever()
    try {
        reader.setDataSource(context, song.uri.toUri())
        // Covers are served lazily through the existing local artwork provider.
        reader.embeddedPicture?.let { check(it.isNotEmpty()) }
    } finally {
        reader.release()
    }
}

internal suspend fun hasCandidate(context: Context, run: SetupRun, song: SongEntity): Boolean {
    val network = context.getSystemService(ConnectivityManager::class.java)
    val caps = checkNotNull(network.getNetworkCapabilities(network.activeNetwork))
    check(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    check(song.title.isNotBlank() && song.artist.isNotBlank())
    return NetworkClient.setupCandidate(run, song.title, song.artist)
}

internal suspend fun indexArtists(db: RhythmDatabase, settings: AppSettings, songs: List<SongEntity>, verifyOnly: Boolean = false) {
    val delimiters = settings.artistSeparatorDelimiters.value
    val enabled = settings.artistSeparatorEnabled.value
    db.withTransaction {
        for (album in listOf(false, true)) {
            val rows = songs.flatMap { song ->
                val name = song.albumArtist?.takeIf { album && it.isNotBlank() && it != "<unknown>" } ?: song.artist
                ArtistSeparator.splitArtistNames(name, delimiters, enabled)
                    .filter { it.isNotBlank() && it != "<unknown>" }.map { SongArtistEntity(song.id, it, album) }
            }.toSet()
            val dao = db.songArtistDao()
            if (!verifyOnly) dao.replaceAll(rows.toList(), album)
            check(dao.getAllSongArtists(album).toSet() == rows)
            val previous = db.artistDao().getArtists(album).associateBy { it.name }
            val credits = dao.getAggregatedArtists(album)
            val ids = artistTileIds(credits.map { it.artistName }, album)
            val artists = credits.map {
                ArtistEntity(ids.getValue(it.artistName), it.artistName, previous[it.artistName]?.artworkUri,
                    it.albumCount, it.trackCount, album)
            }
            if (!verifyOnly) db.artistDao().replaceAll(artists, album)
            check(db.artistDao().getArtists(album).toSet() == artists.toSet())
        }
    }
    if (!verifyOnly) settings.setArtistSeparatorCacheSignature("$enabled|${if (enabled) delimiters else ""}")
}

internal suspend fun checkHistory(
    context: Context, db: RhythmDatabase, cutoff: Long = System.currentTimeMillis(),
    zone: String = java.time.ZoneId.systemDefault().id
) {
    HistoryIndex(db).freeze(context, cutoff, zone)
    val history = File(context.filesDir, "playback_history.json")
    if (!history.exists()) {
        check(!File(context.filesDir, "playback_history.json.tmp").exists())
        return
    }
    val events = history.bufferedReader().use {
        Gson().fromJson(it, Array<PlaybackStatsRepository.PlaybackEvent>::class.java).toList()
    }
    check(events.all { it.songId.isNotBlank() })
}

internal suspend fun preparePlaylists(db: RhythmDatabase, settings: AppSettings, cutoff: Long) {
    val dao = db.playlistDao()
    db.withTransaction {
        val existing = dao.getAllPlaylists().associateBy { it.id }
        // A preferences-only legacy collection needs a verified transfer.
        // Creating defaults here would silently mask it on the first Room read.
        check(existing.isNotEmpty() || settings.playlists.value.orEmpty().trim() in setOf("", "[]"))
        suspend fun ensure(id: String, name: String, enabled: Boolean) {
            if (enabled && id !in existing) {
                val row = PlaylistEntity(id, name, cutoff, cutoff, null)
                dao.insertPlaylist(row)
                check(dao.getPlaylistById(id) == row)
            }
        }
        ensure("1", "Liked", settings.showLikedInPlaylists.value)
        if (settings.defaultPlaylistsEnabled.value) {
            ensure("2", "Recently Added", settings.smartPlaylistRecentlyAdded.value)
            ensure("3", "Most Played", settings.smartPlaylistMostPlayed.value)
            ensure("4", "On Repeat", settings.smartPlaylistOnRepeat.value)
            ensure("5", "Forgotten Favorites", settings.smartPlaylistForgottenFavorites.value)
            ensure("6", "Recently Played", settings.smartPlaylistRecentlyPlayed.value)
        }
    }
}

// Imported playlist gaps have metadata and an explicit inert locator. Never
// excuse an absent active song, a broken binding, or a missing queue target.
internal fun RhythmDatabase.officialGaps(): Set<String> = openHelper.readableDatabase.query("""
    SELECT r.id FROM personal_recordings r
    WHERE r.status='unresolved' AND r.dateSource='official_missing'
      AND r.uri='unavailable:' || r.id AND length(r.path)>0
      AND NOT EXISTS (SELECT 1 FROM personal_bindings b WHERE b.recordingId=r.id)
      AND NOT EXISTS (SELECT 1 FROM songs s WHERE s.id=r.id)
""").use { rows -> buildSet { while (rows.moveToNext()) add(rows.getString(0)) } }

internal fun checkReferences(context: Context, db: RhythmDatabase) = db.runInTransaction {
    val sql = db.openHelper.writableDatabase
    RestoreGeneration.integrity(sql)
    val gaps = db.officialGaps()
    sql.query("""SELECT p.songId FROM playlist_songs p LEFT JOIN songs s ON s.id=p.songId
        WHERE s.id IS NULL""").use { rows ->
        while (rows.moveToNext()) check(rows.getString(0) in gaps)
    }
    val prefs = context.getSharedPreferences("rhythm_preferences", 0)
    for (name in listOf("saved_queue", "saved_original_queue", "favorite_songs")) {
        val json = prefs.getString(name, null) ?: continue
        strictObject("""{"ids":$json}""")["ids"].asJsonArray.forEach { id ->
            sql.query("SELECT 1 FROM songs WHERE id=?", arrayOf(id.asString)).use { check(it.moveToFirst()) }
        }
    }
}
