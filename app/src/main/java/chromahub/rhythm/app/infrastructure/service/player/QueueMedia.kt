package chromahub.rhythm.app.infrastructure.service.player

import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.toSong
import chromahub.rhythm.app.shared.data.model.Song
import java.util.UUID

internal const val RESTORE_QUEUE = "rhythm.restoreQueue"
internal const val OCCURRENCE = "rhythm.occurrence"
internal const val SOURCE = "rhythm.queueSource"
internal const val ORIGINAL_INDEX = "rhythm.originalIndex"
internal const val EPHEMERAL = "rhythm.ephemeral"
internal const val LOCAL = "rhythm.local"
internal const val ASSET_KEY = "rhythm.recording/"

internal val MediaItem.occurrence: String?
    get() = mediaMetadata.extras?.getString(OCCURRENCE)

internal fun Song.isCatalogItem() =
    !id.startsWith("external_") && uri.scheme !in setOf("http", "https", "streaming")

/** Resolve from the current projection at admission. The audio data source verifies bytes on open. */
internal suspend fun RhythmDatabase.resolveQueue(items: List<MediaItem>): List<MediaItem> {
    fun MediaItem.local(): Boolean {
        val uri = localConfiguration?.uri
        if (uri?.scheme in setOf("http", "https", "streaming")) return false
        return uri?.scheme == "file" || uri?.authority == android.provider.MediaStore.AUTHORITY ||
            mediaMetadata.extras?.getBoolean(LOCAL) == true || mediaId.startsWith("local_")
    }
    val local = items.filter { it.local() }
    val byId = if (local.isEmpty()) emptyMap() else recordingDao().playable(local.map { it.mediaId }.distinct())
        .associateBy { it.song.id }
    return items.map { item ->
        if (!item.local()) {
            if (item.occurrence != null) return@map item
            val extras = Bundle(item.mediaMetadata.extras ?: Bundle()).apply {
                putString(OCCURRENCE, UUID.randomUUID().toString())
            }
            return@map item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setExtras(extras).build()).build()
        }
        val binding = checkNotNull(byId[item.mediaId]) { "Unavailable recording" }
        val song = binding.song.toSong()
        val extras = item.mediaMetadata.extras
        song.queueItem(item.occurrence ?: UUID.randomUUID().toString(), extras?.getString(SOURCE),
            extras?.getInt(ORIGINAL_INDEX, -1) ?: -1, extras?.getBoolean(EPHEMERAL) == true, binding.version)
    }
}

internal fun Song.queueItem(
    token: String = UUID.randomUUID().toString(),
    source: String? = null,
    original: Int = -1,
    ephemeral: Boolean = false,
    version: Long? = null
): MediaItem {
    val extension = this.path?.substringAfterLast('.', "")?.lowercase() ?: ""
    val mimeType = when (extension) {
        "opus", "opa" -> "audio/ogg"
        "ogg", "oga" -> "audio/ogg"
        "mkv", "mka" -> "audio/x-matroska"
        "mp3" -> "audio/mpeg"
        "m4a", "m4b", "mp4" -> "audio/mp4"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "aac", "adts" -> "audio/aac"
        "ac3" -> "audio/ac3"
        "eac", "eac3" -> "audio/eac3"
        "ac4" -> "audio/ac4"
        "mhm", "mhm1" -> "audio/mhm1"
        "mid", "midi" -> "audio/midi"
        "ape" -> "audio/x-ape"
        "wv" -> "audio/x-wavpack"
        "tta" -> "audio/x-tta"
        "tak" -> "audio/x-tak"
        "aiff", "aif" -> "audio/aiff"
        "dsf", "dff", "dsd" -> "audio/dsd"
        else -> null
    }
    return MediaItem.Builder()
        .setMediaId(this.id)
        .setUri(this.uri)
        .setCustomCacheKey(version?.let { "$ASSET_KEY$it/$id" })
        .apply {
            if (mimeType != null) {
                setMimeType(mimeType)
            }
        }
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setExtras(Bundle().apply {
                    putString(OCCURRENCE, token)
                    putBoolean(LOCAL, isCatalogItem())
                    putString(SOURCE, source)
                    putInt(ORIGINAL_INDEX, original)
                    putBoolean(EPHEMERAL, ephemeral)
                })
                .setTitle(this.title)
                .setArtist(this.artist)
                .setAlbumTitle(this.album)
                .setAlbumArtist(this.albumArtist)
                .setGenre(this.genre)
                .setReleaseYear(this.year.takeIf { it > 0 })
                .setDiscNumber(if (this.trackNumber >= 1000) this.trackNumber / 1000 else this.discNumber)
                .setTrackNumber((this.trackNumber % 1000).takeIf { it > 0 })
                .setDurationMs(this.duration)
                .setArtworkUri(this.artworkUri)
                .build()
        )
        .build()
}

internal fun Player.shuffleIndices(): IntArray? {
    if (!shuffleModeEnabled || mediaItemCount <= 0) return null
    val count = mediaItemCount
    val shuffledIndices = IntArray(count)
    val timeline = currentTimeline
    var idx = 0
    var windowIndex = timeline.getFirstWindowIndex(true)
    val visited = BooleanArray(count)
    while (windowIndex != C.INDEX_UNSET && windowIndex in visited.indices && !visited[windowIndex] && idx < count) {
        shuffledIndices[idx++] = windowIndex
        visited[windowIndex] = true
        windowIndex = timeline.getNextWindowIndex(windowIndex, Player.REPEAT_MODE_OFF, true)
    }
    return if (idx == count) shuffledIndices else null
}
