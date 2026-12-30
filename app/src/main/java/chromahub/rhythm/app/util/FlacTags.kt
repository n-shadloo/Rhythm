package chromahub.rhythm.app.util

import chromahub.rhythm.app.core.domain.backup.hex
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Only a single Vorbis comment followed immediately by zero padding is editable.
 * The two blocks occupy exactly the same extent before and after the patch. */
internal class FlacTags private constructor(
    val offset: Long, val extent: Int, val audio: Long, val payload: String,
    private val vendor: ByteArray, private val comments: List<String>, private val last: Boolean
) {
    private fun key(comment: String) = comment.substringBefore('=').uppercase()

    fun values(name: String) = comments.filter { key(it) == name }.map { it.substringAfter('=') }

    fun patch(fields: Map<String, String>): ByteArray {
        require(fields.isNotEmpty() && fields.keys.all { it == "TITLE" || it == "ALBUM" })
        val updated = comments.toMutableList()
        for ((name, value) in fields) {
            require(value.isNotBlank() && value.length <= 4096 && '\u0000' !in value &&
                value.toByteArray().decodeToString() == value)
            require(values(name).size <= 1)
            val index = updated.indexOfFirst { key(it) == name }
            if (index < 0) updated.add("$name=$value") else updated[index] = "$name=$value"
        }
        val block = ByteArrayOutputStream()
        fun number(value: Int) = repeat(4) { block.write(value ushr (8 * it)) }
        fun string(bytes: ByteArray) {
            number(bytes.size)
            block.write(bytes)
        }
        string(vendor)
        number(updated.size)
        updated.forEach { string(it.toByteArray()) }
        val padding = extent - 8 - block.size()
        require(padding >= 0)
        return ByteBuffer.allocate(extent).putInt((4 shl 24) or block.size())
            .put(block.toByteArray()).putInt(((if (last) 129 else 1) shl 24) or padding).array()
    }

    fun verify(after: FlacTags, fields: Map<String, String>) {
        check(after.audio == audio && after.payload == payload && after.offset == offset && after.extent == extent)
        check(after.vendor.contentEquals(vendor) && after.last == last)
        check(after.comments.filterNot { key(it) in fields } == comments.filterNot { key(it) in fields })
        check(fields.all { (key, value) -> after.values(key) == listOf(value) })
    }

    companion object {
        fun read(file: File): FlacTags = RandomAccessFile(file, "r").use { input ->
            check(input.readInt() == 0x664c6143 && input.readInt() == 34)
            val stream = ByteArray(34).also(input::readFully)
            val samples = ByteBuffer.wrap(stream).getLong(10)
            check(samples ushr 44 > 0 && samples and 0xfffffffffL > 0)
            var offset = 0L
            var extent = 0
            var lastPadding = false
            var vendor = byteArrayOf()
            val comments = mutableListOf<String>()
            var blocks = 0
            do {
                check(++blocks <= 1024)
                val head = input.readInt()
                val size = head and 0xffffff
                val type = head ushr 24 and 127
                check(type in 1..6 && input.filePointer + size < file.length())
                when {
                    type == 4 -> {
                        check(offset == 0L && size <= 1024 * 1024 && head >= 0)
                        offset = input.filePointer - 4
                        val data = ByteBuffer.wrap(ByteArray(size).also(input::readFully)).order(ByteOrder.LITTLE_ENDIAN)
                        fun string(): ByteArray {
                            val length = data.int
                            require(length in 0..data.remaining())
                            return ByteArray(length).also { data.get(it) }
                        }
                        vendor = string()
                        val count = data.int
                        require(count in 0..8192)
                        repeat(count) {
                            val entry = string().decodeToString(throwOnInvalidSequence = true)
                            require(entry.indexOf('=') > 0 && '\u0000' !in entry &&
                                entry.substringBefore('=').all { it.code in 32..125 })
                            comments.add(entry)
                        }
                        check(!data.hasRemaining())
                    }
                    offset != 0L && extent == 0 -> {
                        check(type == 1 && size <= 1024 * 1024)
                        check(ByteArray(size).also(input::readFully).all { it == 0.toByte() })
                        extent = (input.filePointer - offset).toInt()
                        lastPadding = head < 0
                    }
                    else -> input.seek(input.filePointer + size)
                }
            } while (head >= 0)
            val audio = input.filePointer
            check(extent > 0 && file.length() - audio >= 16 && input.readUnsignedShort() and 0xfffe == 0xfff8)
            input.seek(audio)
            val hash = MessageDigest.getInstance("SHA-256")
            val bytes = ByteArray(65536)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                hash.update(bytes, 0, n)
            }
            FlacTags(offset, extent, audio, hash.digest().hex(), vendor, comments, lastPadding)
        }
    }
}
