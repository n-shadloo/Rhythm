package chromahub.rhythm.app.util

import chromahub.rhythm.app.shared.data.model.Playlist
import java.nio.ByteBuffer
import java.nio.charset.Charset

/** Only rewrite entries whose previous identity and source location were captured together. */
internal class M3uDocument(bytes: ByteArray) {
    private val charset: Charset = when {
        bytes.take(2) == listOf((-1).toByte(), (-2).toByte()) -> Charsets.UTF_16LE
        bytes.take(2) == listOf((-2).toByte(), (-1).toByte()) -> Charsets.UTF_16BE
        else -> Charsets.UTF_8
    }
    private val decoded = charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    private val bom = decoded.takeWhile { it == '\uFEFF' }
    val text = decoded.drop(bom.length)
    private val separator = Regex("\\r\\n|\\r|\\n")
    private val newline = separator.find(text)?.value ?: "\n"

    init {
        require('\u0000' !in text && decoded.toByteArray(charset).contentEquals(bytes))
    }

    fun render(previous: List<String>, paths: List<String>, playlist: Playlist): ByteArray {
        require(previous.size == paths.size && previous.distinct().size == previous.size)
        val entries = mutableMapOf<String, Pair<String, String>>()
        val comments = mutableMapOf<Int, StringBuilder>()
        var info = ""
        var start = 0
        fun line(raw: String, end: String) {
            val value = raw.trim()
            when {
                value.startsWith("#EXTINF:", true) -> {
                    require(info.isEmpty())
                    info = raw + end
                }
                value.isEmpty() || value.startsWith('#') ->
                    comments.getOrPut(entries.size) { StringBuilder() }.append(raw).append(end)
                else -> {
                    entries[previous[entries.size]] = info to raw
                    info = ""
                }
            }
        }
        for (match in separator.findAll(text)) {
            line(text.substring(start, match.range.first), match.value)
            start = match.range.last + 1
        }
        if (start < text.length) line(text.substring(start), "")
        require(info.isEmpty() && entries.size == previous.size)
        val original = previous.zip(paths).toMap()
        val result = buildString {
            append(bom)
            if (text.isEmpty()) append("#EXTM3U").append(newline)
            playlist.songs.forEachIndexed { index, song ->
                comments.remove(index)?.let { append(it) }
                if (length > bom.length && last() !in "\r\n") append(newline)
                val location = PlaylistSerializer.location(song)
                val old = entries[song.id]
                if (old != null) append(old.first)
                else append(PlaylistSerializer.info(song)).append(newline)
                append(if (old != null && original[song.id] == location) old.second else location)
                append(newline)
            }
            comments.values.forEach { append(it) }
        }
        return result.toByteArray(charset).also { require(String(it, charset) == result) }
    }
}
