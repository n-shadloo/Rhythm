package chromahub.rhythm.app.infrastructure.service.player

import androidx.annotation.Keep
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.SongArtistEntity
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.features.local.data.repository.LibraryQueryDelegate
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.model.MediaScanMode
import chromahub.rhythm.app.util.StoragePathUtils
import chromahub.rhythm.app.util.ArtistSeparator
import chromahub.rhythm.app.util.GenreUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Keep
internal data class QueueFilters(
    val artists: Set<String> = emptySet(),
    val albumArtists: Boolean = false,
    val albums: List<Release> = emptyList(),
    val genres: Set<String> = emptySet(),
    val favorites: Boolean = false
) {
    val empty get() = artists.isEmpty() && albums.isEmpty() && genres.isEmpty() && !favorites

    fun validate() {
        require(!empty && albums.distinct().size == albums.size)
        require((artists + genres).none { it.isBlank() })
        require(albums.all { it.group.isNotBlank() && it.title.isNotBlank() })
    }
}

@Keep
internal data class Release(
    val group: String, val title: String, val artist: String, val year: Int, val edition: String,
    val unresolved: String? = null
) {
    companion object {
        fun of(song: Song): Release {
            val artist = song.albumArtist?.trim()?.takeUnless { it.isBlank() || it.equals("<unknown>", true) }
                ?: LibraryQueryDelegate.extractPrimaryArtist(song.artist)
            val title = song.album.trim().ifBlank { "Unknown Album" }
            val edition = song.albumId.trim().takeUnless {
                it == "0" || it == "-1" || it.startsWith("hash_") || it.startsWith("album_")
            }.orEmpty()
            val group = LibraryQueryDelegate.getAlbumGroupingKey(song, groupByFolder = true)
            val uncertain = artist.equals("Unknown Artist", true) || title.equals("Unknown Album", true) ||
                (edition.isEmpty() && song.year <= 0 && !group.startsWith("folder_"))
            return Release(group, title.lowercase(),
                artist.lowercase(), song.year, edition, song.id.takeIf { uncertain })
        }
    }
}

private val Song.disc get() = if (trackNumber >= 1000) trackNumber / 1000 else discNumber.coerceAtLeast(1)
private val Song.track get() = if (trackNumber >= 1000) trackNumber % 1000 else trackNumber

internal data class QueueMatches(val songs: List<Song>, val unavailable: Int)

/** The two indexed relationship sets use (mode, credit name, recording ID), never the artist tile hash. */
internal class QueueCatalog(
    songs: List<Song>,
    rows: List<SongArtistEntity>,
    private val playable: Set<String>,
    private val favorites: Set<String>,
    private val movedFrom: Map<String, Set<Release>> = emptyMap(),
    includeFeatures: Boolean = true
) {
    private val songs = songs.distinctBy { it.id }
    // Expand explicit feature credits in indexed artist fields only. Preserve the literal row
    // for shortcuts, and respect custom delimiter choices and disabled splitting.
    private val indexed = if (!includeFeatures) rows else rows + rows.flatMap { row ->
        val parts = ArtistSeparator.splitArtistNames(row.artistName, listOf("feat.", "ft.", "featuring"))
        if (parts.size < 2) emptyList() else parts.map { row.copy(artistName = it) }
    }
    private val credits = indexed.groupBy({ it.groupByAlbumArtist to it.artistName.trim().lowercase() }, { it.songId })
    val names = indexed.groupBy({ it.groupByAlbumArtist }, { it.artistName.trim() })
        .mapValues { (_, values) -> values.associateBy { it.lowercase() } }
    private val tags = this.songs.associate { it.id to GenreUtils.splitGenres(it.genre) }
    val genres = tags.values.flatten().associateBy { it.lowercase() }
    // Duplicate numbered tracks within the same apparent release are conflicting edition evidence.
    private val releases = buildMap {
        for ((release, tracks) in this@QueueCatalog.songs.groupBy(Release::of)) {
            val numbered = tracks.filter { it.track > 0 }
            val conflict = numbered.distinctBy { it.disc to it.track }.size != numbered.size
            for (track in tracks) put(track.id, if (conflict) release.copy(unresolved = track.id) else release)
        }
    }
    val albums = this.songs.groupBy { releases.getValue(it.id) }

    fun match(filters: QueueFilters, localOrder: List<String> = emptyList()): QueueMatches {
        if (filters.empty) return QueueMatches(emptyList(), 0)
        val credited = filters.artists.flatMapTo(hashSetOf()) {
            credits[filters.albumArtists to it].orEmpty()
        }
        val ranks = filters.albums.withIndex().associate { it.value to it.index }
        fun rank(id: String): Int? {
            val release = releases.getValue(id)
            return ranks[release] ?: movedFrom[id]?.takeIf { release.unresolved == null }
                ?.mapNotNull { ranks[it] }?.singleOrNull()
        }
        val matches = songs.filter { song ->
            (filters.artists.isEmpty() || song.id in credited) &&
                (ranks.isEmpty() || rank(song.id) != null) &&
                (!filters.favorites || song.id in favorites) &&
                (filters.genres.isEmpty() || tags.getValue(song.id).any { it.lowercase() in filters.genres })
        }
        val available = matches.filter { it.id in playable }
        val ordered = when {
            ranks.isNotEmpty() -> available.sortedWith(compareBy<Song> { rank(it.id) }
                .thenBy { it.disc }.thenBy { it.track.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }
                .thenBy { it.id })
            localOrder.isNotEmpty() -> {
                val order = localOrder.withIndex().associate { it.value to it.index }
                available.sortedBy { order[it.id] ?: Int.MAX_VALUE }
            }
            else -> available
        }
        return QueueMatches(ordered, matches.size - available.size)
    }
}

internal val queueTables = arrayOf("personal_bindings", "personal_recordings", "song_artists", "personal_favorites")

internal suspend fun RhythmDatabase.queueCatalog(settings: AppSettings): QueueCatalog = withContext(Dispatchers.IO) {
    withTransaction {
        val records = recordingDao().recordings().filter { it.status !in setOf("deleted", "merged", "superseded") }
        val songs = records.map { it.song.toSong() }.filter { it.isCatalogItem() }
        val whitelist = settings.mediaScanMode.value == MediaScanMode.WHITELIST
        val keys = (if (whitelist) settings.whitelistedSongs else settings.blacklistedSongs).value.toSet()
        val folders = (if (whitelist) settings.whitelistedFolders else settings.blacklistedFolders).value
        val active = recordingDao().playable(songs.map { it.id }).filter {
            (it.song.id in keys || StoragePathUtils.isPathInFolders(it.song.path, folders)) == whitelist
        }.mapTo(hashSetOf()) { it.song.id }
        val rows = listOf(false, true).flatMap { album ->
            val indexed = songArtistDao().getAllSongArtists(album)
            // Offline recordings no longer have a songs row and cannot have FK-backed credits.
            indexed + songs.filterNot { it.id in active }.flatMap { song ->
                val raw = song.albumArtist?.takeIf { album && it.isNotBlank() && it != "<unknown>" } ?: song.artist
                ArtistSeparator.splitArtistNames(raw, settings.artistSeparatorDelimiters.value,
                    settings.artistSeparatorEnabled.value).map { SongArtistEntity(song.id, it, album) }
            }
        }
        // A previous folder is evidence only for the same protected recording, never its new neighbours.
        val byId = songs.associateBy { it.id }
        val prior = recordingDao().history().filter { it.recordingId in byId && it.active != true }
            .groupBy { it.recordingId }.mapValues { (id, bindings) ->
                bindings.mapTo(hashSetOf()) { Release.of(byId.getValue(id).copy(path = it.asset.path)) }
            }
        QueueCatalog(songs, rows, active, savedStateDao().favorites().toSet(), prior,
            settings.artistSeparatorEnabled.value &&
                settings.artistSeparatorDelimiters.value == ArtistSeparator.DEFAULT_DELIMITERS)
    }
}

internal suspend fun QueueMatches.readable(assets: CurrentAsset): QueueMatches {
    val current = songs.filter { assets.readable(it) }
    return QueueMatches(current, unavailable + songs.size - current.size)
}

// Controller and service share the app process. Send only a one-shot handle over Media3,
// so large selections and the confirmed recording order never have to fit in a Binder parcel.
internal object TemporaryQueue {
    const val COMMAND = "rhythm.temporaryQueue"
    val active = kotlinx.coroutines.flow.MutableStateFlow<QueueFilters?>(null)
    data class Request(
        val filters: QueueFilters?, val ids: List<String>, val shuffle: Boolean?,
        val expected: QueueFilters? = active.value, val key: String = java.util.UUID.randomUUID().toString()
    )
    var pending: Request? = null
}
