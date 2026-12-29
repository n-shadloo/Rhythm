package chromahub.rhythm.app.core.domain.scan

import android.system.Os
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.network.TagIds
import chromahub.rhythm.app.network.mbid
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import java.io.File

/** The tag reader needs a regular file. Never substitute a path for a different verified descriptor. */
internal fun AssetBinding.tagIds(): TagIds {
    val file = asset.path?.let(::File) ?: return TagIds()
    fun matches(): Boolean {
        val stat = Os.stat(file.path)
        return file.isFile && file.canonicalFile == file && asset.size == stat.st_size &&
            asset.fileKey == "${stat.st_dev}:${stat.st_ino}"
    }
    return runCatching {
        if (!matches()) return TagIds()
        val tag = AudioFileIO.read(file).tag ?: return TagIds()
        fun read(key: FieldKey) = tag.getFirst(key)?.trim()?.lowercase()?.takeIf(mbid::matches)
        val ids = TagIds(read(FieldKey.MUSICBRAINZ_TRACK_ID), read(FieldKey.MUSICBRAINZ_RELEASEID),
            read(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID))
        if (matches()) ids else TagIds()
    }.getOrDefault(TagIds())
}
