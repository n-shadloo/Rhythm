/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.database

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.core.domain.backup.RoomEvidence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented migration verification using Room's [MigrationTestHelper] against exported schemas.
 */
@RunWith(AndroidJUnit4::class)
class RhythmDatabaseMigrationAndroidTest {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        RhythmDatabase::class.java
    )

    @Test
    fun migrate9To10_preservesPlaylistsAndRebuildsFts() {
        val dbName = "rhythm-migration-test"
        helper.createDatabase(dbName, 9).apply {
            assertEquals(9, version)
            execSQL(
                """
                INSERT INTO songs (id, title, artist, album, albumId, duration, uri, trackNumber, year, dateAdded, dateModified, discNumber)
                VALUES ('s1', 'Veridis Quo', 'Daft Punk', 'Discovery', 'a1', 345000, 'content://1', 11, 2001, 1700000000000, 1700000000000, 1)
                """.trimIndent()
            )
            execSQL("INSERT INTO playlists VALUES ('p1', 'Favorites', 1000, 1000, NULL)")
            execSQL("INSERT INTO playlist_songs VALUES ('p1', 's1', 0)")
            execSQL("INSERT INTO playlist_songs VALUES ('missing_pl', 's1', 1)")
            execSQL("INSERT INTO playlist_songs VALUES ('p1', 'missing_song', 2)")
            val memberships = mutableListOf<String>()
            val inventory = RoomEvidence.inspect(this) { table, row ->
                if (table == "playlist_songs") memberships += row["songId"].asString
            }
            assertEquals(9, inventory.version)
            assertEquals(3L, inventory.counts["playlist_songs"])
            assertEquals(listOf("s1", "s1", "missing_song"), memberships)
            assertEquals(9, version)
            close()
        }

        val migrated = helper.runMigrationsAndValidate(dbName, 10, true, RhythmDatabase.MIGRATION_9_10)
        assertEquals(10, migrated.version)
        migrated.query("SELECT playlistId, songId, orderIndex FROM playlist_songs ORDER BY orderIndex").use { cursor ->
            assertEquals(2, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals("p1", cursor.getString(0))
            assertEquals("s1", cursor.getString(1))
            assertEquals(0, cursor.getInt(2))
            assertTrue(cursor.moveToNext())
            assertEquals("p1", cursor.getString(0))
            assertEquals("missing_song", cursor.getString(1))
            assertEquals(2, cursor.getInt(2))
        }
        migrated.query(
            "SELECT id FROM songs JOIN songs_fts ON songs.rowid = songs_fts.docid WHERE songs_fts MATCH 'veridis*'"
        ).use { cursor ->
            assertEquals(1, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals("s1", cursor.getString(0))
        }
    }

    @Test fun upgradeTo11PreservesOrphansAndSearchTriggers() {
        for (start in listOf(9, 10)) {
            val name = "migration-$start-to-11"
            helper.createDatabase(name, start).apply {
                if (start == 9) {
                    execSQL("INSERT INTO playlist_songs VALUES ('missing','gone',7)")
                    execSQL("INSERT INTO song_artists VALUES ('gone','الف',0)")
                }
                close()
            }
            val db = helper.runMigrationsAndValidate(name, 11, true,
                RhythmDatabase.MIGRATION_9_11, RhythmDatabase.MIGRATION_10_11)
            assertEquals(11, db.version)
            db.query("SELECT payload FROM personal_evidence ORDER BY store").use {
                assertEquals(if (start == 9) 2 else 0, it.count)
                if (start == 9) {
                    assertTrue(it.moveToFirst())
                    assertEquals(7, org.json.JSONObject(it.getString(0)).getInt("orderIndex"))
                    assertTrue(it.moveToNext())
                    assertEquals("الف", org.json.JSONObject(it.getString(0)).getString("artistName"))
                }
            }
            fun hits(term: String) = db.query("SELECT docid FROM songs_fts WHERE songs_fts MATCH ?", arrayOf(term)).use { it.count }
            db.execSQL("""INSERT INTO songs (id,title,artist,album,albumId,duration,uri,trackNumber,year,dateAdded,dateModified,discNumber)
                VALUES ('test','Before','A','B','c',123,'content://test',1,2020,10,20,1)""")
            assertEquals(1, hits("Before"))
            db.execSQL("UPDATE songs SET title='After'")
            assertEquals(0, hits("Before"))
            assertEquals(1, hits("After"))
            db.execSQL("DELETE FROM songs")
            assertEquals(0, hits("After"))
            db.query("EXPLAIN QUERY PLAN SELECT * FROM personal_evidence WHERE archive='a' AND store='s'").use {
                assertTrue(it.moveToFirst())
                assertTrue(it.getString(3).contains("INDEX"))
            }
            db.close()
        }
    }

    @Test fun directAndChainedRecordingUpgradesRetainEvidenceAndSearch() {
        val routes = with(RhythmDatabase) {
            ((listOf(listOf(MIGRATION_9_12), listOf(MIGRATION_10_12), listOf(MIGRATION_11_12),
                listOf(MIGRATION_9_11, MIGRATION_11_12), listOf(MIGRATION_10_11, MIGRATION_11_12), emptyList())
                .map { it + MIGRATION_12_13 + MIGRATION_13_14 } + listOf(listOf(MIGRATION_13_14), emptyList()))
                .map { it + MIGRATION_14_15 + MIGRATION_15_16 + MIGRATION_16_17 } +
                listOf(listOf(MIGRATION_15_16, MIGRATION_16_17), listOf(MIGRATION_16_17), emptyList())).map { it + MIGRATION_17_18 + MIGRATION_18_19 } +
                listOf(listOf(MIGRATION_18_19), emptyList())
        }
        for ((index, route) in routes.map { it + RhythmDatabase.MIGRATION_19_20 }.withIndex()) {
            val start = route.first().startVersion
            val name = "recording-$index"
            helper.createDatabase(name, start).use { db ->
                db.execSQL("""INSERT INTO songs (id,title,artist,album,albumId,duration,uri,trackNumber,year,dateAdded,dateModified,discNumber)
                    VALUES ('7','Edited','Artist','Album','a',12000,'content://media/external/audio/media/7',1,0,1710000000,123,1),
                        ('remote::7','Stream','A','B','a',4,'https://example.invalid/7',0,0,0,0,1)""")
                db.execSQL("INSERT INTO playlists VALUES ('p','List',1,2,NULL)")
                db.execSQL("INSERT INTO playlist_songs VALUES ('p','7',9)")
                if (start == 9) db.execSQL("INSERT INTO playlist_songs VALUES ('orphan','8',1)")
                else db.execSQL("INSERT INTO song_engagements VALUES ('7',4,5,6,7)")
            }
            helper.runMigrationsAndValidate(name, 20, true, *route.toTypedArray()).use { db ->
                RhythmDatabase.seedLegacyRecordings(db)
                db.query("SELECT * FROM personal_recordings").use {
                    assertEquals(1, it.count)
                    check(it.moveToFirst())
                    assertEquals("7", it.getString(it.getColumnIndexOrThrow("id")))
                    assertEquals("Edited", it.getString(it.getColumnIndexOrThrow("title")))
                    assertEquals(1710000000L, it.getLong(it.getColumnIndexOrThrow("originalRaw")))
                    assertTrue(it.isNull(it.getColumnIndexOrThrow("originalMs")))
                    assertEquals("unresolved", it.getString(it.getColumnIndexOrThrow("status")))
                }
                val counts = RoomEvidence.inspect(db) { _, _ -> }.counts
                assertEquals(2L, counts["songs"])
                assertEquals(0L, counts["personal_bindings"])
                assertEquals(0L, counts["personal_favorites"])
                assertEquals(0L, counts["personal_links"])
                assertEquals(0L, counts["personal_checkpoint"])
                for (table in listOf("operations", "subjects", "effects", "lyrics", "history",
                    "history_rows", "occurrences", "intervals", "balances", "history_reviews", "listens", "listen_deltas", "credit_revisions",
                    "playlist_versions", "deletions", "missing", "documents", "metadata", "fronts", "lookups")) {
                    assertEquals(0L, counts["personal_$table"])
                }
                assertEquals(1L, counts[if (start == 9) "personal_evidence" else "song_engagements"])
                db.query("SELECT orderIndex FROM playlist_songs WHERE songId='7'").use {
                    check(it.moveToFirst())
                    assertEquals(9, it.getInt(0))
                }
                db.query("PRAGMA foreign_key_check").use { assertEquals(0, it.count) }
                db.query("PRAGMA integrity_check").use { check(it.moveToFirst()); assertEquals("ok", it.getString(0)) }
                db.query("""EXPLAIN QUERY PLAN SELECT * FROM personal_bindings WHERE installation='i'
                    AND namespace='media' AND volume='v' AND epoch='e' AND alias='7' AND active=1""").use {
                    check(it.moveToFirst())
                    assertTrue(it.getString(3).contains("alias_active"))
                }
                db.query("""EXPLAIN QUERY PLAN SELECT token FROM personal_occurrences
                    WHERE recordingId='gone' AND timestamp>=0""").use {
                    check(it.moveToFirst())
                    assertTrue(it.getString(3).contains("recordingId_timestamp"))
                }
                fun hits(word: String) = db.query("SELECT docid FROM songs_fts WHERE songs_fts MATCH ?", arrayOf(word)).use { it.count }
                assertEquals(1, hits("Edited"))
                db.execSQL("UPDATE songs SET title='Renamed' WHERE id='7'")
                assertEquals(0, hits("Edited"))
                assertEquals(1, hits("Renamed"))
                db.execSQL("DELETE FROM songs WHERE id='7'")
                assertEquals(0, hits("Renamed"))
                assertEquals(1L, RoomEvidence.inspect(db) { _, _ -> }.counts["personal_recordings"])
            }
        }
    }

    @Test fun unknownForkSchemaAndInterruptedUpgradeNeverReplaceTheInput() {
        for (fault in listOf("schema", "interrupt")) {
            val name = "recording-retry-$fault"
            helper.createDatabase(name, 11).use { db ->
                db.execSQL("INSERT INTO song_engagements VALUES ('old',7,10,8,0)")
                if (fault == "schema") {
                    // A different schema can declare the same version as the shipped fork.
                    db.execSQL("ALTER TABLE song_engagements ADD COLUMN upstreamRevision INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("UPDATE song_engagements SET upstreamRevision=43 WHERE songId='old'")
                    db.execSQL("UPDATE room_master_table SET identity_hash='synthetic-upstream-v11'")
                }
                db.beginTransaction()
                try {
                    val failure = runCatching { RhythmDatabase.MIGRATION_11_12.migrate(db) }.exceptionOrNull()
                    if (fault == "schema") assertTrue(failure is IllegalStateException)
                    else check(failure == null)
                    // Simulate interruption before Room commits the version.
                } finally { db.endTransaction() }
                assertEquals(11, db.version)
                db.query("SELECT 1 FROM sqlite_master WHERE name='personal_recordings'").use { assertEquals(0, it.count) }
                if (fault == "schema") {
                    db.query("SELECT playCount,totalPlayDurationMs,upstreamRevision FROM song_engagements").use {
                        check(it.moveToFirst())
                        assertEquals(listOf(7, 10, 43), listOf(it.getInt(0), it.getInt(1), it.getInt(2)))
                    }
                    db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                        check(it.moveToFirst())
                        assertEquals("synthetic-upstream-v11", it.getString(0))
                    }
                }
            }
            if (fault == "schema") continue
            helper.runMigrationsAndValidate(name, 12, true, RhythmDatabase.MIGRATION_11_12).use { reopened ->
                assertEquals(1L, RoomEvidence.inspect(reopened) { _, _ -> }.counts["song_engagements"])
            }
        }
    }
}
