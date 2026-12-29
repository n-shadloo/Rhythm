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
import android.util.AtomicFile
import chromahub.rhythm.app.features.streaming.data.provider.KeystoreSecretBox
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.entity.AssetBinding
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.nativeaudio.NativeFingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.math.abs

internal class AudioFingerprint(val encoded: String, val durationMs: Long) {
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

/** Accept only local descriptors. Never give the platform extractor a URL to resolve. */
internal suspend fun decodeFingerprint(context: Context, uri: Uri): AudioFingerprint? = withContext(Dispatchers.IO) {
    if (!(uri.scheme == "file" || uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY) ||
        !NativeFingerprint.available) return@withContext null
    val extractor = MediaExtractor()
    var stream: NativeFingerprint? = null
    try {
        currentCoroutineContext().ensureActive()
        checkNotNull(context.contentResolver.openFileDescriptor(uri, "r")).use { extractor.setDataSource(it.fileDescriptor) }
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
        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
            val pcm = format.stream(delay, padding)
            stream = pcm
            val buffer = ByteBuffer.allocateDirect(256 * 1024)
            while (true) {
                job.ensureActive()
                buffer.clear()
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                check(size > 0)
                buffer.position(0).limit(size)
                pcm.consume(buffer) { job.ensureActive() }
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
                codec.decode(extractor) { buffer ->
                    val pcm = stream ?: codec.outputFormat.stream(delay, padding).also { stream = it }
                    pcm.consume(buffer) { job.ensureActive() }
                }
            } finally {
                codec.release()
            }
        }
        job.ensureActive()
        val pcm = stream ?: return@withContext null
        // Incomplete streams can still decode a plausible prefix. Never send that as a full track.
        if (duration > 0 && abs(duration - pcm.durationMs) > 1000) return@withContext null
        pcm.result()?.let { AudioFingerprint(it, pcm.durationMs) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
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

private suspend fun MediaCodec.decode(extractor: MediaExtractor, consume: (ByteBuffer) -> Unit) {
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
        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
    }
}
