package chromahub.rhythm.app.core.domain.backup

import android.content.Context
import androidx.room.withTransaction
import chromahub.rhythm.app.core.domain.scan.CurrentAsset
import chromahub.rhythm.app.core.domain.scan.UpgradeFiles
import chromahub.rhythm.app.core.domain.scan.sidecars
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.features.local.data.repository.PlaylistStore
import chromahub.rhythm.app.features.local.data.repository.PlaylistSync
import chromahub.rhythm.app.features.local.data.repository.SavedLibrary
import chromahub.rhythm.app.features.streaming.data.provider.KeystoreSecretBox
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.repository.historyHash
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.data.repository.StatsStore
import chromahub.rhythm.app.util.GsonUtils
import chromahub.rhythm.app.util.PlaylistSerializer
import java.time.ZoneId
import java.security.MessageDigest

internal val setupBox = KeystoreSecretBox("rhythm_initial_publication_v1")

// These facts must remain identical even when a catalog correction is accepted.
// Include order, multiplicity and types. A row count cannot detect a moved slot.
internal fun RhythmDatabase.setupBaseline(context: Context, run: SetupRun, readers: Boolean = false): String {
    val generated = run.generated.orEmpty().split(',').toSet()
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(value: String?) {
        val bytes = value?.toByteArray()
        digest.update("${bytes?.size ?: -1}:".toByteArray())
        if (bytes != null) digest.update(bytes)
    }
    val sql = openHelper.readableDatabase
    for ((table, order) in SnapshotStores.tables(20)) {
        if (readers) {
            if (table !in setOf("songs", "artists", "song_artists", "personal_recordings", "personal_bindings",
                    "personal_inventory", "personal_lookups", "personal_credit_revisions", "personal_metadata",
                    "personal_fronts", "playlist_songs", "personal_playlist_versions", "personal_documents",
                    "personal_operations", "personal_subjects", "personal_effects")) continue
        } else if (!table.startsWith("personal_history") && table !in setOf("personal_listens", "personal_listen_deltas",
                "personal_occurrences", "personal_intervals", "personal_balances", "listening_spans", "song_engagements",
                "playlists", "playlist_songs", "personal_playlist_versions", "personal_favorites", "personal_checkpoint",
                "audio_bookmarks", "transition_rules", "personal_lyrics", "personal_links")) continue
        add(table)
        sql.query("SELECT * FROM $table ORDER BY $order").use { rows ->
            while (rows.moveToNext()) {
                if (!readers && (table == "playlist_songs" && rows.getString(rows.getColumnIndexOrThrow("playlistId")) in generated ||
                    table == "personal_playlist_versions" && rows.getString(rows.getColumnIndexOrThrow("id")) in generated)) continue
                for (i in 0 until rows.columnCount) {
                    digest.update(rows.getType(i).toByte())
                    add(rows.getString(i))
                }
            }
        }
    }
    val prefs = context.getSharedPreferences("rhythm_preferences", 0).all
    for (key in listOf("songs_played", "listening_time", "song_play_counts", "saved_queue", "saved_original_queue",
            "saved_queue_index", "favorite_songs", "song_custom_lrc_files", "song_lyrics_preferences")) {
        add(prefs[key]?.toString())
    }
    add(context.filesDir.resolve("playback_history.json").takeIf { it.exists() }?.sha256())
    return digest.digest().hex()
}

internal suspend fun RhythmDatabase.prepareReaders(context: Context, settings: AppSettings, cutoff: Long) = withTransaction {
    checkReferences(context, this)
    preparePlaylists(this, settings, cutoff)
    val liked = playlistDao().getSongIdsForPlaylist("1")
    SavedLibrary(context, settings, this).importOnce()
    if (liked.isNotEmpty()) check(playlistDao().getSongIdsForPlaylist("1") == liked)
    verifyQueue(settings)
}

// Only derive lists created in this run. Imported lists retain all original positions.
internal suspend fun RhythmDatabase.setupPlaylists(
    context: Context, run: SetupRun, songs: List<SongEntity>, verifyOnly: Boolean
) {
    val generated = run.generated.orEmpty().split(',').toSet()
    val store = PlaylistStore(this)
    val lists = store.read().filter { it.id in generated }
    if (lists.isEmpty()) return
    val stats = PlaybackStatsRepository(StatsStore(context, this, ZoneId.of(run.zone))).dynamic(run.cutoff)
    val active = songs.mapTo(hashSetOf()) { it.id }
    for (list in lists) {
        val ranked = when (list.id) {
            "2" -> songs.sortedByDescending { it.dateAdded }.map { it.id }
            "3" -> stats.mostPlayed
            "4" -> stats.repeat
            "5" -> stats.forgotten
            "6" -> stats.recent
            else -> error("Unknown generated playlist")
        }
        val ids = ranked.filter { it in active }.distinct().take(50)
        if (!verifyOnly) store.replace(list.id, list.revision, ids, touch = false)
        check(playlistDao().getSongIdsForPlaylist(list.id) == ids)
    }
}

internal suspend fun RhythmDatabase.verifyQueue(settings: AppSettings) {
    val checkpoint = checkNotNull(savedStateDao().checkpoint())
    val queue = checkpoint.payload?.let(SavedQueue::decode)
    if (queue != null) check(settings.queuePersistenceEnabled.value && checkpoint.epoch == settings.queueEpoch)
    val ids = (queue?.slots.orEmpty().map { it.id } + savedStateDao().favorites()).distinct()
    val playable = recordingDao().playable(ids).map { it.song.id }.toSet()
    val streams = songDao().getSongsByIds(ids).filter { it.uri.substringBefore(':') in setOf("https", "http", "streaming") }
    check((playable + streams.map { it.id }).containsAll(ids))
    if (playlistDao().getPlaylistById("1") != null)
        check(playlistDao().getSongIdsForPlaylist("1") == savedStateDao().favorites())
}

internal suspend fun RhythmDatabase.verifyDocuments(context: Context, settings: AppSettings): Boolean {
    val files = UpgradeFiles(context, settings)
    var checked = false
    for (row in playlistState().documents()) {
        // An imported document has neither a local grant nor permission to export.
        if (row.state == "held") continue
        check(row.state == "ready")
        val doc = files.document(row.uri)
        val playlist = PlaylistStore(this).read(row.playlistId).single()
        check(doc.granted() && PlaylistSync.digest(doc.read()) == row.digest && playlist.revision == row.revision)
        check(GsonUtils.gson.toJson(playlist.songs.map { it.id }) == row.members)
        check(GsonUtils.gson.toJson(playlist.songs.map { PlaylistSerializer.location(it) }) == row.locations)
        checked = true
    }
    return checked
}

internal fun RhythmDatabase.verifyEffects(context: Context) {
    val sql = openHelper.readableDatabase
    RestoreGeneration.integrity(sql)
    SnapshotStores.verifyMerges(sql)
    SnapshotStores.verifyTagRescues(sql) { name ->
        context.filesDir.resolve(name.removePrefix("files/")).takeIf { it.isFile }?.sha256()
    }
    sql.query("""SELECT 1 FROM personal_operations o JOIN personal_effects e ON e.operation=o.id
        WHERE o.state IN ('queued','running','consent','disposing','switched','restoring','rebound','interrupted')
        OR e.state IN ('queued','intent','created') OR
        (o.state='active' AND e.state IN ('pending','retained'))
        UNION ALL SELECT 1 FROM personal_deletions WHERE stage IN ('intent','consent','provider')
        LIMIT 1""").use { check(!it.moveToFirst()) }
}

internal suspend fun RhythmDatabase.trackInputs(settings: AppSettings, songs: List<SongEntity>): Map<String, String> {
    val bindings = recordingDao().latest().filter { it.active == true }.associateBy { it.recordingId }
    check(bindings.keys == songs.map { it.id }.toSet())
    return songs.associate { song ->
        val binding = bindings.getValue(song.id)
        song.id to listOf(binding.version, binding.asset.sha256, settings.sidecars(song),
            settings.getSongCustomLrcFile(song.id), settings.getSongLyricsPreference(song.id)).joinToString("|").historyHash()
    }
}

internal suspend fun RhythmDatabase.verifyReaders(context: Context, settings: AppSettings, songs: List<SongEntity>) {
    val live = songDao().getAllSongs().sortedBy { it.id }
    check(live == songs)
    check(recordingDao().recordings().filter { it.status == "active" }.map { it.song }.sortedBy { it.id } == live)
    indexArtists(this, settings, live, verifyOnly = true)
    verifyQueue(settings)
    val gaps = officialGaps()
    for (playlist in PlaylistStore(this).read()) {
        val slots = playlistDao().getSongIdsForPlaylist(playlist.id)
        check(playlist.unavailableCount == slots.count { it in gaps })
        check(playlist.songs.map { it.id } == slots.filterNot { it in gaps })
        check(playlist.revision == (playlistState().revision(playlist.id) ?: 0L))
    }
    checkReferences(context, this)
    verifyEffects(context)
}

internal suspend fun RhythmDatabase.verifyAssets(context: Context, songs: List<SongEntity>) {
    val assets = CurrentAsset(context, this)
    for (song in songs) check(assets.resolve(song.id) != null)
}
