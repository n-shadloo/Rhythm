package chromahub.rhythm.app.core.domain.scan

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.AtomicFile
import chromahub.rhythm.app.features.streaming.data.provider.KeystoreSecretBox
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.nativeaudio.NativeFingerprint
import chromahub.rhythm.app.util.DecodedAudio
import chromahub.rhythm.app.util.PcmAnalysis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.math.abs

internal class AudioFingerprint(val encoded: String, val durationMs: Long, val audio: DecodedAudio? = null) {
    val algorithm = NativeFingerprint.ALGORITHM
}

internal object LocalFingerprints {
    private val lock = Mutex()
    private val cache = LruCache<String, AudioFingerprint>(128)
    private val box = KeystoreSecretBox("rhythm_local_fingerprints_v1")

    suspend fun read(context: Context, song: Song): AudioFingerprint? = withContext(Dispatchers.IO) {
        val db = RhythmDatabase.getInstance(context)
        val binding = db.recordingDao().binding(song.id) ?: return@withContext null
        val result = read(song, binding, CurrentAsset(context, db)) {
            cached(context.noBackupFilesDir, binding.asset.sha256) ?: decodeFingerprint(context, song.uri)
        }
        // Publish only after the second asset check. Keep it out of portable snapshots.
        if (result != null) store(context.noBackupFilesDir, binding.asset.sha256, result)
        result
    }

    // Measurements are disposable and installation-local. The digest includes the
    // full file, so a path move or a second Refresh cannot trigger another decode.
    suspend fun measure(context: Context, db: RhythmDatabase, binding: AssetBinding): DecodedAudio? {
        val hash = binding.asset.sha256
        val root = context.noBackupFilesDir
        val name = "quality-v1-" + file(root, hash).baseFile.name
        val entry = AtomicFile(root.resolve("fingerprints").resolve(name))
        val gson = com.google.gson.Gson()
        val current = CurrentAsset(context, db)
        val id = binding.recordingId
        val song = checkNotNull(current.resolve(id, binding.version))
        val decoded = lock.withLock {
            if (entry.baseFile.isFile) {
                val value = box.decrypt(entry.readFully().decodeToString())
                check(value.startsWith("$name:"))
                return@withLock gson.fromJson(value.substringAfter(':'), DecodedAudio::class.java)
            }
            val audio = decodeFingerprint(context, song.uri, analyze = true, requireAccess = true)?.audio
            check(current.resolve(id, binding.version) == song)
            val encrypted = box.encrypt("$name:" + gson.toJson(audio))
            check(box.isEncrypted(encrypted))
            val stream = entry.startWrite()
            try {
                stream.write(encrypted.toByteArray())
                entry.finishWrite(stream)
            } catch (e: Exception) {
                entry.failWrite(stream)
                throw e
            }
            audio
        }
        if (decoded != null) store(root, hash, AudioFingerprint(decoded.fingerprint, decoded.durationMs))
        return decoded
    }

    private fun file(root: java.io.File, hash: String): AtomicFile {
        check(hash.matches(Regex("[a-f0-9]{64}")))
        return AtomicFile(root.resolve("fingerprints").resolve(NativeFingerprint.ALGORITHM + "-" + hash))
    }

    internal fun cached(root: java.io.File, hash: String): AudioFingerprint? {
        val file = file(root, hash)
        if (!file.baseFile.isFile) return null
        val stored = box.decrypt(file.readFully().decodeToString()).split(':', limit = 3)
        if (stored.size != 3 || stored[0] != file.baseFile.name) return null
        return AudioFingerprint(stored[2], stored[1].toLong())
    }

    internal suspend fun store(root: java.io.File, hash: String, decoded: AudioFingerprint) = lock.withLock {
        val file = file(root, hash)
        if (file.baseFile.isFile) return@withLock
        val encrypted = box.encrypt(listOf(file.baseFile.name, decoded.durationMs, decoded.encoded).joinToString(":"))
        check(box.isEncrypted(encrypted))
        val stream = file.startWrite()
        try {
            stream.write(encrypted.toByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    suspend fun read(
        song: Song,
        binding: AssetBinding,
        current: CurrentAsset,
        decode: suspend () -> AudioFingerprint?
    ): AudioFingerprint? = lock.withLock {
        suspend fun matches(): Boolean {
            val resolved = current.resolve(binding.recordingId, binding.version) ?: return false
            return resolved.id == song.id && resolved.uri == song.uri && resolved.path == song.path &&
                resolved.dateModified == song.dateModified
        }
        if (!matches()) return null
        val key = "${NativeFingerprint.ALGORITHM}:${binding.recordingId}:${binding.version}:${binding.asset.sha256}"
        cache.get(key)?.let { return it }
        val result = decode() ?: return null
        if (!matches()) return null
        cache.put(key, result)
        result
    }
}

private fun MediaFormat.int(key: String, default: Int = 0) = if (containsKey(key)) getInteger(key) else default

// Android can expose FLAC as audio/raw. Count the encoded frames on the
// verified descriptor, excluding metadata, and check the STREAMINFO sample count.
private data class FlacStream(val bytes: Long, val frames: Long)

private fun ParcelFileDescriptor.flacStream(): FlacStream? {
    val header = ByteArray(42)
    check(Os.pread(fileDescriptor, header, 0, header.size, 0) == header.size)
    if (header.decodeToString(0, 4) != "fLaC") return null
    val first = ByteBuffer.wrap(header)
    check(first.getInt(4) and Int.MAX_VALUE == 34)
    val info = first.getLong(18)
    check((info ushr 36) and 31 == 15L)
    var offset = 42L
    var last = header[4] < 0
    var blocks = 0
    while (!last) {
        check(++blocks <= 2048 && Os.pread(fileDescriptor, header, 0, 4, offset) == 4)
        last = header[0] < 0
        offset += 4L + (first.getInt(0) and 0xffffff)
    }
    return FlacStream(statSize - offset, info and 0xfffffffffL)
}

/** Accept only local descriptors. Never give the platform extractor a URL to resolve. */
internal suspend fun decodeFingerprint(
    context: Context, uri: Uri, analyze: Boolean = false, requireAccess: Boolean = false
): AudioFingerprint? = withContext(Dispatchers.IO) {
    if (!(uri.scheme == "file" || uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) ||
        !NativeFingerprint.available) return@withContext null
    val extractor = MediaExtractor()
    var stream: NativeFingerprint? = null
    try {
        currentCoroutineContext().ensureActive()
        val flac = checkNotNull(context.contentResolver.openFileDescriptor(uri, "r")).use {
            extractor.setDataSource(it.fileDescriptor)
            if (analyze) it.flacStream() else null
        }
        val track = (0 until extractor.trackCount).single {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val mime = checkNotNull(format.getString(MediaFormat.KEY_MIME))
        check(format.int(MediaFormat.KEY_CHANNEL_COUNT) in 1..8)
        check(format.int(MediaFormat.KEY_SAMPLE_RATE) in 8000..192000)
        check(format.int(MediaFormat.KEY_MAX_INPUT_SIZE) in 0..1024 * 1024)
        // Older releases leave trimming to the decoder. On API 30+ take ownership
        // of both values so the codec and JNI never remove the same frames twice.
        val delay = if (Build.VERSION.SDK_INT >= 30) format.int(MediaFormat.KEY_ENCODER_DELAY) else 0
        val padding = if (Build.VERSION.SDK_INT >= 30) format.int(MediaFormat.KEY_ENCODER_PADDING) else 0
        val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else 0
        check(delay in 0..65536 && padding in 0..65536 && duration in 0..21_600_000L)
        val job = currentCoroutineContext()
        var analysis: PcmAnalysis? = null
        var bytes = 0L
        fun feed(output: MediaFormat, buffer: ByteBuffer) {
            val pcm = stream ?: output.stream(delay, padding).also { stream = it }
            if (analyze) {
                check(output.int(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) ==
                    AudioFormat.ENCODING_PCM_16BIT)
                check(output.int(MediaFormat.KEY_SAMPLE_RATE) == format.int(MediaFormat.KEY_SAMPLE_RATE) &&
                    output.int(MediaFormat.KEY_CHANNEL_COUNT) == format.int(MediaFormat.KEY_CHANNEL_COUNT))
                val meter = analysis ?: PcmAnalysis(output.int(MediaFormat.KEY_SAMPLE_RATE),
                    output.int(MediaFormat.KEY_CHANNEL_COUNT), delay, padding).also { analysis = it }
                meter.consume(buffer)
            }
            pcm.consume(buffer) { job.ensureActive() }
        }
        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
            val buffer = ByteBuffer.allocateDirect(256 * 1024)
            while (true) {
                job.ensureActive()
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                check(size > 0)
                buffer.position(0).limit(size)
                bytes += size
                feed(format, buffer)
                if (!extractor.advance()) break
            }
        } else {
            if (Build.VERSION.SDK_INT >= 30) {
                format.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
                format.setInteger(MediaFormat.KEY_ENCODER_PADDING, 0)
            }
            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                bytes = codec.decode(extractor) { buffer -> feed(codec.outputFormat, buffer) }
            } finally {
                codec.release()
            }
        }
        job.ensureActive()
        val pcm = stream ?: return@withContext null
        // Incomplete streams can still decode a plausible prefix. Never send that as a full track.
        if (duration > 0 && abs(duration - pcm.durationMs) > 1000) return@withContext null
        val encoded = pcm.result() ?: return@withContext null
        val audio = analysis?.let {
            val trimmed = (delay + padding) * 1000L / format.int(MediaFormat.KEY_SAMPLE_RATE)
            check(duration > 0 && minOf(abs(duration - pcm.durationMs),
                abs(duration - trimmed - pcm.durationMs)) <= 2)
            val seekable = listOf(0.5, 0.9).all { fraction ->
                val target = (pcm.durationMs * 1000 * fraction).toLong()
                extractor.seekTo(target, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                extractor.sampleTrackIndex == track && abs(extractor.sampleTime - target) < 500_000 &&
                    extractor.readSampleData(ByteBuffer.allocateDirect(1024 * 1024), 0) > 0
            }
            if (flac == null) it.finish(mime, bytes, seekable, encoded)
            else it.finish("audio/flac", flac.bytes, seekable, encoded).also { audio ->
                check(audio.frames == flac.frames)
            }
        }
        AudioFingerprint(encoded, pcm.durationMs, audio)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (e: Exception) {
        if (requireAccess && (e is SecurityException || e is java.io.IOException ||
                e is MediaCodec.CodecException && e.isTransient)) throw e
        null
    } finally {
        stream?.close()
        extractor.release()
    }
}

private fun MediaFormat.stream(delay: Int, padding: Int) = NativeFingerprint(
    getInteger(MediaFormat.KEY_SAMPLE_RATE), getInteger(MediaFormat.KEY_CHANNEL_COUNT),
    int(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT), delay, padding
)

private suspend fun MediaCodec.decode(extractor: MediaExtractor, consume: (ByteBuffer) -> Unit): Long {
    var bytes = 0L
    val info = MediaCodec.BufferInfo()
    var inputDone = false
    var received = false
    var idle = 0
    while (true) {
        currentCoroutineContext().ensureActive()
        check(++idle < 500)
        if (!inputDone) {
            val index = dequeueInputBuffer(5000)
            if (index >= 0) {
                val size = extractor.readSampleData(checkNotNull(getInputBuffer(index)), 0)
                if (size < 0) {
                    inputDone = true
                    queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    check(size > 0 && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED == 0)
                    bytes += size
                    queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }
        }
        val index = dequeueOutputBuffer(info, 5000)
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) check(!received)
        if (index < 0) continue
        try {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val buffer = checkNotNull(getOutputBuffer(index))
                buffer.position(info.offset).limit(info.offset + info.size)
                consume(buffer)
                received = true
                idle = 0
            }
        } finally {
            releaseOutputBuffer(index, false)
        }
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return bytes
    }
}
