package chromahub.rhythm.app.core.domain.backup

import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.util.TagReceipt
import chromahub.rhythm.app.core.domain.scan.MergeReceipt
import chromahub.rhythm.app.core.domain.scan.UpgradeReceipt
import chromahub.rhythm.app.shared.data.repository.historyHash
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

    fun verifyMerges(db: SupportSQLiteDatabase) {
        if (db.version < 20) return
        val active = mutableSetOf<String>()
        val donors = mutableSetOf<String>()
        db.query("""SELECT id,generation,consent,state FROM personal_operations
            WHERE kind='merge-v1'""").use { rows ->
            while (rows.moveToNext()) {
                val op = rows.getString(0)
                val args = arrayOf<Any>(op)
                val json = db.query("SELECT ordinal,original FROM personal_links WHERE source=? ORDER BY ordinal",
                    args).use { parts ->
                    buildString {
                        while (parts.moveToNext()) {
                            check(parts.getInt(0) == parts.position)
                            append(parts.getString(1))
                        }
                    }
                }
                val hash = json.historyHash()
                check(hash == rows.getString(2))
                val receipt = Gson().fromJson(json, MergeReceipt::class.java)
                check(receipt.incumbent == rows.getString(1))
                db.query("SELECT expected,observed FROM personal_effects WHERE operation=? AND name='receipt'",
                    args).use { check(it.moveToFirst() && it.getString(0) == hash && it.getString(1) == hash) }
                val keys = db.query("""SELECT s.subject,b.recordingId FROM personal_subjects s
                    LEFT JOIN personal_bindings b ON s.subject=b.recordingId AND s.binding=b.version
                    WHERE s.operation=?""", args).use { subjects ->
                    buildSet {
                        while (subjects.moveToNext()) {
                            check(!subjects.isNull(1))
                            add(subjects.getString(0))
                        }
                    }
                }
                check(keys.size > 1 && receipt.incumbent in keys && receipt.preferred in keys &&
                    keys == receipt.plays.keys && keys == receipt.durations.keys)
                check(receipt.slots.keys == receipt.playlists.filterValues { list ->
                    list.members.count { it in keys } > 1
                }.keys)
                for ((id, choice) in receipt.slots) check(choice in keys && choice in receipt.playlists.getValue(id).members)
                check(rows.getString(3) in setOf("verified", "restored"))
                if (rows.getString(3) == "verified") {
                    check(keys.all { active.add(it) })
                    donors.addAll(keys - receipt.incumbent)
                }
            }
        }
        db.query("SELECT id FROM personal_recordings WHERE status='merged'").use { rows ->
            while (rows.moveToNext()) check(donors.remove(rows.getString(0)))
        }
        check(donors.isEmpty())
    }

    fun verifyTagRescues(db: SupportSQLiteDatabase, digest: (String) -> String?) {
        if (db.version < 14) return
        db.query("""SELECT o.id,o.generation,o.state,m.expected,r.expected FROM personal_operations o
            LEFT JOIN personal_effects m ON m.operation=o.id AND m.name='manifest'
            LEFT JOIN personal_effects r ON r.operation=o.id AND r.name='receipt'
            WHERE o.kind='audio-v1' AND o.state NOT IN ('disposed','stale')""").use { rows ->
            while (rows.moveToNext()) {
                val id = UUID.fromString(rows.getString(0))
                val state = rows.getString(2)
                check(state !in setOf("running", "disposing"))
                if (rows.isNull(3) && state in setOf("queued", "held")) continue
                val data = rows.getString(3)
                check(data.historyHash() == rows.getString(4))
                val receipt = Gson().fromJson(data, UpgradeReceipt::class.java)
                val choice = receipt.choice
                check(choice.incumbent == rows.getString(1))
                val sources = db.query("""SELECT s.subject,b.sha256 FROM personal_subjects s
                    JOIN personal_bindings b ON s.subject=b.recordingId AND s.binding=b.version
                    WHERE s.operation=?""", arrayOf(id.toString())).use { bindings ->
                    buildMap { while (bindings.moveToNext()) put(bindings.getString(0), bindings.getString(1)) }
                }
                check(sources.keys == choice.revisions.keys && sources[choice.preferred] == receipt.winner)
                check(receipt.originals.map { it.id }.toSet() == sources.keys - choice.preferred)
                receipt.originals.forEachIndexed { index, original ->
                    check(index == original.index && original.hash == sources[original.id])
                    for ((file, hash) in original.files()) {
                        check(digest("files/tag_rescue/$id/$index/$file") == hash)
                    }
                }
            }
        }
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
