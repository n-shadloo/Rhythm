package chromahub.rhythm.app.core.domain.scan

import androidx.annotation.Keep
import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.core.domain.backup.SnapshotStores
import chromahub.rhythm.app.core.domain.backup.hex
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.verifyListening
import chromahub.rhythm.app.infrastructure.service.player.SavedQueue
import chromahub.rhythm.app.shared.data.repository.historyHash
import com.google.gson.Gson
import java.security.MessageDigest

/** Fixed prefix of the listening ledger. A continuing play can append intervals, but
 * cannot change its token, original attribution or any interval already acknowledged. */
@Keep
internal data class AudioProof(
    val cutoff: Long, val listens: Long, val deltas: Long, val history: String,
    val lists: Map<String, Long>, val membership: String, val details: String
)

private fun SupportSQLiteDatabase.lastRow(table: String) =
    query("SELECT COALESCE(MAX(rowid),0) FROM $table").use { it.moveToFirst(); it.getLong(0) }

private fun SupportSQLiteDatabase.history(listens: Long, deltas: Long): String {
    verifyListening(this)
    val digest = MessageDigest.getInstance("SHA-256")
    fun add(sql: String) {
        digest.update(sql.toByteArray())
        query(sql).use { rows ->
            while (rows.moveToNext()) for (i in 0 until rows.columnCount) {
                val value = rows.getString(i)?.toByteArray()
                digest.update("${value?.size ?: -1}:".toByteArray())
                if (value != null) digest.update(value)
            }
        }
    }
    for ((name, order) in SnapshotStores.tables(20)) {
        if (name.startsWith("personal_history") || name in setOf("personal_occurrences",
                "personal_intervals", "personal_balances", "listening_spans", "song_engagements")) {
            add("SELECT * FROM $name ORDER BY $order")
        }
    }
    add("""SELECT token,installation,slot,namespace,mediaId,title,artist,album,zone,startedMs,policy
        FROM personal_listens WHERE rowid <= $listens ORDER BY token""")
    add("SELECT * FROM personal_listen_deltas WHERE rowid <= $deltas ORDER BY token,sequence")
    return digest.digest().hex()
}

internal suspend fun RhythmDatabase.audioProof(id: String, prior: AudioProof? = null): AudioProof {
    val db = openHelper.readableDatabase
    val listens = prior?.listens ?: db.lastRow("personal_listens")
    val deltas = prior?.deltas ?: db.lastRow("personal_listen_deltas")
    if (prior != null) {
        db.query("SELECT 1 FROM personal_listens WHERE rowid > ? AND startedMs < ? LIMIT 1",
            arrayOf(listens, prior.cutoff)).use { check(!it.moveToFirst()) }
    }
    val keys = playlistDao().linksTo(id).map { it.playlistId }.sorted()
    val lists = keys.associateWith { playlistState().revision(it) ?: 0L }
    val gson = Gson()
    val membership = gson.toJson(listOf(keys.map { playlistDao().members(it) }, savedStateDao().favorites())).historyHash()
    val row = checkNotNull(recordingDao().recording(id))
    val song = row.song
    val details = gson.toJson(listOf(row.originalMs, row.originalRaw, row.dateSource, row.metadataRevision,
        song.id, song.dateAdded, song.title, song.album, song.albumId, song.artist, song.albumArtist, song.genre,
        song.year, song.trackNumber, song.discNumber, workDao().lyrics(id))).historyHash()
    return AudioProof(prior?.cutoff ?: System.currentTimeMillis(), listens, deltas,
        db.history(listens, deltas), lists, membership, details)
}

internal suspend fun RhythmDatabase.unusedArrival(id: String): Boolean {
    val db = openHelper.readableDatabase
    val sql = """SELECT 1 FROM personal_listens WHERE mediaId=?1
        UNION ALL SELECT 1 FROM personal_occurrences WHERE originalId=?1 OR recordingId=?1
        UNION ALL SELECT 1 FROM personal_balances WHERE subject=?1
        UNION ALL SELECT 1 FROM listening_spans WHERE songId=?1
        UNION ALL SELECT 1 FROM song_engagements WHERE songId=?1
        UNION ALL SELECT 1 FROM personal_links WHERE songId=?1
        UNION ALL SELECT 1 FROM personal_favorites WHERE songId=?1
        UNION ALL SELECT 1 FROM playlist_songs WHERE songId=?1
        UNION ALL SELECT 1 FROM personal_lyrics WHERE recordingId=?1
        UNION ALL SELECT 1 FROM audio_bookmarks WHERE songId=?1
        UNION ALL SELECT 1 FROM transition_rules WHERE fromSongId=?1 OR toSongId=?1 OR scopeId=?1 LIMIT 1"""
    if (db.query(sql, arrayOf(id)).use { it.moveToFirst() }) return false
    return savedStateDao().checkpoint()?.payload?.let(SavedQueue::decode)?.slots.orEmpty().none { it.id == id }
}
