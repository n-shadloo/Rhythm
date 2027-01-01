/*
 * SPDX-FileCopyrightText: 2025-2027 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.database.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.core.net.toUri

@Entity(tableName = "artists")
data class ArtistEntity(
    @PrimaryKey val id: String,
    val name: String,
    val artworkUri: String?,
    val numberOfAlbums: Int,
    val numberOfTracks: Int,
    val groupByAlbumArtist: Boolean
)

fun ArtistEntity.toArtist(): chromahub.rhythm.app.shared.data.model.Artist {
    return chromahub.rhythm.app.shared.data.model.Artist(
        id = id,
        name = name,
        artworkUri = artworkUri?.let { (it).toUri() },
        numberOfAlbums = numberOfAlbums,
        numberOfTracks = numberOfTracks
    )
}

/** Preserve existing tile keys unless two distinct indexed credits would overwrite each other. */
internal fun artistTileIds(names: Collection<String>, album: Boolean): Map<String, String> {
    val prefix = if (album) "album_artist_" else "track_artist_"
    val counts = names.groupingBy { it.hashCode() }.eachCount()
    return names.associateWith { name ->
        val hash = name.hashCode()
        prefix + hash + if (counts[hash] == 1) "" else "/$name"
    }
}
