package chromahub.rhythm.app.core.domain.backup

import com.google.gson.JsonObject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Rhythm Personal v1. Each frame authenticates its position and type. The final
 * encrypted manifest is mandatory. No ZIP extraction or whole-file GCM buffer.
 */
object ForkArchive {
    private val magic = "RHYTHM_PERSONAL_1\n".toByteArray()
    private const val BEGIN = 1
    private const val DATA = 2
    private const val END = 3
    private const val MANIFEST = 4
    private const val CHUNK = 64 * 1024
    private const val MAX_BYTES = 32L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 100_000

    data class Entry(val count: Long, val bytes: Long, val highWater: Long, val sha256: String)
    data class Report(val manifest: JsonObject, val entries: Map<String, Entry>)
    data class Published(val file: File, val report: Report)

    private class Frames(private val key: SecretKeySpec) {
        private var sequence = 0L

        fun crypt(mode: Int, type: Int, bytes: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = ByteBuffer.allocate(12).putInt(0).putLong(sequence++).array()
            cipher.init(mode, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(magic)
            cipher.updateAAD(byteArrayOf(type.toByte()))
            return cipher.doFinal(bytes)
        }
    }

    private fun validateName(name: String) {
        require(name.length <= 1024 && name.split('/').all(::safeSegment))
        require(name.substringBefore('/') in setOf("room", "prefs", "files", "cache", "recorder"))
    }

    internal class Writer(output: OutputStream, passphrase: String) {
        private val out = DataOutputStream(output)
        private val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        private val frames = Frames(BackupCrypto.snapshotKey(passphrase, salt))
        private val entries = linkedMapOf<String, Entry>()
        private var total = 0L

        init {
            out.write(magic)
            out.write(salt)
        }

        private fun frame(type: Int, bytes: ByteArray) {
            require(bytes.size <= CHUNK)
            val encrypted = frames.crypt(Cipher.ENCRYPT_MODE, type, bytes)
            out.writeByte(type)
            out.writeInt(encrypted.size)
            out.write(encrypted)
        }

        /** Write one store. Structured stores contain one compact JSON record per line. */
        fun entry(name: String, highWater: Long, write: (OutputStream) -> Long): Entry {
            validateName(name)
            require(name !in entries && entries.size < MAX_ENTRIES)
            frame(BEGIN, name.toByteArray())
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            val sink = object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()))
                override fun write(b: ByteArray, off: Int, len: Int) {
                    var start = off
                    while (start < off + len) {
                        val end = minOf(start + CHUNK, off + len)
                        val chunk = b.copyOfRange(start, end)
                        total += chunk.size
                        require(total <= MAX_BYTES)
                        size += chunk.size
                        digest.update(chunk)
                        frame(DATA, chunk)
                        start = end
                    }
                }
            }.buffered(CHUNK)
            val count = write(sink)
            sink.flush()
            val hash = digest.digest()
            frame(END, ByteBuffer.allocate(48).putLong(count).putLong(highWater).put(hash).array())
            return Entry(count, size, highWater, hash.hex()).also { entries[name] = it }
        }

        fun finish(manifest: JsonObject): Report {
            frame(MANIFEST, manifest.toString().toByteArray())
            out.flush()
            return Report(manifest, entries.toMap())
        }
    }

    fun isSnapshot(input: BufferedInputStream): Boolean {
        input.mark(magic.size)
        return try {
            magic.all { input.read() == it.toInt() }
        } finally {
            input.reset()
        }
    }

    fun inspect(file: File, passphrase: String) = inspect(file.inputStream(), passphrase)

    fun inspect(input: InputStream, passphrase: String): Report = read(input, passphrase) { _, _ -> }

    /** Only feed an inert staging area. Discard it unless both passes succeed. */
    internal fun replay(file: File, passphrase: String, accept: (String, ByteArray) -> Unit): Report {
        val verified = inspect(file, passphrase)
        return read(file.inputStream(), passphrase, accept).also { require(it == verified) }
    }

    private fun read(source: InputStream, passphrase: String, accept: (String, ByteArray) -> Unit): Report {
        DataInputStream(source.buffered()).use { input ->
            require(ByteArray(magic.size).also(input::readFully).contentEquals(magic))
            val salt = ByteArray(16).also(input::readFully)
            val frames = Frames(BackupCrypto.snapshotKey(passphrase, salt))
            val entries = linkedMapOf<String, Entry>()
            var name: String? = null
            var size = 0L
            var lines = 0L
            var lineBytes = 0
            var total = 0L
            val digest = MessageDigest.getInstance("SHA-256")
            while (true) {
                val type = input.readUnsignedByte()
                val length = input.readInt()
                require(length in 17..CHUNK + 16)
                val data = frames.crypt(Cipher.DECRYPT_MODE, type, ByteArray(length).also(input::readFully))
                when (type) {
                    BEGIN -> {
                        require(name == null && entries.size < MAX_ENTRIES)
                        name = data.decodeToString(throwOnInvalidSequence = true)
                        validateName(name)
                        require(name !in entries)
                        size = 0
                        lines = 0
                        lineBytes = 0
                    }
                    DATA -> {
                        total += data.size
                        require(total <= MAX_BYTES)
                        size += data.size
                        digest.update(data)
                        val store = requireNotNull(name)
                        if (store.startsWith("room/") || store.startsWith("prefs/")) {
                            for (byte in data) {
                                if (byte == 10.toByte()) {
                                    require(lineBytes > 0)
                                    lines++
                                    lineBytes = 0
                                } else require(++lineBytes <= 16 * 1024 * 1024)
                            }
                        }
                        accept(store, data)
                    }
                    END -> {
                        require(name != null && data.size == 48)
                        val fields = ByteBuffer.wrap(data)
                        val count = fields.long
                        val mark = fields.long
                        val hash = digest.digest()
                        require(hash.contentEquals(data.copyOfRange(16, 48)))
                        when {
                            name.startsWith("room/") || name.startsWith("prefs/") -> require(count == lines && lineBytes == 0)
                            name.startsWith("${SnapshotStores.EVIDENCE}/") -> {
                                require(name == "${SnapshotStores.EVIDENCE}/${hash.hex()}.json" && count >= -1)
                            }
                            name in SnapshotStores.history -> require(count >= -1)
                            else -> require(count == 1L)
                        }
                        if (size == 0L) accept(name, byteArrayOf())
                        entries[name] = Entry(count, size, mark, hash.hex())
                        name = null
                    }
                    MANIFEST -> {
                        require(name == null && input.read() == -1)
                        val manifest = strictObject(data.decodeToString(throwOnInvalidSequence = true))
                        SnapshotStores.validate(manifest, entries.keys)
                        return Report(manifest, entries)
                    }
                    else -> error("Unsupported snapshot frame")
                }
            }
        }
    }

    // Publish immutable generations. Never select the old archive as a write destination.
    internal suspend fun publish(
        directory: File,
        passphrase: String,
        capture: suspend (Writer) -> JsonObject
    ): Published {
        val id = UUID.randomUUID().toString()
        val target = File(directory, "$id.rhythm-personal")
        val part = File.createTempFile("snapshot-", ".part", directory)
        try {
            val expected = part.outputStream().use { output ->
                val writer = Writer(output.buffered(), passphrase)
                val manifest = capture(writer)
                manifest.addProperty("backupId", id)
                writer.finish(manifest).also { output.fd.sync() }
            }
            require(inspect(part, passphrase) == expected)
            currentCoroutineContext().ensureActive()
            Files.move(part.toPath(), target.toPath())
            return Published(target, expected)
        } finally {
            part.delete()
        }
    }
}
