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
}
