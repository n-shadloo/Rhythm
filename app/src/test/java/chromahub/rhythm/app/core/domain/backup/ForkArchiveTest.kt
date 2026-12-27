package chromahub.rhythm.app.core.domain.backup

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class ForkArchiveTest {
    @get:Rule val temp = TemporaryFolder()
    private val phrase = "fixture-only"
    private fun empty(writer: ForkArchive.Writer): JsonObject {
        for (table in SnapshotStores.current.keys) writer.entry("room/$table", 0) { 0 }
        for (store in SnapshotStores.preferences) writer.entry("prefs/$store", 1) { 0 }
        return JsonObject().apply {
            addProperty("sourceId", "00000000-0000-0000-0000-000000000001")
            addProperty("version", 1)
            addProperty("roomVersion", 10)
            addProperty("schema", SnapshotStores.schemas.getValue(10))
            addProperty("cutoffMs", 1)
            addProperty("zone", "UTC")
            add("absent", JsonArray().apply { SnapshotStores.optional.forEach { add(it) } })
            add("gaps", JsonArray())
            add("excluded", JsonArray())
        }
    }

    @Test fun wrongPasswordTamperingAndTruncationReleaseNoEvidence() = runBlocking {
        val good = ForkArchive.publish(temp.root, phrase, ::empty)
        val original = good.file.readBytes()
        assertTrue(runCatching { ForkArchive.inspect(good.file, "incorrect") }.isFailure)
        val broken = temp.newFile()
        val corrupt = original.clone().apply { this[size / 2] = (this[size / 2].toInt() xor 1).toByte() }
        for (data in listOf(corrupt, original.copyOf(original.size - 1), original + 0, original.copyOf(50))) {
            broken.writeBytes(data)
            var seen = false
            assertTrue(runCatching { ForkArchive.replay(broken, phrase) { _, _ -> seen = true } }.isFailure)
            assertTrue(!seen)
        }
        assertArrayEquals(original, good.file.readBytes())
    }

    @Test fun invalidLayoutsAndInterruptedWritesCannotDisplaceAGoodCopy() = runBlocking {
        val good = ForkArchive.publish(temp.root, phrase, ::empty)
        val original = good.file.readBytes()
        val failures: List<(ForkArchive.Writer) -> JsonObject> = listOf(
            { empty(it).apply { addProperty("version", 2) } },
            { empty(it).apply { addProperty("roomVersion", 11) } },
            { JsonObject() },
            { it.entry("files/../bad", 0) { 0 }; empty(it) },
            { it.entry("room/songs", 0) { 0 }; empty(it) },
            { it.entry("room/songs", 0) { sink -> sink.write(ByteArray(70000)); throw IOException("ENOSPC") }; empty(it) },
            { empty(it); throw CancellationException("interrupted") }
        )
        for (capture in failures) {
            assertTrue(runCatching { ForkArchive.publish(temp.root, phrase, capture) }.isFailure)
            assertEquals(listOf(good.file), temp.root.listFiles()!!.toList())
            assertArrayEquals(original, good.file.readBytes())
        }
    }

    @Test fun boundedFramesPropagateDiskFullAndRejectFalseCounts() {
        val sink = object : OutputStream() {
            var remaining = 100000
            override fun write(value: Int) {
                if (--remaining < 0) throw IOException("ENOSPC")
            }
        }
        val writer = ForkArchive.Writer(sink, phrase)
        val error = assertThrows(IOException::class.java) {
            writer.entry("files/lyrics/track", 1) { it.write(ByteArray(150000)); 1 }
        }
        assertEquals("ENOSPC", error.message)
        val bytes = ByteArrayOutputStream()
        val wrong = ForkArchive.Writer(bytes, phrase)
        wrong.entry("room/songs", 1) { it.write("{}\n".toByteArray()); 2 }
        wrong.finish(JsonObject())
        val file = temp.newFile()
        file.writeBytes(bytes.toByteArray())
        assertThrows(IllegalArgumentException::class.java) { ForkArchive.inspect(file, phrase) }
    }
}
