package chromahub.rhythm.app.network

import androidx.annotation.Keep
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import kotlin.math.abs

@Keep
internal enum class Field { TITLE, ARTIST, ALBUM, ALBUM_ARTIST, DATE, GENRE, DISC, TRACK, FRONT }

@Keep
internal data class FieldOffer(
    val field: Field, val current: String?, val proposed: String, val source: String,
    val evidence: List<String>, val conflicts: List<String>, val alternatives: List<String>,
    val preserve: Boolean
) {
    // Ordinal evidence balance, never a probability or an authorization to apply.
    val score get() = evidence.size - conflicts.size
}

internal fun SongEntity.fields() = mapOf(
    Field.TITLE to title, Field.ARTIST to artist, Field.ALBUM to album, Field.ALBUM_ARTIST to albumArtist,
    Field.DATE to year.takeIf { it > 0 }?.toString(), Field.GENRE to genre,
    Field.DISC to (if (trackNumber >= 1000) trackNumber / 1000 else discNumber).takeIf { it > 0 }?.toString(),
    Field.TRACK to (trackNumber % 1000).takeIf { it > 0 }?.toString(), Field.FRONT to artworkUri
)

private fun List<Credit>.display() = joinToString("; ") { it.name.replace("/", "\\/").replace(";", "\\;") }
    .takeIf { it.isNotBlank() }

private fun Edition.values() = mapOf(
    Field.TITLE to title, Field.ARTIST to artists.display(), Field.ALBUM to album,
    Field.ALBUM_ARTIST to albumArtists.display(), Field.DATE to date,
    Field.GENRE to genres.joinToString("; ").ifBlank { null }, Field.DISC to disc.toString(),
    Field.TRACK to position.toString()
)

internal fun List<Credit>.matches(local: String?): Boolean {
    val parts = local.orEmpty().split(';').flatMap(RecordingComparison::credits)
    return isNotEmpty() && size == parts.size && indices.all { i ->
        val credit = get(i)
        (credit.aliases + credit.name).any { RecordingComparison.same(parts[i], it) }
    }
}

internal fun Edition.compare(song: SongEntity, candidates: List<Edition>, front: String? = null): List<FieldOffer> {
    val local = song.fields()
    val others = candidates.filterNot { it.track == track }
    val titleMatch = (aliases + title).any { RecordingComparison.same(song.title, it) }
    val artistMatch = artists.matches(song.artist)
    val albumMatch = RecordingComparison.same(song.album, album)
    val albumArtistMatch = albumArtists.matches(song.albumArtist)
    val durationMatch = duration?.takeIf { song.duration > 0 }?.let { abs(song.duration - it) <= 2000 }
    val trackMatch = local[Field.TRACK] == position.toString()
    val discMatch = local[Field.DISC] == disc.toString()
    val linked = sources.any { it.startsWith("AcoustID ") }
    return (values() + (Field.FRONT to front)).mapNotNull { (field, value) ->
        if (value.isNullOrBlank()) return@mapNotNull null
        val current = local[field]
        val releaseField = field in setOf(Field.ALBUM, Field.ALBUM_ARTIST, Field.DATE, Field.DISC, Field.TRACK, Field.FRONT)
        val same = when (field) {
            Field.TITLE -> titleMatch
            Field.ARTIST -> artistMatch
            Field.ALBUM -> albumMatch
            Field.ALBUM_ARTIST -> albumArtistMatch
            Field.DATE -> current == value.take(4)
            else -> RecordingComparison.same(current, value)
        }
        val alternatives = others.mapNotNull { if (field == Field.FRONT) it.release else it.values()[field] }
            .filterNot { it == value || field == Field.FRONT && it == release }.distinct()
        val evidence = buildList {
            if (linked) add("AcoustID recording lead")
            if ("Recording tag" in sources) add("Recording ID")
            if (durationMatch == true) add("Duration within 2 s")
            if (titleMatch) add("Title or alias")
            if (artistMatch) add("Ordered credits or aliases")
            if (releaseField) {
                if ("Release tag" in sources) add("Release ID")
                if ("Track tag" in sources) add("Track ID")
                if (albumMatch) add("Album")
                if (albumArtistMatch) add("Release credits")
                if (trackMatch && discMatch) add("Track layout")
                if (date != null && song.year >= 1900 && date.take(4) == song.year.toString()) add("Year")
            }
            if (field == Field.FRONT) add("Confirmed release front")
            if (field == Field.GENRE) add("Community genre votes")
        }
        val conflicts = buildList {
            if (durationMatch == false) add("Duration differs")
            if (!titleMatch && song.title.isNotBlank()) add("Title or version differs")
            if (!artistMatch && song.artist.isNotBlank()) add("Performer differs")
            if (releaseField && !albumMatch && song.album.isNotBlank()) add("Album differs")
            if (releaseField && !discMatch && local[Field.DISC] != null) add("Disc differs")
            if (releaseField && !trackMatch && local[Field.TRACK] != null) add("Track differs")
            if (field == Field.DATE && song.year in 1..1899) add("Local calendar unknown")
            if (!same && !current.isNullOrBlank() && field in setOf(Field.DATE, Field.ALBUM_ARTIST, Field.GENRE))
                add("Local value differs")
            if (others.any { it.recording != recording }) add("Competing recording")
            if (alternatives.isNotEmpty()) add("Conflicting candidates")
        }
        val source = when (field) {
            Field.GENRE -> "MusicBrainz recording $recording"
            Field.FRONT -> "Cover Art Archive $release"
            Field.ALBUM, Field.ALBUM_ARTIST, Field.DATE -> "MusicBrainz release $release"
            else -> "MusicBrainz track $track"
        }
        val preserve = same && field in setOf(Field.TITLE, Field.ARTIST, Field.ALBUM_ARTIST)
        val proposed = if (field == Field.ALBUM && same) song.album else value
        FieldOffer(field, current, proposed, source, evidence, conflicts, alternatives, preserve)
    }
}
