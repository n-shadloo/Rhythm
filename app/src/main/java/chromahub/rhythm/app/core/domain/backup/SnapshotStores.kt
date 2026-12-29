package chromahub.rhythm.app.core.domain.backup

import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.util.TagReceipt
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.util.UUID

/** Logical stores, keyed by exported Room schema identity. FTS internals are derived. */
internal object SnapshotStores {
    val schemas = mapOf(
        9 to "1a766bc20f966392233ab880e6a63ffb",
        10 to "a04dce467dbde4c530973a377139b7e2",
        11 to "3140a398267ad4a22a7e03b9c590ffd7",
        12 to "958037351b629bee9e4a7fadede25671",
        13 to "efe9bc6029c529de1c5cc118f5411a9d",
        14 to "92c92e4ba93616362ca482c8b34995ac",
        15 to "26fd669a8b518f10c50e7b25e1e8b9b3",
        16 to "7d395765a09e0903046897ec37d11599",
        17 to "98b9f83ecf8cd47cd728458531512c6f",
        18 to "bea9c7fd2cd3c18bc881cfc4ce0c803f",
        19 to "e993c6654210cfb4c8cb290d6ca6c701",
        20 to "131848a7f594fd3bf7095afd5ffcea31"
    )
    val base = mapOf(
        "songs" to "id", "artists" to "id", "song_artists" to "songId,artistName,groupByAlbumArtist",
        "playlists" to "id", "playlist_songs" to "playlistId,orderIndex,songId"
    )
    val current = base + mapOf(
        "songs_fts" to "rowid", "audio_bookmarks" to "id", "transition_rules" to "id",
        "listening_spans" to "id", "song_engagements" to "songId", "offline_tracks" to "songId",
        "pending_scrobbles" to "id", "sqlite_sequence" to "name"
    )
    fun tables(version: Int): Map<String, String> = when (version) {
        9 -> base
        10 -> current
        11 -> current + ("personal_evidence" to "archive,store,sourceKey")
        12 -> current + mapOf(
            "personal_evidence" to "archive,store,sourceKey",
            "personal_recordings" to "id",
            "personal_bindings" to "recordingId,version",
            "personal_inventory" to "volume"
        )
        13 -> tables(12) + mapOf(
            "personal_links" to "source,ordinal",
            "personal_favorites" to "ordinal,songId",
            "personal_checkpoint" to "slot"
        )
        14 -> tables(13) + mapOf(
            "personal_operations" to "id",
            "personal_subjects" to "operation,subject",
            "personal_effects" to "operation,name",
            "personal_lyrics" to "recordingId,revision,part"
        )
        15 -> tables(14) + mapOf(
            "personal_history" to "batch",
            "personal_history_rows" to "batch,store,ordinal",
            "personal_occurrences" to "batch,token",
            "personal_intervals" to "batch,token,sequence",
            "personal_balances" to "batch,store,ordinal,subject",
            "personal_history_reviews" to "batch,proof,revision"
        )
        16 -> tables(15) + mapOf(
            "personal_listens" to "token",
            "personal_listen_deltas" to "token,sequence"
        )
        20 -> tables(19) + ("personal_lookups" to "recordingId,kind")
        19 -> tables(18) + mapOf("personal_metadata" to "recordingId,revision", "personal_fronts" to "digest")
        18 -> tables(17) + mapOf(
            "personal_playlist_versions" to "id", "personal_deletions" to "operation",
            "personal_missing" to "songId", "personal_documents" to "uri"
        )
        17 -> tables(16) + ("personal_credit_revisions" to "recordingId,revision")
        else -> error("Unsupported Room version")
    }
    val preferences = listOf(
        "rhythm_preferences", "song_date_added_cache", "genre_cache", "artwork_overrides",
        "library_scan_metadata", "rhythm_stats_db_bridge", "widget_prefs", "rhythm_user_preferences",
        "rhythm_viper_audio_settings"
    )
    val attachments = listOf(
        "files/tag_rescue", "files/lyrics", "files/custom_artwork", "files/artist_images", "files/playlist_images",
        "files/custom_fonts", "files/embedded_artwork", "cache/embedded_artwork", "cache/rhythm_art_l2"
    )
    const val HISTORY = "files/playback_history.json"
    const val BOUNDARY = "recorder/boundary"
    const val EVIDENCE = "files/history_evidence"
    val history = listOf(HISTORY, "$HISTORY.tmp", "$HISTORY.writing")
    val optional = history + BOUNDARY + EVIDENCE + attachments

    fun verifyTagRescues(db: SupportSQLiteDatabase, digest: (String) -> String?) {
        if (db.version < 14) return
        db.query("""SELECT id,generation,state,consent FROM personal_operations
            WHERE kind='flac-v1' AND state NOT IN ('cancelled','disposed')""").use { rows ->
            while (rows.moveToNext()) {
                val id = UUID.fromString(rows.getString(0))
                val receipt = Gson().fromJson(rows.getString(1), TagReceipt::class.java)
                val root = "files/tag_rescue/$id"
                check(rows.getString(2) != "disposing")
                check(rows.getString(3) != "prepare")
                receipt.files().forEach { (file, hash) -> check(digest("$root/$file") == hash) }
            }
        }
    }

    fun validate(manifest: JsonObject, names: Set<String>) {
        require(manifest["version"].toString() == "1")
        val version = manifest["roomVersion"].toString().toInt()
        require(version in 10..20 && manifest["schema"].asString == schemas[version])
        if (version >= 17) require(manifest["listeningPolicy"].asInt ==
            chromahub.rhythm.app.features.local.data.database.LIVE_POLICY)
        UUID.fromString(manifest["sourceId"].asString)
        UUID.fromString(manifest["backupId"].asString)
        require(manifest["cutoffMs"].asLong > 0 && manifest["zone"].asString.isNotBlank())
        val required = tables(version).keys.map { "room/$it" } + preferences.map { "prefs/$it" }
        require(names.containsAll(required))
        val absent = manifest["absent"].asJsonArray.map { it.asString }.toSet()
        // Archives predating tag rescue did not enumerate the optional directory.
        val roots = if ("files/tag_rescue" !in absent && names.none { it.startsWith("files/tag_rescue/") })
            optional - "files/tag_rescue" else optional
        require(absent == roots.filter { root -> names.none { it == root || it.startsWith("$root/") } }.toSet())
        require(names.all { name ->
            name in required || name in history || name == BOUNDARY ||
                name.startsWith("$EVIDENCE/") || attachments.any { name.startsWith("$it/") }
        })
        require(manifest["excluded"].isJsonArray && manifest["gaps"].isJsonArray)
    }
}
