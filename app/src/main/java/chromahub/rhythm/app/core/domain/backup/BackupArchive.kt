/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.core.domain.backup

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Handles portable `.rhythm` ZIP backup containers (`manifest.json` + `backup.json` with
 * SHA-256 verification), bounded raw JSON and encrypted v1 envelopes.
 */
object BackupArchive {

    const val MANIFEST_ENTRY = "manifest.json"
    const val PAYLOAD_ENTRY = "backup.json"
    private const val ARCHIVE_VERSION = 1
    private const val ARCHIVE_FORMAT = "rhythm_backup_zip"

    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

    fun isZipArchive(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
    }

    fun writeArchive(payload: String, outputStream: OutputStream) {
        val payloadBytes = payload.toByteArray(StandardCharsets.UTF_8)
        val manifest = JSONObject().apply {
            put("archive_version", ARCHIVE_VERSION)
            put("format", ARCHIVE_FORMAT)
            put("created_at", System.currentTimeMillis())
            put("payload_entry", PAYLOAD_ENTRY)
            put("sha256", sha256Hex(payloadBytes))
            put("encrypted", BackupCrypto.isEncryptedEnvelope(payload))
        }
        val manifestBytes = manifest.toString(2).toByteArray(StandardCharsets.UTF_8)

        ZipOutputStream(outputStream).use { zip ->
            zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
            zip.write(manifestBytes)
            zip.closeEntry()

            zip.putNextEntry(ZipEntry(PAYLOAD_ENTRY))
            zip.write(payloadBytes)
            zip.closeEntry()
            zip.finish()
        }
    }

    fun createArchiveBytes(payload: String): ByteArray {
        val out = ByteArrayOutputStream()
        writeArchive(payload, out)
        return out.toByteArray()
    }

    internal const val MAX_INPUT = 16 * 1024 * 1024

    internal fun boundedBytes(input: InputStream, limit: Int = MAX_INPUT): ByteArray {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return bytes.toByteArray()
            require(n > 0 && n <= limit - bytes.size()) { "Backup exceeds inspection limit" }
            bytes.write(buffer, 0, n)
        }
    }

    fun readPayload(inputStream: InputStream): String = readPayload(boundedBytes(inputStream))

    fun readPayload(rawBytes: ByteArray): String = unpack(rawBytes).first

    internal fun unpack(rawBytes: ByteArray): Pair<String, String?> {
        require(rawBytes.size <= MAX_INPUT)
        if (!isZipArchive(rawBytes)) return rawBytes.decodeToString(throwOnInvalidSequence = true) to null

        // ZipInputStream alone accepts a missing or contradictory central directory.
        // The official writer emits two flat entries and no ZIP64, comments or split disks.
        val bytes = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
        fun short(at: Int) = bytes.getShort(at).toInt() and 0xffff
        val end = bytes.limit() - 22
        require(end >= 0 && bytes.getInt(end) == 0x06054b50 && bytes.getInt(end + 4) == 0)
        require(short(end + 8) == 2 && short(end + 10) == 2 && short(end + 20) == 0)
        var directory = bytes.getInt(end + 16)
        require(directory in 0 until end && bytes.getInt(end + 12) == end - directory)
        val entries = mutableMapOf<String, ByteArray>()
        var local = 0
        ZipInputStream(ByteArrayInputStream(rawBytes)).use { zip ->
            repeat(2) {
                require(bytes.getInt(directory) == 0x02014b50 && bytes.getInt(directory + 42) == local)
                val entry = requireNotNull(zip.nextEntry)
                val name = entry.name
                require(name in setOf(MANIFEST_ENTRY, PAYLOAD_ENTRY) && name !in entries)
                require(short(directory + 28) == name.length && short(local + 26) == name.length)
                require(rawBytes.decodeToString(directory + 46, directory + 46 + name.length) == name)
                val limit = if (name == MANIFEST_ENTRY) 64 * 1024 else MAX_INPUT
                entries[name] = boundedBytes(zip, limit)
                require(bytes.getInt(directory + 16) == entry.crc.toInt())
                require(bytes.getInt(directory + 20).toLong() == entry.compressedSize)
                require(bytes.getInt(directory + 24).toLong() == entry.size)
                require(short(directory + 10) == entry.method && short(directory + 8) == short(local + 6))
                local += 30 + name.length + short(local + 28) + entry.compressedSize.toInt()
                if (short(directory + 8) and 8 != 0) {
                    local += if (bytes.getInt(local) == 0x08074b50) 16 else 12
                }
                directory += 46 + name.length + short(directory + 30) + short(directory + 32)
            }
        }
        require(directory == end && local == bytes.getInt(end + 16))
        val rawManifest = entries.getValue(MANIFEST_ENTRY).decodeToString(throwOnInvalidSequence = true)
        val manifest = strictObject(rawManifest)
        require(manifest["format"]?.asString == ARCHIVE_FORMAT)
        require(manifest["archive_version"].toString() == ARCHIVE_VERSION.toString())
        require(manifest["payload_entry"]?.asString == PAYLOAD_ENTRY)
        val payloadBytes = entries.getValue(PAYLOAD_ENTRY)
        if (manifest["sha256"]?.asString?.lowercase() != sha256Hex(payloadBytes)) {
            throw SecurityException("Backup integrity check (SHA-256) failed")
        }
        val payload = payloadBytes.decodeToString(throwOnInvalidSequence = true)
        require(manifest["encrypted"].toString() == strictObject(payload).has("rhythm_backup_format").toString())
        return payload to rawManifest
    }
}

internal fun ByteArray.hex() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

internal fun File.sha256(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    inputStream().use { input ->
        val buffer = ByteArray(65536)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().hex()
}
