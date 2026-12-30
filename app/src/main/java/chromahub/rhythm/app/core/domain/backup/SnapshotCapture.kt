package chromahub.rhythm.app.core.domain.backup

import android.content.Context
import android.util.AtomicFile
import androidx.room.withTransaction
import chromahub.rhythm.app.BuildConfig
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.infrastructure.service.player.ListeningRecorder
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.stream.MalformedJsonException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.EOFException
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.util.UUID

private val signedUrl = Regex("""(?i)https?://[^" \s]*(?:@|[?&](?:api_key|apikey|token|access_token|password|p|t|X-Emby-Token)=)""")
internal val sensitiveKey = Regex("""(?i)(?:^|_)(?:token|secret|password|credential|session_key|api_key|is_authenticated|setup_complete|ready)(?:$|_)""")
internal fun containsCredentials(value: String) = signedUrl.containsMatchIn(value)

// Installation lineage lives outside Room and is never restored as local identity.
@Synchronized
internal fun snapshotSourceId(context: Context): String {
    val file = AtomicFile(File(context.noBackupFilesDir, "snapshot-source"))
    if (file.baseFile.exists()) return UUID.fromString(file.readFully().decodeToString()).toString()
    val id = UUID.randomUUID().toString()
    val out = file.startWrite()
    try {
        out.write(id.toByteArray())
        file.finishWrite(out)
    } catch (e: Exception) {
        file.failWrite(out)
        throw e
    }
    check(file.readFully().decodeToString() == id)
    return id
}

internal class SnapshotCapture(
    private val context: Context,
    private val database: RhythmDatabase
) {
    private val stores = SnapshotStores

    private fun preferences() = stores.preferences.associateWith { name ->
        context.getSharedPreferences(name, Context.MODE_PRIVATE).all.toSortedMap()
    }

    private fun preference(key: String, value: Any?): JsonObject = JsonObject().apply {
        addProperty("key", key)
        when (value) {
            is Int -> { addProperty("type", "Int"); addProperty("value", value) }
            is Long -> { addProperty("type", "Long"); addProperty("value", value) }
            is Boolean -> { addProperty("type", "Boolean"); addProperty("value", value) }
            is String -> { addProperty("type", "String"); addProperty("value", value) }
            is Float -> { addProperty("type", "FloatBits"); addProperty("value", value.toRawBits()) }
            is Set<*> -> {
                addProperty("type", "StringSet")
                add("value", JsonArray().apply { value.map { it as String }.sorted().forEach { add(it) } })
            }
            else -> error("Unsupported preference type")
        }
    }

    private fun attachments(): Map<String, File> {
        val files = sortedMapOf<String, File>()
        fun collect(name: String, file: File) {
            require(!Files.isSymbolicLink(file.toPath()))
            if (file.isDirectory) {
                require(name.count { it == '/' } < 16)
                for (child in checkNotNull(file.listFiles())) {
                    require(safeSegment(child.name))
                    collect("$name/${child.name}", child)
                }
            } else {
                require(file.isFile && files.size < 100_000)
                files[name] = file
            }
        }
        for (name in stores.attachments) {
            val parent = if (name.startsWith("files/")) context.filesDir else context.cacheDir
            val dir = File(parent, name.substringAfter('/'))
            if (!Files.notExists(dir.toPath())) {
                require(dir.isDirectory)
                collect(name, dir)
            }
        }
        return files
    }

    private fun historyCount(file: File): Long = try {
        countRecords(file.bufferedReader())
    } catch (_: MalformedJsonException) {
        -1
    } catch (_: EOFException) {
        -1
    } catch (_: IllegalStateException) {
        -1
    } catch (_: IllegalArgumentException) {
        -1
    }

    suspend fun capture(
        writer: ForkArchive.Writer,
        playback: PlaybackStatsRepository?,
        boundary: suspend () -> JsonObject?
    ): JsonObject {
        val source = snapshotSourceId(context)
        val files = attachments()
        val hashes = files.mapValues { it.value.sha256() }
        val absent = stores.optional.toMutableSet()
        val gaps = JsonArray().apply {
            add("external_media_and_documents_require_separate_copy")
            add("legacy_date_precision_unknown")
            add("legacy_mirror_coverage_unknown")
        }
        val manifest = JsonObject().apply {
            addProperty("version", 1)
            addProperty("sourceId", source)
            addProperty("build", BuildConfig.VERSION_NAME)
            addProperty("versionCode", BuildConfig.VERSION_CODE)
            addProperty("package", context.packageName)
            addProperty("historyPolicy", "legacy_observations")
            addProperty("shadowPolicy", 1)
            addProperty("listeningPolicy", chromahub.rhythm.app.features.local.data.database.LIVE_POLICY)
            add("referenceRoots", JsonObject().apply {
                addProperty("files", context.filesDir.absolutePath)
                addProperty("cache", context.cacheDir.absolutePath)
            })
            addProperty("pendingActions", "hold_for_review")
            addProperty("zone", playback?.zone?.id ?: installedRun(context)?.zone ?: ZoneId.systemDefault().id)
            add("gaps", gaps)
            add("excluded", JsonArray().apply {
                add("credentials_and_sessions")
                add("readiness_and_runtime_authority")
                add("installation_setup_runs_and_local_work")
                add("external_media_and_streaming_downloads")
                add("prior_exports_and_rollback_copies")
                add("derived_streaming_catalog_and_fetch_checkpoints")
            })
        }
        suspend fun pin(through: Long?) = database.withTransaction {
            val prefs = preferences()
            val checkpoint = boundary()
            val cutoff = through ?: System.currentTimeMillis()
            check(prefs == preferences()) { "Preferences changed at cutoff" }
            manifest.addProperty("cutoffMs", cutoff)
            if (checkpoint != null) {
                writer.entry(stores.BOUNDARY, cutoff) {
                    require(!containsCredentials(checkpoint.toString()))
                    it.write(checkpoint.toString().toByteArray())
                    1L
                }
                absent.remove(stores.BOUNDARY)
            }
            stores.verifyMerges(database.openHelper.readableDatabase)
            stores.verifyTagRescues(database.openHelper.readableDatabase) { hashes[it] }
            val inventory = RoomEvidence.export(database.openHelper.readableDatabase, writer)
            manifest.addProperty("roomVersion", inventory.version)
            manifest.addProperty("schema", inventory.identity)
            for ((store, values) in prefs) {
                writer.entry("prefs/$store", cutoff) { out ->
                    var count = 0L
                    for ((key, value) in values) {
                        if (store == "rhythm_preferences" && !AppSettings.portableKey(key)) continue
                        if (store in setOf("rhythm_preferences", "rhythm_user_preferences") &&
                            sensitiveKey.containsMatchIn(key)) continue
                        val line = preference(key, value).toString()
                        require(!containsCredentials(line)) { "Credential-bearing preference reference" }
                        out.write(line.toByteArray())
                        out.write(10)
                        count++
                    }
                    count
                }
            }
            val evidence = File(context.filesDir, "history_evidence")
            val originals = if (Files.notExists(evidence.toPath())) emptyList() else {
                require(!Files.isSymbolicLink(evidence.toPath()))
                checkNotNull(evidence.list()).sorted().map { "${stores.EVIDENCE}/$it" }
            }
            if (originals.isNotEmpty()) absent.remove(stores.EVIDENCE)
            for (name in stores.history + originals) {
                val file = File(context.filesDir, name.substringAfter('/'))
                if (Files.notExists(file.toPath())) continue
                require(file.isFile && !Files.isSymbolicLink(file.toPath()))
                val count = historyCount(file)
                if (count < 0) gaps.add("unparsed:$name")
                val entry = writer.entry(name, file.lastModified()) { output ->
                    file.inputStream().use { it.copyTo(output) }
                    count
                }
                if (name.startsWith("${stores.EVIDENCE}/")) check(file.name == "${entry.sha256}.json")
                absent.remove(name)
            }
        }
        playback?.activate()
        ListeningRecorder.withCutoff(database) { pin(it) }

        // Attachments can be large. Do not block playback during their transfer.
        // Verify the same bytes on both sides of the database cutoff.
        check(attachments() == files)
        for ((name, file) in files) {
            currentCoroutineContext().ensureActive()
            val entry = writer.entry(name, file.lastModified()) { output ->
                file.inputStream().use { it.copyTo(output) }
                1L
            }
            check(entry.sha256 == hashes.getValue(name)) { "Attachment changed during capture" }
            absent.remove(name.split('/', limit = 3).take(2).joinToString("/"))
        }
        manifest.add("absent", JsonArray().apply { absent.forEach { add(it) } })
        return manifest
    }
}
