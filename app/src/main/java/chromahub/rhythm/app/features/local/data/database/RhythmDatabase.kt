/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.features.local.data.database

import android.content.Context
import androidx.room.Database
import chromahub.rhythm.app.features.local.data.database.dao.WorkDao
import chromahub.rhythm.app.features.local.data.database.entity.RecordingWork
import chromahub.rhythm.app.features.local.data.database.entity.WorkEffect
import chromahub.rhythm.app.features.local.data.database.entity.WorkSubject
import chromahub.rhythm.app.features.local.data.database.entity.LyricPart
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import chromahub.rhythm.app.core.domain.backup.SnapshotStores
import chromahub.rhythm.app.features.local.data.database.dao.RecordingDao
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.features.local.data.database.entity.Recording
import chromahub.rhythm.app.features.local.data.database.entity.VolumeInventory
import chromahub.rhythm.app.features.local.data.database.dao.ArtistDao
import chromahub.rhythm.app.features.local.data.database.dao.AudioBookmarkDao
import chromahub.rhythm.app.features.local.data.database.dao.ListeningStatsDao
import chromahub.rhythm.app.features.local.data.database.dao.OfflineTrackDao
import chromahub.rhythm.app.features.local.data.database.dao.PendingScrobbleDao
import chromahub.rhythm.app.features.local.data.database.dao.PlaylistDao
import chromahub.rhythm.app.features.local.data.database.dao.SongArtistDao
import chromahub.rhythm.app.features.local.data.database.dao.SongDao
import chromahub.rhythm.app.features.local.data.database.dao.TransitionRuleDao
import chromahub.rhythm.app.features.local.data.database.entity.ArtistEntity
import chromahub.rhythm.app.features.local.data.database.entity.AudioBookmarkEntity
import chromahub.rhythm.app.features.local.data.database.entity.ImportEvidence
import chromahub.rhythm.app.features.local.data.database.entity.ListeningSpanEntity
import chromahub.rhythm.app.features.local.data.database.entity.OfflineTrackEntity
import chromahub.rhythm.app.features.local.data.database.entity.PendingScrobbleEntity
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistEntity
import chromahub.rhythm.app.features.local.data.database.entity.PlaylistSongEntity
import chromahub.rhythm.app.features.local.data.database.entity.SongArtistEntity
import chromahub.rhythm.app.features.local.data.database.entity.SongEngagementEntity
import chromahub.rhythm.app.features.local.data.database.entity.SongEntity
import chromahub.rhythm.app.features.local.data.database.entity.SongFtsEntity
import chromahub.rhythm.app.features.local.data.database.entity.TransitionRuleEntity

@Database(
    entities = [
        SongEntity::class,
        SongFtsEntity::class,
        ArtistEntity::class,
        SongArtistEntity::class,
        PlaylistEntity::class,
        PlaylistSongEntity::class,
        AudioBookmarkEntity::class,
        TransitionRuleEntity::class,
        ListeningSpanEntity::class,
        SongEngagementEntity::class,
        OfflineTrackEntity::class,
        PendingScrobbleEntity::class,
        ImportEvidence::class,
        Recording::class,
        AssetBinding::class,
        SavedLink::class,
        Favorite::class,
        PlaybackCheckpoint::class,
        RecordingWork::class,
        WorkSubject::class,
        WorkEffect::class,
        LyricPart::class,
        HistoryBatch::class,
        HistoryRow::class,
        HistoryOccurrence::class,
        HistoryInterval::class,
        HistoryBalance::class,
        HistoryDecision::class,
        CreditRevision::class, MetadataRevision::class, ReleaseFront::class,
        Listen::class,
        ListenDelta::class,
        PlaylistVersion::class, Deletion::class, Missing::class, ManagedDocument::class,
        LibraryLookup::class, VolumeInventory::class
    ],
    version = 20,
    exportSchema = true
)
abstract class RhythmDatabase : RoomDatabase() {
    abstract fun listeningDao(): ListeningDao
    abstract fun historyDao(): HistoryDao
    abstract fun lookups(): LookupDao
    abstract fun workDao(): WorkDao
    abstract fun savedStateDao(): SavedStateDao
    abstract fun recordingDao(): RecordingDao
    abstract fun songDao(): SongDao
    abstract fun artistDao(): ArtistDao
    abstract fun songArtistDao(): SongArtistDao
    abstract fun playlistState(): PlaylistState
    abstract fun playlistDao(): PlaylistDao
    abstract fun audioBookmarkDao(): AudioBookmarkDao
    abstract fun transitionRuleDao(): TransitionRuleDao
    abstract fun listeningStatsDao(): ListeningStatsDao
    abstract fun offlineTrackDao(): OfflineTrackDao
    abstract fun pendingScrobbleDao(): PendingScrobbleDao

    companion object {
        @Volatile
        private var INSTANCE: RhythmDatabase? = null

        // Migration from version 1 to 2: Add artist and song-artist tables
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Create artists table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `artists` (
                        `id` TEXT NOT NULL, 
                        `name` TEXT NOT NULL, 
                        `artworkUri` TEXT, 
                        `numberOfAlbums` INTEGER NOT NULL, 
                        `numberOfTracks` INTEGER NOT NULL, 
                        `groupByAlbumArtist` INTEGER NOT NULL, 
                        PRIMARY KEY(`id`)
                    )
                """)

                // Create song_artists table
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `song_artists` (
                        `songId` TEXT NOT NULL, 
                        `artistName` TEXT NOT NULL, 
                        `groupByAlbumArtist` INTEGER NOT NULL, 
                        PRIMARY KEY(`songId`, `artistName`, `groupByAlbumArtist`)
                    )
                """)
            }
        }

        // Migration from version 2 to 3: No schema changes, just version bump
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // No schema changes needed, just ensure tables exist
            }
        }

        // Migration from version 3 to 4: Switch from destructive to proper migrations
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // No schema changes, just preserve existing data
            }
        }

        // Migration from version 4 to 5: Persist multi-disc ordering metadata.
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE songs ADD COLUMN discNumber INTEGER NOT NULL DEFAULT 1")
            }
        }

        // Migration from version 5 to 6: Persist song-level modified timestamp.
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE songs ADD COLUMN dateModified INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE songs SET dateModified = dateAdded WHERE dateModified = 0")
            }
        }

        // Migration from version 6 to 7: Add path column to songs table
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE songs ADD COLUMN path TEXT")
            }
        }

        // Migration from version 7 to 8: Add playlists and playlist_songs tables
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `playlists` (
                        `id` TEXT NOT NULL, 
                        `name` TEXT NOT NULL, 
                        `dateCreated` INTEGER NOT NULL, 
                        `dateModified` INTEGER NOT NULL, 
                        `artworkUri` TEXT, 
                        PRIMARY KEY(`id`)
                    )
                """)
                db.execSQL("""
                    CREATE TABLE IF NOT EXISTS `playlist_songs` (
                        `playlistId` TEXT NOT NULL, 
                        `songId` TEXT NOT NULL, 
                        `orderIndex` INTEGER NOT NULL, 
                        PRIMARY KEY(`playlistId`, `songId`)
                    )
                """)
            }
        }

        // Migration from version 8 to 9: Fix dateAdded and dateModified timestamps stored in seconds instead of milliseconds
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("UPDATE songs SET dateAdded = dateAdded * 1000 WHERE dateAdded > 0 AND dateAdded < 100000000000")
                db.execSQL("UPDATE songs SET dateModified = dateModified * 1000 WHERE dateModified > 0 AND dateModified < 100000000000")
            }
        }

        // Migration from version 9 to 10: FTS4 search, playlist FK cascade + orphan cleanup,
        // query indexes, and bookmarks/transitions/listening-stats/offline/pending-scrobble tables.
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_albumId` ON `songs` (`albumId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_artist` ON `songs` (`artist`)")

                db.execSQL("DELETE FROM `playlist_songs` WHERE `playlistId` NOT IN (SELECT `id` FROM `playlists`)")
                db.execSQL("DELETE FROM `song_artists` WHERE `songId` NOT IN (SELECT `id` FROM `songs`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `playlist_songs_new` (
                        `playlistId` TEXT NOT NULL,
                        `songId` TEXT NOT NULL,
                        `orderIndex` INTEGER NOT NULL,
                        PRIMARY KEY(`playlistId`, `songId`),
                        FOREIGN KEY(`playlistId`) REFERENCES `playlists`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT OR REPLACE INTO `playlist_songs_new` (`playlistId`, `songId`, `orderIndex`)
                    SELECT `playlistId`, `songId`, `orderIndex` FROM `playlist_songs`
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE `playlist_songs`")
                db.execSQL("ALTER TABLE `playlist_songs_new` RENAME TO `playlist_songs`")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_songs_playlistId` ON `playlist_songs` (`playlistId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_playlist_songs_songId` ON `playlist_songs` (`songId`)")

                db.execSQL(
                    "CREATE VIRTUAL TABLE IF NOT EXISTS `songs_fts` USING FTS4(`title` TEXT NOT NULL, `artist` TEXT NOT NULL, `album` TEXT NOT NULL, `albumArtist` TEXT, `genre` TEXT, content=`songs`)"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `room_fts_content_sync_songs_fts_BEFORE_UPDATE` BEFORE UPDATE ON `songs` BEGIN DELETE FROM `songs_fts` WHERE `docid`=OLD.`rowid`; END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `room_fts_content_sync_songs_fts_BEFORE_DELETE` BEFORE DELETE ON `songs` BEGIN DELETE FROM `songs_fts` WHERE `docid`=OLD.`rowid`; END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `room_fts_content_sync_songs_fts_AFTER_UPDATE` AFTER UPDATE ON `songs` BEGIN INSERT INTO `songs_fts`(`docid`, `title`, `artist`, `album`, `albumArtist`, `genre`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`artist`, NEW.`album`, NEW.`albumArtist`, NEW.`genre`); END"
                )
                db.execSQL(
                    "CREATE TRIGGER IF NOT EXISTS `room_fts_content_sync_songs_fts_AFTER_INSERT` AFTER INSERT ON `songs` BEGIN INSERT INTO `songs_fts`(`docid`, `title`, `artist`, `album`, `albumArtist`, `genre`) VALUES (NEW.`rowid`, NEW.`title`, NEW.`artist`, NEW.`album`, NEW.`albumArtist`, NEW.`genre`); END"
                )
                db.execSQL("INSERT INTO `songs_fts`(`songs_fts`) VALUES('rebuild')")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `audio_bookmarks` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `songId` TEXT NOT NULL,
                        `songTitle` TEXT NOT NULL,
                        `positionMs` INTEGER NOT NULL,
                        `label` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_audio_bookmarks_songId` ON `audio_bookmarks` (`songId`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `transition_rules` (
                        `id` TEXT NOT NULL,
                        `scopeType` TEXT NOT NULL,
                        `scopeId` TEXT,
                        `fromSongId` TEXT,
                        `toSongId` TEXT,
                        `mode` TEXT NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `curveIn` TEXT NOT NULL,
                        `curveOut` TEXT NOT NULL,
                        `overlapPercent` REAL NOT NULL,
                        `bpmSync` INTEGER NOT NULL,
                        `harmonicMatch` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transition_rules_scopeType_scopeId` ON `transition_rules` (`scopeType`, `scopeId`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `listening_spans` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `songId` TEXT NOT NULL,
                        `songTitle` TEXT,
                        `artist` TEXT,
                        `album` TEXT,
                        `genre` TEXT,
                        `startedAtMs` INTEGER NOT NULL,
                        `endedAtMs` INTEGER NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `completed` INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_listening_spans_songId` ON `listening_spans` (`songId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_listening_spans_startedAtMs` ON `listening_spans` (`startedAtMs`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `song_engagements` (
                        `songId` TEXT NOT NULL,
                        `playCount` INTEGER NOT NULL,
                        `totalPlayDurationMs` INTEGER NOT NULL,
                        `lastPlayedAtMs` INTEGER NOT NULL,
                        `skipCount` INTEGER NOT NULL,
                        PRIMARY KEY(`songId`)
                    )
                    """.trimIndent()
                )

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `offline_tracks` (
                        `songId` TEXT NOT NULL,
                        `provider` TEXT NOT NULL,
                        `serverUrl` TEXT NOT NULL,
                        `localPath` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `artist` TEXT NOT NULL,
                        `album` TEXT NOT NULL,
                        `artworkPath` TEXT,
                        `fileSizeBytes` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `progress` REAL NOT NULL,
                        `downloadedAtMs` INTEGER NOT NULL,
                        `errorMessage` TEXT,
                        PRIMARY KEY(`songId`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_offline_tracks_status` ON `offline_tracks` (`status`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `pending_scrobbles` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `provider` TEXT NOT NULL,
                        `songId` TEXT NOT NULL,
                        `artist` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `album` TEXT NOT NULL,
                        `durationMs` INTEGER NOT NULL,
                        `playedAtMs` INTEGER NOT NULL,
                        `attemptCount` INTEGER NOT NULL,
                        `lastAttemptAtMs` INTEGER,
                        `lastError` TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_pending_scrobbles_provider_playedAtMs` ON `pending_scrobbles` (`provider`, `playedAtMs`)")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""
                    CREATE TABLE personal_evidence (
                        archive TEXT NOT NULL, store TEXT NOT NULL, sourceKey TEXT NOT NULL,
                        payload TEXT NOT NULL, PRIMARY KEY(archive, store, sourceKey)
                    )
                """.trimIndent())
            }
        }

        // The upstream v10 FK migration drops orphans. Inventory them before
        // taking that path from a pre-fork installation.
        val MIGRATION_9_11 = object : Migration(9, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_10_11.migrate(db)
                for ((table, missing) in mapOf(
                    "playlist_songs" to "playlistId NOT IN (SELECT id FROM playlists)",
                    "song_artists" to "songId NOT IN (SELECT id FROM songs)"
                )) {
                    db.query("SELECT rowid,* FROM $table WHERE $missing").use { rows ->
                        while (rows.moveToNext()) {
                            val data = org.json.JSONObject()
                            for (i in 1 until rows.columnCount) {
                                data.put(rows.getColumnName(i), if (rows.getType(i) == android.database.Cursor.FIELD_TYPE_INTEGER)
                                    rows.getLong(i) else rows.getString(i))
                            }
                            db.execSQL("INSERT INTO personal_evidence VALUES ('local-v9',?,?,?)",
                                arrayOf(table, rows.getString(0), data.toString()))
                        }
                    }
                }
                MIGRATION_9_10.migrate(db)
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Room leaves user_version and the source hash unchanged through
                // a chain. A future upstream v11 cannot stand in for fork v11.
                SnapshotStores.schemas[db.version]?.let { expected ->
                    db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                        check(it.moveToFirst() && it.getString(0) == expected) { "Unknown source schema" }
                    }
                }
                db.execSQL("""
                    CREATE TABLE personal_recordings (originalRaw INTEGER, originalMs INTEGER, dateSource TEXT NOT NULL,
                        status TEXT NOT NULL, revision INTEGER NOT NULL, metadataRevision INTEGER NOT NULL, id TEXT NOT
                        NULL, title TEXT NOT NULL, artist TEXT NOT NULL, album TEXT NOT NULL, albumId TEXT NOT NULL,
                        duration INTEGER NOT NULL, uri TEXT NOT NULL, artworkUri TEXT, trackNumber INTEGER NOT NULL,
                        year INTEGER NOT NULL, genre TEXT, dateAdded INTEGER NOT NULL, dateModified INTEGER NOT NULL,
                        albumArtist TEXT, bitrate INTEGER, sampleRate INTEGER, channels INTEGER, codec TEXT, discNumber
                        INTEGER NOT NULL, path TEXT, PRIMARY KEY(id))
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE personal_bindings (recordingId TEXT NOT NULL, version INTEGER NOT NULL, validFrom
                        INTEGER NOT NULL, validUntil INTEGER, active INTEGER, installation TEXT NOT NULL, namespace TEXT
                        NOT NULL, volume TEXT NOT NULL, epoch TEXT NOT NULL, alias TEXT NOT NULL, locator TEXT NOT NULL,
                        path TEXT, generationAdded INTEGER, generationModified INTEGER, size INTEGER NOT NULL,
                        modifiedMs INTEGER NOT NULL, rawAdded INTEGER, fileKey TEXT, sha256 TEXT NOT NULL, PRIMARY
                        KEY(recordingId, version), FOREIGN KEY(recordingId) REFERENCES personal_recordings(id) ON UPDATE
                        NO ACTION ON DELETE RESTRICT )
                """.trimIndent())
                db.execSQL("""
                    CREATE UNIQUE INDEX index_personal_bindings_recordingId_active ON personal_bindings (recordingId,
                        active)
                """.trimIndent())
                db.execSQL("""
                    CREATE UNIQUE INDEX index_personal_bindings_installation_volume_fileKey_active ON
                        personal_bindings (installation, volume, fileKey, active)
                """.trimIndent())
                db.execSQL("""
                    CREATE UNIQUE INDEX index_personal_bindings_installation_namespace_volume_locator_active ON
                        personal_bindings (installation, namespace, volume, locator, active)
                """.trimIndent())
                db.execSQL("""
                    CREATE UNIQUE INDEX index_personal_bindings_installation_namespace_volume_epoch_alias_active ON
                        personal_bindings (installation, namespace, volume, epoch, alias, active)
                """.trimIndent())
                db.execSQL("""
                    CREATE INDEX index_personal_bindings_sha256 ON personal_bindings (sha256)
                """.trimIndent())
                db.execSQL("""
                    CREATE TABLE personal_inventory (volume TEXT NOT NULL, epoch TEXT NOT NULL, generation INTEGER,
                        rawCount INTEGER NOT NULL, eligibleCount INTEGER NOT NULL, scannedAt INTEGER NOT NULL, PRIMARY
                        KEY(volume))
                """.trimIndent())
                seedLegacyRecordings(db)
            }
        }

        // The old cache combined provider times, guesses and wall-clock fallbacks.
        // Retain its raw evidence without asserting either date or file continuity.
        internal fun seedLegacyRecordings(db: SupportSQLiteDatabase) {
            val columns = """id,title,artist,album,albumId,duration,uri,artworkUri,trackNumber,year,
                genre,dateAdded,dateModified,albumArtist,bitrate,sampleRate,channels,codec,discNumber,path"""
            db.execSQL("""
                INSERT INTO personal_recordings
                    (originalRaw,originalMs,dateSource,status,revision,metadataRevision,$columns)
                SELECT dateAdded,NULL,'legacy','unresolved',1,1,$columns FROM songs
                WHERE (uri LIKE 'content://media/%' OR uri LIKE 'file://%')
                  AND instr(id,'::') = 0 AND id NOT IN (SELECT id FROM personal_recordings)
            """.trimIndent())
        }

        val MIGRATION_9_12 = object : Migration(9, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_9_11.migrate(db)
                MIGRATION_11_12.migrate(db)
            }
        }

        val MIGRATION_10_12 = object : Migration(10, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_10_11.migrate(db)
                MIGRATION_11_12.migrate(db)
            }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                if (db.version == 12) {
                    db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                        check(it.moveToFirst() && it.getString(0) == SnapshotStores.schemas[12])
                    }
                }
                db.execSQL("""CREATE TABLE personal_links (source TEXT NOT NULL, ordinal INTEGER NOT NULL,
                    songId TEXT, original TEXT NOT NULL, PRIMARY KEY(source, ordinal))""")
                db.execSQL("""CREATE TABLE personal_favorites (songId TEXT NOT NULL PRIMARY KEY,
                    ordinal INTEGER NOT NULL)""")
                db.execSQL("""CREATE TABLE personal_checkpoint (slot INTEGER NOT NULL PRIMARY KEY,
                    revision INTEGER NOT NULL, epoch INTEGER NOT NULL, payload TEXT)""")
            }
        }

        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                if (db.version == 13) {
                    db.query("SELECT identity_hash FROM room_master_table WHERE id=42").use {
                        check(it.moveToFirst() && it.getString(0) == SnapshotStores.schemas[13])
                    }
                }
                db.execSQL("""CREATE TABLE personal_operations (id TEXT NOT NULL PRIMARY KEY,
                    kind TEXT NOT NULL, installation TEXT NOT NULL, generation TEXT NOT NULL,
                    state TEXT NOT NULL, consent TEXT, cancelled INTEGER NOT NULL)""")
                db.execSQL("CREATE INDEX index_personal_operations_state_kind ON personal_operations(state, kind)")
                db.execSQL("""CREATE TABLE personal_subjects (operation TEXT NOT NULL, subject TEXT NOT NULL,
                    revision INTEGER NOT NULL, metadataRevision INTEGER NOT NULL, binding INTEGER NOT NULL,
                    reserved INTEGER, PRIMARY KEY(operation, subject),
                    FOREIGN KEY(operation) REFERENCES personal_operations(id))""")
                db.execSQL("""CREATE UNIQUE INDEX index_personal_subjects_subject_reserved
                    ON personal_subjects(subject, reserved)""")
                db.execSQL("""CREATE TABLE personal_effects (operation TEXT NOT NULL, name TEXT NOT NULL,
                    expected TEXT NOT NULL, state TEXT NOT NULL, attempts INTEGER NOT NULL, observed TEXT,
                    PRIMARY KEY(operation, name), FOREIGN KEY(operation) REFERENCES personal_operations(id))""")
                db.execSQL("""CREATE TABLE personal_lyrics (recordingId TEXT NOT NULL, revision INTEGER NOT NULL,
                    part INTEGER NOT NULL, timing TEXT NOT NULL, offsetMs INTEGER NOT NULL, digest TEXT NOT NULL,
                    payload TEXT NOT NULL, PRIMARY KEY(recordingId, revision, part),
                    FOREIGN KEY(recordingId) REFERENCES personal_recordings(id))""")
            }
        }

        val MIGRATION_14_15: Migration = historyMigration
        val MIGRATION_15_16: Migration = listeningMigration
        val MIGRATION_16_17: Migration = creditMigration
        val MIGRATION_17_18: Migration = playlistMigration
        val MIGRATION_18_19: Migration = metadataMigration
        val MIGRATION_19_20: Migration = lookupMigration

        fun getInstance(context: Context): RhythmDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: openLibrary(context).also { INSTANCE = it }
            }
        }

        internal fun openLibrary(context: Context) = Room.databaseBuilder(
            context.applicationContext,
            RhythmDatabase::class.java,
            context.applicationContext.getDatabasePath("rhythm_database").absolutePath
        )
            .addMigrations(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_9_11,
                MIGRATION_9_12,
                MIGRATION_10_12,
                MIGRATION_11_12,
                MIGRATION_12_13,
                MIGRATION_13_14,
                MIGRATION_14_15,
                MIGRATION_15_16,
                MIGRATION_16_17,
                MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20
            )
            .build()
    }
}
