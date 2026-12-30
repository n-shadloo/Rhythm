package chromahub.rhythm.app.util

import chromahub.rhythm.app.core.domain.backup.sha256
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.DataOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SongMetadataWriteBackTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun containerSignatureAloneCannotAuthorizePublication() {
        for (magic in listOf("fLaC", "ID3", "OggS", "0000ftypM4A ", "bogus")) {
            val file = temp.newFile()
            file.writeBytes(magic.toByteArray() + ByteArray(64))
            assertFalse(runCatching { FlacTags.read(file) }.isSuccess)
        }
    }

    private fun fixture(vararg extra: String) = temp.newFile().apply {
        DataOutputStream(outputStream()).use { output ->
            output.writeInt(0x664c6143)
            output.writeInt(34)
            output.write(ByteArray(34) { 1 })
            val data = ByteBuffer.allocate(65536).order(ByteOrder.LITTLE_ENDIAN)
            val comments = listOf("Title=before", "ALBUM=keep", "ARTIST=الف", "artist=B", "REPLAYGAIN_TRACK_GAIN=-3",
                "LYRICS=[offset:315]", "MUSICBRAINZ_TRACKID=id", "PRIVATE=x=y") + extra
            data.putInt(0).putInt(comments.size)
            for (field in comments) {
                val bytes = field.toByteArray()
                data.putInt(bytes.size).put(bytes)
            }
            output.writeInt((4 shl 24) or data.position())
            output.write(data.array(), 0, data.position())
            output.writeInt((1 shl 24) or 128)
            output.write(ByteArray(128))
            output.writeInt((134 shl 24) or 512)
            output.write(ByteArray(512) { it.toByte() })
            output.writeShort(0xfff8)
            output.write(ByteArray(4096) { it.toByte() })
        }
    }

    @Test fun patchPreservesOffsetsMultivalueCreditsUnknownFieldsArtworkAndPayload() {
        val file = fixture()
        val before = file.readBytes()
        val tags = FlacTags.read(file)
        val change = mapOf("TITLE" to "نیم‌فاصله ۱۲۳")
        val patch = tags.patch(change)
        RandomAccessFile(file, "rw").use { it.seek(tags.offset); it.write(patch) }
        val result = FlacTags.read(file)
        tags.verify(result, change)
        assertEquals(listOf("الف", "B"), result.values("ARTIST"))
        val after = file.readBytes()
        assertEquals(before.size, after.size)
        for (i in before.indices) if (i !in tags.offset until tags.offset + tags.extent) assertEquals(before[i], after[i])
        after[after.lastIndex]++
        file.writeBytes(after)
        assertThrows(IllegalStateException::class.java) { tags.verify(FlacTags.read(file), change) }
    }

    @Test fun ambiguousFieldsUnknownSizeInsufficientPaddingAndDiskSpaceFailClosed() {
        val tags = FlacTags.read(fixture("TITLE=second"))
        for (field in listOf("TITLE" to "new", "ARTIST" to "new", "ALBUM" to "a".repeat(1024),
            "ALBUM" to "bad\u0000value")) assertThrows(IllegalArgumentException::class.java) { tags.patch(mapOf(field)) }
        for (size in listOf(-1L, 0L, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { requireCapacity(size, Long.MAX_VALUE) }
        }
        assertThrows(IllegalArgumentException::class.java) { requireCapacity(100000000, 300000000) }
    }

    @Test fun fullRescueAndRestorationBeyondOldLimit() {
        val original = fixture()
        RandomAccessFile(original, "rw").use { it.setLength(64L * 1024 * 1024 + 1) }
        val digest = original.sha256()
        val rescue = temp.newFile()
        val restored = temp.newFile()
        requireCapacity(original.length(), temp.root.usableSpace)
        copyVerified(original, rescue, digest)
        copyVerified(rescue, restored, digest)
        assertEquals(original.length(), restored.length())
        assertEquals(digest, restored.sha256())
        rescue.appendText("corrupt")
        assertThrows(IllegalStateException::class.java) { copyVerified(rescue, restored, digest) }
    }
}
