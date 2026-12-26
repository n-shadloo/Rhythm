package chromahub.rhythm.app.core.domain.backup

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.InputStream
import java.io.Reader
import java.util.Base64

/** Evidence only. Never resolves a song, follows a URI, or applies a preference. */
class BackupInspection private constructor(
    val sourceSha256: String,
    val manifest: String?,
    val plaintext: String,
    val version: Int,
    val counts: Map<String, Int>,
    val missing: Set<String>,
    val warnings: Set<String>
) {
    companion object {
        internal val arrays = listOf(
            "playlists_data", "audio_bookmarks_data", "transition_rules_data",
            "playback_history", "song_engagements_data", "listening_spans_data"
        )
        private val images = listOf("custom_artist_images", "custom_playlist_images")

        fun inspect(input: InputStream, passphrase: String? = null): BackupInspection {
            val original = BackupArchive.boundedBytes(input)
            val (payload, manifest) = BackupArchive.unpack(original)
            val envelope = strictObject(payload)
            val encrypted = envelope.has("rhythm_backup_format")
            val plain = if (encrypted) BackupCrypto.decryptPayload(payload, requireNotNull(passphrase)) else payload
            val root = if (encrypted) strictObject(plain) else envelope
            val version = root["backup_version"].toString().toInt()
            require(version in 1..5 && root["preferences"]?.isJsonObject == true)
            require(!root.has("rhythm_backup_format"))
            val counts = mutableMapOf<String, Int>()
            val missing = mutableSetOf<String>()
            val warnings = mutableSetOf("legacy_coverage_unknown", "private_assets_incomplete", "date_added_uncertain")
            for (section in images + listOf("preferences", "preferences_types", "stats_rhythm_guard_data",
                "stats_rhythm_guard_types", "selected_sections")) {
                val data = root[section]
                if (data == null) {
                    missing += section
                    continue
                }
                val fields = data.asJsonObject
                counts[section] = fields.size()
                if (section in images) {
                    for ((name, value) in fields.entrySet()) {
                        require(safeSegment(name) && value.isJsonPrimitive && value.asJsonPrimitive.isString)
                        Base64.getDecoder().decode(value.asString)
                    }
                }
                if (section == "selected_sections") {
                    for (key in listOf("general_settings", "library_data", "stats_rhythm_guard")) {
                        val selected = fields[key]
                        require(selected == null || selected.isJsonPrimitive && selected.asJsonPrimitive.isBoolean)
                        if (selected?.asBoolean != true) missing += key
                    }
                }
            }
            for (section in arrays) {
                val data = root[section]
                if (data == null) {
                    missing += section
                    continue
                }
                val json = if (data.isJsonPrimitive && data.asJsonPrimitive.isString) data.asString else data.toString()
                counts[section] = countRecords(json.reader()).toInt()
            }
            if (counts["listening_spans_data"] == 5000) warnings += "possible_5000_span_cap"
            if (missing.isNotEmpty()) warnings += "missing_sections"
            return BackupInspection(BackupArchive.sha256Hex(original), manifest, plain, version, counts, missing, warnings)
        }
    }
}

internal fun safeSegment(name: String) = name.isNotBlank() && name != "." && name != ".." &&
    name.none { it.isISOControl() || it == '/' || it == '\\' || it == ':' }

// Reject duplicate fields before a map parser can silently replace the first value.
private fun JsonReader.validate(depth: Int = 0, remaining: IntArray = intArrayOf(400_000)) {
    require(depth <= 48 && --remaining[0] >= 0)
    when (peek()) {
        JsonToken.BEGIN_OBJECT -> {
            beginObject()
            val names = HashSet<String>()
            while (hasNext()) {
                require(names.size < 100_000 && names.add(nextName()))
                validate(depth + 1, remaining)
            }
            endObject()
        }
        JsonToken.BEGIN_ARRAY -> {
            beginArray()
            while (hasNext()) validate(depth + 1, remaining)
            endArray()
        }
        JsonToken.STRING, JsonToken.NUMBER, JsonToken.BOOLEAN, JsonToken.NULL -> skipValue()
        else -> error("Expected JSON value")
    }
}

internal fun strictObject(json: String): JsonObject {
    JsonReader(json.reader()).use {
        it.strictness = Strictness.STRICT
        it.validate()
        require(it.peek() == JsonToken.END_DOCUMENT)
    }
    return JsonParser.parseString(json).asJsonObject
}

internal fun countRecords(reader: Reader): Long = JsonReader(reader).use {
    it.strictness = Strictness.STRICT
    var count = 0L
    it.beginArray()
    while (it.hasNext()) {
        require(it.peek() == JsonToken.BEGIN_OBJECT)
        it.validate()
        count++
    }
    it.endArray()
    require(it.peek() == JsonToken.END_DOCUMENT)
    count
}
