package chromahub.rhythm.app

import android.content.ContentValues
import android.content.ContextWrapper
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.system.Os
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.core.domain.backup.*
import chromahub.rhythm.app.core.domain.scan.*
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.*
import chromahub.rhythm.app.features.local.data.repository.LyricsRepositoryDelegate
import chromahub.rhythm.app.infrastructure.service.player.AudioLeases
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.model.LyricsData
import chromahub.rhythm.app.shared.data.model.MediaScanMode
import chromahub.rhythm.app.util.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class TagWriteAndroidTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext
    @get:Rule val temp = TemporaryFolder(app.cacheDir)
    private val prefs = mutableSetOf<String>()
    private fun scope(prefix: String) = object : ContextWrapper(app) {
        override fun getApplicationContext() = this
        override fun getFilesDir() = temp.root.resolve("${prefix}files").apply { mkdirs() }
        override fun getCacheDir() = temp.root.resolve("${prefix}cache").apply { mkdirs() }
        override fun getDatabasePath(name: String) = temp.root.resolve(prefix + name)
        override fun getNoBackupFilesDir() = temp.root.resolve("${prefix}private").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) =
            super.getSharedPreferences("${temp.root.name}_$prefix$name".also { prefs.add(it) }, mode)
    }

    // Add comments and padding around the existing CC0 sweep without moving or changing any frames during the test.
    private fun sweep(): ByteArray {
        val source = instrumentation.context.assets.open("sweeps/44100.flac").use { it.readBytes() }
        val comments = listOf("TITLE=before", "ALBUM=unchanged", "ARTIST=الف", "ARTIST=Artist",
            "MUSICBRAINZ_TRACKID=original", "REPLAYGAIN_TRACK_GAIN=-1.2 dB", "LYRICS=[offset:217]",
            "EXTRA=" + "x".repeat(5000))
        val buffer = ByteBuffer.allocate(source.size + 16384)
        buffer.put(source, 0, 42)
        val fields = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        fields.putInt(0).putInt(comments.size)
        for (field in comments) {
            val bytes = field.toByteArray()
            fields.putInt(bytes.size).put(bytes)
        }
        buffer.putInt((4 shl 24) or fields.position()).put(fields.array(), 0, fields.position())
        buffer.putInt((129 shl 24) or 8192).put(ByteArray(8192))
        buffer.put(source, 100, source.size - 100)
        return buffer.array().copyOf(buffer.position())
    }

    private val title = "آهنگِ نیم‌فاصله"
    private val id = "local_tags"
    private val tree = Uri.parse("content://fixture/folder")
    private val selected = setOf("TITLE")

    private suspend fun seed(db: RhythmDatabase, settings: AppSettings, asset: AssetEvidence) {
        val song = SongEntity(id, "before", "Artist", "unchanged", "one", 12000, asset.locator,
            null, 1, 2022, null, 1, asset.modifiedMs, null, null, null, null, "FLAC", path = asset.path)
        db.songDao().upsertAll(listOf(song))
        db.recordingDao().insert(listOf(Recording(song, 1, 1, "test", "active", 1, 1)))
        db.recordingDao().bind(listOf(AssetBinding(id, 1, asset, 1, null, true)))
        RecordingJournal(db, asset.installation).catalog(settings, song, song.copy(title = title, album = "catalog"))
    }

    private fun fixture(block: suspend (android.content.Context, RhythmDatabase, AppSettings, LocalTarget) -> Unit) =
        runBlocking {
            val context = scope("local")
            val db = RhythmDatabase.openLibrary(context)
            try {
                val settings = AppSettings(context, setup = true)
                val target = LocalTarget(context)
                seed(db, settings, target.asset)
                block(context, db, settings, target)
            } finally {
                db.close()
                prefs.forEach(app::deleteSharedPreferences)
            }
        }

    private inner class LocalTarget(context: android.content.Context) : TagTarget(context) {
        val file = temp.newFile("example.flac").apply { writeBytes(sweep()) }
        val side = temp.newFile("example.lrc").apply { writeText("[offset:217]\n[00:01.00]نمونه") }
        private val stat = Os.stat(file.path)
        val asset = AssetEvidence(snapshotSourceId(context), "media", "external_primary", "epoch", "7",
            "content://media/external_primary/audio/media/7", file.path, 2, 3, file.length(), 1, 1,
            "${stat.st_dev}:${stat.st_ino}", file.sha256())
        var space = Long.MAX_VALUE
        var revoked = false
        var unavailable = false
        var replacement: File? = null
        var pipe = false
        var writes = 0
        var permission: SecurityException? = null
        override fun freeSpace() = space
        override fun version(asset: AssetEvidence): AssetEvidence {
            check(!unavailable)
            return asset
        }
        override fun open(asset: AssetEvidence, mode: String): ParcelFileDescriptor {
            if (mode == "rw") {
                permission?.let { throw it }
                if (revoked) throw SecurityException()
                writes++
                if (pipe) return ParcelFileDescriptor.createPipe().also { it[1].close() }[0]
                return ParcelFileDescriptor.open(replacement ?: file, ParcelFileDescriptor.MODE_READ_WRITE)
            }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun sidecars(asset: AssetEvidence, tree: Uri, custom: String?, directory: File?): Map<String, String> {
            check(tree == this@TagWriteAndroidTest.tree)
            val digest = side.sha256()
            if (directory != null) copyVerified(side, directory.resolve("side-0"), digest)
            return mapOf(side.name to digest)
        }
    }

    @Test fun interruptedWriteAndUndoRecoverWithoutReissuingConsentOrChangingListening() =
        fixture { context, db, settings, target ->
            val writer = SongMetadataWriteBack(context, db, settings, target)
            val lyrics = LyricsRepositoryDelegate(context, db)
            val edited = lyrics.save(id, "edited", LyricsData("edited", "[00:00]edited"), 217)
            val history = File(context.filesDir, "playback_history.json")
            history.writeText((1..40).joinToString(",", "[", "]") { i ->
                """{"songId":"$id","timestamp":${1700000000000L + i * 200000L},"durationMs":180000,"songTitle":"Raw"}"""
            })
            checkHistory(context, db, 1700010000000L, "UTC")
            chromahub.rhythm.app.shared.data.repository.HistoryIndex(db).activate(context, java.time.ZoneId.of("UTC"), 1700010000000L)
            val facts = db.historyDao().occurrences("cutover")
            assertEquals(40, facts.size)
            val intervals = db.historyDao().intervals("cutover")
            assertEquals(7200000L, intervals.sumOf { it.declaredMs ?: 0L })
            val key = target.asset.sha256
            val original = target.file.readBytes()
            val steps = listOf("original", "sidecars", "restore-proof", "reparsed", "reserved", "durable",
                "intent", "validated", "patch", "synced", "closed", "readback", "committed")
            for (undo in listOf(false, true)) {
                for (point in if (undo) steps.drop(6) else steps) {
                    val view = checkNotNull(writer.preview(id))
                    assertEquals(mapOf("TITLE" to title, "ALBUM" to "catalog"), view.fields)
                    val killed = SongMetadataWriteBack(context, db, settings, target) { if (it == point) error(point) }
                    if (undo) writer.publish(view, tree, selected)
                    val error = runCatching {
                        if (undo) killed.restore(checkNotNull(writer.preview(id)), tree)
                        else killed.publish(view, tree, selected)
                    }.exceptionOrNull()
                    assertEquals(point, error?.message)
                    val before = target.writes
                    val reopened = RhythmDatabase.openLibrary(context)
                    try {
                        val restarted = SongMetadataWriteBack(context, reopened, settings, target)
                        repeat(2) { restarted.recover() }
                        assertEquals(before, target.writes)
                        val pending = restarted.preview(id)
                        if (pending?.work?.state in listOf("running", "verified")) {
                            if (pending?.work?.state == "verified") {
                                assertEquals(listOf(title), FlacTags.read(target.file).values("TITLE"))
                                assertEquals(listOf("unchanged"), FlacTags.read(target.file).values("ALBUM"))
                                assertEquals(edited, lyrics.read(id))
                            }
                            restarted.restore(checkNotNull(pending), tree)
                        }
                        assertArrayEquals(original, target.file.readBytes())
                        val restored = restarted.preview(id)
                        if (restored?.work != null) {
                            assertEquals("restored", restored.work.state)
                            val rescue = context.filesDir.resolve("tag_rescue/${restored.work.id}")
                            assertEquals(key, rescue.resolve("original.flac").sha256())
                            assertEquals(target.side.sha256(), rescue.resolve("side-0").sha256())
                            restarted.dispose(restored)
                            assertFalse(rescue.exists())
                        }
                    } finally { reopened.close() }
                    assertEquals(edited, lyrics.read(id))
                    assertEquals(facts, db.historyDao().occurrences("cutover"))
                    assertEquals(intervals, db.historyDao().intervals("cutover"))
                    assertEquals(1L, db.recordingDao().recording(id)!!.originalMs)
                    val current = db.recordingDao().recording(id)!!.song
                    if (writer.preview(id) == null) {
                        val journal = RecordingJournal(db, target.asset.installation)
                        journal.catalog(settings, current, current.copy(title = "before", album = "unchanged"))
                        journal.catalog(settings, current.copy(title = "before", album = "unchanged"), current)
                    }
                }
            }
            val fresh = checkNotNull(db.reviewTarget(context, id))
            assertTrue(db.undoReview(context, settings, fresh))
            assertEquals("before", db.recordingDao().recording(id)!!.song.title)
            assertEquals(facts, db.historyDao().occurrences("cutover"))
        }

    @Test fun delayedConsentWrongProviderRevocationAliasPreloadAndDiskFailureDoNotWrite() =
        fixture { context, db, settings, target ->
            val writer = SongMetadataWriteBack(context, db, settings, target)
            val before = checkNotNull(writer.preview(id))
            val original = target.file.readBytes()
            for (unsafe in listOf(before.live.copy(namespace = "file"), before.live.copy(size = -1),
                before.live.copy(locator = "content://com.android.externalstorage.documents/document/foo"),
                before.live.copy(volume = "external"), before.live.copy(path = "/file.ogg"),
                before.live.copy(path = "/file.mp3"), before.live.copy(path = "/file.m4a"))) assertFalse(unsafe.qualified())
            target.space = 1
            assertTrue(runCatching { writer.publish(before, tree, selected) }.isFailure)
            target.space = Long.MAX_VALUE
            target.file.appendText("edited elsewhere")
            assertTrue(runCatching { writer.publish(before, tree, selected) }.isFailure)
            target.file.writeBytes(original)
            val alias = temp.newFile("alias").apply { writeBytes(original) }
            for (fault in listOf("revoked", "alias", "pipe", "preload", "unmounted", "sidecar",
                "late-space", "late-grant", "late-sidecar")) {
                val faulty = SongMetadataWriteBack(context, db, settings, target) { step ->
                    if (step == "validated") when (fault) {
                        "late-space" -> target.space = 0
                        "late-grant" -> target.revoked = true
                        "late-sidecar" -> target.side.appendText("late")
                    }
                    if (step == "intent") when (fault) {
                        "revoked" -> target.revoked = true
                        "alias" -> target.replacement = alias
                        "pipe" -> target.pipe = true
                        "unmounted" -> target.unavailable = true
                        "sidecar" -> target.side.appendText("changed")
                    }
                }
                if (fault == "preload") withContext(Dispatchers.Main) { AudioLeases.register(target) { _, _ -> true } }
                try {
                    assertTrue(fault, runCatching { faulty.publish(before, tree, selected) }.isFailure)
                } finally {
                    withContext(Dispatchers.Main) { AudioLeases.release(target) }
                }
                target.space = Long.MAX_VALUE
                target.revoked = false
                target.unavailable = false
                target.pipe = false
                target.replacement = null
                writer.recover()
                val result = checkNotNull(writer.preview(id))
                assertEquals("restored", result.work?.state)
                writer.dispose(result)
                assertArrayEquals(original, target.file.readBytes())
                assertArrayEquals(original, alias.readBytes())
            }
            val record = before.record.song
            RecordingJournal(db, before.live.installation).catalog(settings, record, record.copy(title = "later"))
            assertTrue(runCatching { writer.publish(before, tree, selected) }.isFailure)
            assertArrayEquals(original, target.file.readBytes())
        }

    private suspend fun chooseFolder(name: String, activity: ActivityScenario<ComponentActivity>): Uri {
        val automation = instrumentation.uiAutomation
        val folder = "primary:Music/$name"
        val authority = "com.android.externalstorage.documents"
        val result = CompletableDeferred<Uri?>()
        run {
            activity.onActivity {
                it.activityResultRegistry.register("tags", ActivityResultContracts.OpenDocumentTree()) { uri ->
                    result.complete(uri)
                }.launch(DocumentsContract.buildDocumentUri(authority, folder))
            }
            suspend fun click(label: String) {
                repeat(60) {
                    val root = automation.rootInActiveWindow
                    if (root != null && root.packageName.toString().endsWith(".documentsui") &&
                        root.findAccessibilityNodeInfosByText(name).isNotEmpty()) {
                        val button = root.findAccessibilityNodeInfosByText(label).firstOrNull {
                            it.isEnabled && it.isClickable && it.text.toString().equals(label, true)
                        }
                        if (button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
                    }
                    delay(150)
                }
                error("Could not select synthetic folder for $label")
            }
            click("Use this folder")
            click("Allow")
            val uri = checkNotNull(withTimeout(5000) { result.await() })
            check(uri == DocumentsContract.buildTreeDocumentUri(authority, folder))
            return uri
        }
    }

    @Test fun primaryMediaStoreAndDocumentSidecar() = runBlocking {
        val automation = instrumentation.uiAutomation
        fun property(key: String) = ParcelFileDescriptor.AutoCloseInputStream(
            automation.executeShellCommand("getprop $key")).bufferedReader().use { it.readText().trim() }
        check(Build.VERSION.SDK_INT == 35 && property("ro.boot.qemu") == "1" &&
            property("ro.boot.qemu.avd_name") == "Rhythm_API_35")
        val context = scope("media")
        val resolver = context.contentResolver
        val folder = "RhythmTag${System.nanoTime()}"
        val volume = "external_primary"
        val uri = checkNotNull(resolver.insert(MediaStore.Audio.Media.getContentUri(volume), ContentValues().apply {
            put("_display_name", "example.flac")
            put("mime_type", "audio/flac")
            put("relative_path", "Music/$folder/")
            put("is_pending", 1)
        }))
        val db = RhythmDatabase.openLibrary(context)
        val activity = ActivityScenario.launch(ComponentActivity::class.java)
        var side: Uri? = null
        try {
            val source = sweep()
            resolver.openOutputStream(uri)!!.use { it.write(source) }
            check(resolver.update(uri, ContentValues().apply { put("is_pending", 0) }, null, null) == 1)
            val grant = chooseFolder(folder, activity)
            val document = DocumentsContract.buildDocumentUriUsingTree(grant, DocumentsContract.getTreeDocumentId(grant))
            side = checkNotNull(DocumentsContract.createDocument(resolver, document, "text/plain", "example.lrc"))
            resolver.openOutputStream(side)!!.use { it.write("[offset:217]".toByteArray()) }
            val settings = AppSettings(context, setup = true)
            val inventory = MediaInventory(context)
            val (digest, key) = inventory.fingerprint(uri, source.size.toLong())
            val columns = arrayOf("_data", "generation_added", "generation_modified", "date_modified")
            val asset = checkNotNull(resolver.query(uri, columns, null, null, null)).use {
                check(it.moveToFirst())
                AssetEvidence(snapshotSourceId(context), "media", volume, MediaStore.getVersion(context, volume),
                    uri.lastPathSegment!!, uri.toString(), it.getString(0), it.getLong(1), it.getLong(2),
                    source.size.toLong(), it.getLong(3) * 1000, 1, key, digest)
            }
            seed(db, settings, asset)
            val writer = SongMetadataWriteBack(context, db, settings)
            val preview = checkNotNull(writer.preview(id))
            assertNull(writer.permission(preview))
            val song = preview.record.song
            suspend fun lookups() = db.enrollLookups(settings, listOf(song),
                mapOf(id to db.recordingDao().binding(id)!!), mapOf(id to ""), false)
            lookups()
            val before = db.lookups().rows(id)
            writer.publish(preview, grant, setOf("TITLE", "ALBUM"))
            lookups()
            assertEquals(before, db.lookups().rows(id))
            assertEquals(title, android.media.MediaMetadataRetriever().use {
                it.setDataSource(context, uri)
                assertEquals("catalog", it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_ALBUM))
                it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_TITLE)
            })
            delay(1500)
            val saved = checkNotNull(writer.preview(id))
            assertEquals("verified", saved.work!!.state)
            assertTrue(context.filesDir.resolve("tag_rescue/${saved.work.id}/side-0").isFile)
            val savedId = db.recordingDao().binding(id)!!.version
            assertNotNull(CurrentAsset(context, db).resolve(id, savedId))
            writer.restore(saved, grant)
            delay(1200)
            assertArrayEquals(source, resolver.openInputStream(uri)!!.use { it.readBytes() })
            assertEquals("[offset:217]", resolver.openInputStream(side)!!.bufferedReader().use { it.readText() })
            writer.dispose(checkNotNull(writer.preview(id)))
        } finally {
            db.close()
            resolver.delete(uri, null, null)
            side?.let { DocumentsContract.deleteDocument(resolver, it) }
            activity.close()
            prefs.forEach(app::deleteSharedPreferences)
        }
    }

    @Test fun repeatedSelfWriteScansPreserveCatalogIdentityAndLookupInputs() = fixture { context, db, settings, target ->
        val writer = SongMetadataWriteBack(context, db, settings, target)
        val preview = writer.preview(id)!!
        val song = preview.record.song
        db.enrollLookups(settings, listOf(song), mapOf(id to preview.binding),
            mapOf(id to settings.sidecars(song)), false)
        val before = db.lookups().rows(id)
        writer.publish(preview, tree, preview.fields.keys)
        val published = db.recordingDao().binding(id)!!
        val scope = ScanScope(MediaScanMode.BLACKLIST, emptyList(), emptySet(), emptyList(), emptySet(), false, null, 0)
        val report = ScanReport(scope, emptyList(), emptyList(), true)
        val candidate = Candidate(song.copy(albumId = "new-provider-id"), published.asset)
        repeat(2) {
            val result = db.publishInventory(settings, mapOf(id to song), report, listOf(candidate), false, "self")
            assertEquals(listOf(song), result.songs)
            assertEquals(published, db.recordingDao().binding(id))
            assertEquals(before, db.lookups().rows(id))
        }
        writer.restore(writer.preview(id)!!, tree)
        assertEquals(preview.live.sha256, target.file.sha256())
    }

    @Test fun snapshotRequiresVerifiedRescueAndHoldsRestoredWrites() = fixture { context, db, settings, target ->
        val writer = SongMetadataWriteBack(context, db, settings, target)
        val stopped = SongMetadataWriteBack(context, db, settings, target) { if (it == "intent") error("stop") }
        assertTrue(runCatching { stopped.publish(writer.preview(id)!!, tree, selected) }.isFailure)
        val row = db.workDao().interruptedTags(target.asset.installation).single()
        suspend fun export() = ForkArchive.publish(temp.root, "fixture") {
            SnapshotCapture(context, db).capture(it, null) { null }
        }
        val archive = export()
        val targetContext = scope("restore")
        check(RestoreSession.directory(targetContext).mkdir())
        val blank = RhythmDatabase.openLibrary(targetContext)
        try {
            RestoreSession(targetContext, blank).use { session ->
                repeat(2) { archive.file.inputStream().use { session.restore(it, "fixture") } }
                session.selected { restored, room ->
                    assertEquals("held", room.workDao().work(row.id)!!.state)
                    assertNull(room.workDao().owner(id))
                    assertNull(room.workDao().work(row.id)!!.consent)
                    val dir = restored.filesDir.resolve("tag_rescue/${row.id}")
                    assertEquals(target.file.sha256(), dir.resolve("original.flac").sha256())
                    assertEquals(target.side.sha256(), dir.resolve("side-0").sha256())
                    SongMetadataWriteBack(restored, room, settings, target).recover()
                    assertEquals(0, target.writes)
                }
            }
        } finally {
            blank.close()
        }
        context.filesDir.resolve("tag_rescue/${row.id}/side-0").appendText("corruption")
        assertTrue(runCatching { export() }.isFailure)
    }

    @Test fun readbackConflictCannotAuthorizeUndoOrDisposal() = fixture { context, db, settings, target ->
        val writer = SongMetadataWriteBack(context, db, settings, target) { point ->
            if (point == "closed") java.io.RandomAccessFile(target.file, "rw").use {
                it.seek(it.length() - 1)
                it.write(0x35)
            }
        }
        val preview = writer.preview(id)!!
        assertTrue(runCatching { writer.publish(preview, tree, selected) }.isFailure)
        val conflict = target.file.sha256()
        writer.recover()
        val held = writer.preview(id)!!
        assertEquals("running", held.work!!.state)
        assertTrue(runCatching { writer.restore(held, tree) }.isFailure)
        assertTrue(runCatching { writer.dispose(held) }.isFailure)
        assertEquals(conflict, target.file.sha256())
        assertEquals(preview.live.sha256,
            context.filesDir.resolve("tag_rescue/${held.work.id}/original.flac").sha256())
    }

    @Test fun fileCollectionAliasesAndLatePreloadsBlockPublication() = fixture { context, db, settings, target ->
        val item = androidx.media3.common.MediaItem.fromUri("content://media/external_primary/file/7")
        assertTrue(AudioLeases.matches(item, id, target.asset.locator))
        val writer = SongMetadataWriteBack(context, db, settings, target) { step ->
            if (step == "validated") instrumentation.runOnMainSync {
                AudioLeases.register(target) { key, uri -> AudioLeases.matches(item, key, uri) }
            }
        }
        try {
            val preview = writer.preview(id)!!
            assertTrue(runCatching { writer.publish(preview, tree, selected) }.isFailure)
            assertEquals(preview.live.sha256, target.file.sha256())
        } finally {
            withContext(Dispatchers.Main) { AudioLeases.release(target) }
        }
    }

    @Test fun alternatingExternalChangesAreNotAnInterruptedPatch() = fixture { context, db, settings, target ->
        val original = target.file.readBytes()
        val writer = SongMetadataWriteBack(context, db, settings, target) { step ->
            if (step == "closed") {
                val staged = target.file.readBytes()
                val changed = staged.indices.filter { original[it] != staged[it] }
                staged[changed[1]] = original[changed[1]]
                target.file.writeBytes(staged)
                error("interrupted")
            }
        }
        val preview = writer.preview(id)!!
        assertTrue(runCatching { writer.publish(preview, tree, selected) }.isFailure)
        val conflict = target.file.readBytes()
        val recovery = SongMetadataWriteBack(context, db, settings, target)
        assertTrue(runCatching { recovery.restore(recovery.preview(id)!!, tree) }.isFailure)
        assertArrayEquals(conflict, target.file.readBytes())
    }

    @Test fun api29RecoverableGrantRequiresExactRetryAndActualReadback() = fixture { context, db, settings, target ->
        val intent = android.app.PendingIntent.getActivity(context, 1, android.content.Intent(context, ComponentActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE)
        val action = android.app.RemoteAction(android.graphics.drawable.Icon.createWithResource(context,
            android.R.drawable.ic_dialog_info), "Allow", "Allow", intent)
        target.permission = android.app.RecoverableSecurityException(SecurityException(), "fixture", action)
        val writer = SongMetadataWriteBack(context, db, settings, target)
        val preview = writer.preview(id)!!
        assertEquals(intent.intentSender, writer.permission(preview))
        assertEquals(0, target.writes)
        assertNull(writer.preview(id)!!.work)
        target.permission = null
        writer.publish(preview, tree, selected)
        assertEquals(1, target.writes)
        assertEquals("verified", writer.preview(id)!!.work?.state)
        assertEquals(listOf(title), FlacTags.read(target.file).values("TITLE"))
        writer.restore(writer.preview(id)!!, tree)
        val restored = writer.preview(id)!!
        val killed = SongMetadataWriteBack(context, db, settings, target) { if (it == "disposing") error("stop") }
        assertTrue(runCatching { killed.dispose(restored) }.isFailure)
        writer.recover()
        assertEquals("disposed", db.workDao().work(restored.work!!.id)!!.state)
        assertEquals(2, target.writes)
        intent.cancel()
    }

    @Test fun displayArtworkCannotBlockOrLeakIntoTextOnlyBatchEdits() = fixture { _, db, settings, target ->
        val row = db.recordingDao().recording(id)!!.song
        val display = row.copy(artworkUri = "content://fixture/preview")
        val journal = RecordingJournal(db, target.asset.installation)
        journal.catalog(settings, display, display.copy(album = "ویرایش"))
        assertEquals(row.copy(album = "ویرایش"), db.recordingDao().recording(id)!!.song)
        assertEquals("verified", db.workDao().work("catalog/$id/3")?.state)
        assertTrue(runCatching { journal.catalog(settings, display, display.copy(artist = "stale")) }.isFailure)
        assertEquals(0, target.writes)
    }

    @Test fun realOtherContainersAndWrongMagicNeverBecomeWritable() = fixture { context, db, settings, target ->
        val mp3 = ByteArray(417 * 24)
        repeat(24) { byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0x90.toByte(), 0x64).copyInto(mp3, it * 417) }
        val m4a = instrumentation.context.assets.open("sweeps/44100.m4a").use { it.readBytes() }
        // One Opus stream with silent 20 ms frames.
        fun page(index: Int, flags: Int, granule: Long, packet: ByteArray): ByteArray {
            val buffer = ByteBuffer.allocate(28 + packet.size).order(ByteOrder.LITTLE_ENDIAN)
            buffer.put("OggS".toByteArray()).put(0).put(flags.toByte()).putLong(granule)
                .putInt(1).putInt(index).putInt(0).put(1).put(packet.size.toByte()).put(packet)
            var crc = 0
            for (byte in buffer.array()) {
                crc = crc xor (byte.toInt() shl 24)
                repeat(8) { crc = (crc shl 1) xor (if (crc < 0) 0x04c11db7 else 0) }
            }
            return buffer.putInt(22, crc).array()
        }
        val head = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN).put("OpusHead".toByteArray())
            .put(1).put(1).putShort(0).putInt(48000).putShort(0).put(0).array()
        val ogg = page(0, 2, 0, head) + page(1, 0, 0, "OpusTags".toByteArray() + ByteArray(8)) +
            page(2, 0, 960, byteArrayOf(-8, -1, -2)) + page(3, 4, 1920, byteArrayOf(-8, -1, -2))
        for ((mime, bytes) in listOf("audio/mpeg" to mp3, "audio/mp4a-latm" to m4a, "audio/opus" to ogg)) {
            val file = temp.newFile().apply { writeBytes(bytes) }
            val reader = android.media.MediaExtractor()
            try {
                reader.setDataSource(file.path)
                assertEquals(mime, reader.getTrackFormat(0).getString("mime"))
            } finally {
                reader.release()
            }
            assertTrue(runCatching { FlacTags.read(file) }.isFailure)
        }
        target.file.writeBytes(m4a.copyOf(target.asset.size.toInt()))
        assertTrue(runCatching { SongMetadataWriteBack(context, db, settings, target).preview(id) }.isFailure)
        assertEquals(0, target.writes)
    }
}
