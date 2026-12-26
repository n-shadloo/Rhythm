package chromahub.rhythm.app.core.domain.backup

import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BackupInspectionTest {
    private val payload = """{"backup_version":5,"preferences":{}}"""
    private fun zip(extra: String = "", version: Int = 1, data: String = payload): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            fun entry(name: String, text: String) {
                out.putNextEntry(ZipEntry(name).apply { time = 1700000000000L })
                out.write(text.toByteArray())
                out.closeEntry()
            }
            val hash = BackupArchive.sha256Hex(data.toByteArray())
            entry("manifest.json", """{"archive_version":$version,"format":"rhythm_backup_zip","payload_entry":"backup.json","sha256":"$hash","encrypted":false}""")
            entry("backup.json", data)
            if (extra.isNotEmpty()) entry(extra, data)
        }
        return bytes.toByteArray()
    }

    @Test fun rejectsUnsafeAndUnexpectedPaths() {
        for (path in listOf("../bad", "dir/file", "/bad", "a\\b", "extra.json")) {
            assertTrue(path, runCatching { BackupArchive.readPayload(zip(path)) }.isFailure)
        }
    }

    @Test fun rejectsDuplicateEntries() {
        val duplicate = zip("backup.jsoX").toString(Charsets.ISO_8859_1)
            .replace("backup.jsoX", "backup.json").toByteArray(Charsets.ISO_8859_1)
        assertTrue(runCatching { BackupArchive.readPayload(duplicate) }.isFailure)
    }

    @Test fun rejectsUnsupportedArchive() {
        assertTrue(runCatching { BackupArchive.readPayload(zip(version = 2)) }.isFailure)
    }

    @Test fun rejectsMissingDirectoryAndTrailingBytes() {
        val valid = zip()
        for (input in listOf(valid.copyOf(valid.size - 22), valid + 0)) {
            assertTrue(runCatching { BackupArchive.readPayload(input) }.isFailure)
        }
    }

    @Test fun characterizesVersionsLimitsAndUnknownEvidence() {
        for (size in listOf(0, 1, 4999, 5000, 5001, 25000)) {
            val row = """{"songId":"deleted","startedAtMs":7,"endedAtMs":null,"artist":"آوا"}"""
            val raw = JsonObject().apply {
                addProperty("backup_version", 5)
                add("preferences", JsonObject())
                addProperty("listening_spans_data", List(size) { row }.joinToString(",", "[", "]"))
                addProperty("future", 9007199254740993L)
            }.toString()
            val bytes = zip(data = raw)
            val report = BackupInspection.inspect(bytes.inputStream())
            assertEquals(size, report.counts["listening_spans_data"])
            assertEquals(size == 5000, "possible_5000_span_cap" in report.warnings)
            assertTrue("legacy_coverage_unknown" in report.warnings)
            assertTrue("date_added_uncertain" in report.warnings)
            assertTrue("private_assets_incomplete" in report.warnings)
            assertTrue("playback_history" in report.missing)
            assertFalse("listening_spans_data" in report.missing)
            assertEquals(raw, report.plaintext)
            assertEquals(BackupArchive.sha256Hex(bytes), report.sourceSha256)
        }
        for (version in 1..5) {
            val raw = payload.replace(":5", ":$version")
            assertEquals(version, BackupInspection.inspect(raw.byteInputStream()).version)
        }
    }

    @Test fun checksEnvelopeAndOriginalBytes() {
        val encrypted = BackupCrypto.encryptPayloadWithIterations(payload, "fixture", 10000)
        for (original in listOf(encrypted.toByteArray(), BackupArchive.createArchiveBytes(encrypted))) {
            val hash = BackupArchive.sha256Hex(original)
            assertTrue(runCatching { BackupInspection.inspect(original.inputStream(), "wrong") }.isFailure)
            assertEquals(payload, BackupInspection.inspect(original.inputStream(), "fixture").plaintext)
            assertEquals(hash, BackupArchive.sha256Hex(original))
        }
        for (broken in listOf(encrypted.replace("PBKDF2", "other"), encrypted.replace("10000", "10001"))) {
            assertTrue(runCatching { BackupInspection.inspect(broken.byteInputStream(), "fixture") }.isFailure)
        }
    }

    @Test fun rejectsMalformedFieldsOversizeAndAmbiguousLayouts() {
        val cases = listOf(
            payload + "x", payload.replace(":5", ":6"), payload.replace(":5", ":1.0"),
            payload.replace(":5", """:1,"backup_version":5"""),
            payload.dropLast(1) + ""","custom_playlist_images":{"../escape":"AA=="}}""",
            payload.dropLast(1) + ""","playback_history":"[bad"}""",
            payload.dropLast(1) + ""","selected_sections":{"library_data":"true"}}""",
            payload.dropLast(1) + ""","future":[""" + "0,".repeat(400000) + "0]}",
            payload.dropLast(1) + ""","future":""" + "[".repeat(60) + "]".repeat(60) + "}"
        )
        for (input in cases) assertTrue(runCatching { BackupInspection.inspect(input.byteInputStream()) }.isFailure)
        val big = " ".repeat(BackupArchive.MAX_INPUT + 1)
        assertTrue(runCatching { BackupInspection.inspect(big.byteInputStream()) }.isFailure)
        assertTrue(runCatching { BackupInspection.inspect(zip(data = big).inputStream()) }.isFailure)
    }
}
