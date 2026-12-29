package chromahub.rhythm.nativeaudio

import android.media.AudioFormat
import java.io.Closeable
import java.nio.ByteBuffer

/** One PCM stream. The caller owns the codec buffer and checks cancellation between chunks. */
class NativeFingerprint(
    private val rate: Int,
    channels: Int,
    encoding: Int,
    private var delay: Int,
    private val padding: Int
) : Closeable {
    private val bytes = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> 1
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> error("Unsupported PCM")
    }
    private val floating = encoding == AudioFormat.ENCODING_PCM_FLOAT
    private val stride = channels * bytes
    private var frames = 0L
    private var handle: Long

    init {
        require(delay in 0..65536 && available)
        handle = create(rate, channels, padding)
        check(handle != 0L)
    }

    @Synchronized
    fun consume(buffer: ByteBuffer, checkActive: () -> Unit) {
        check(handle != 0L && buffer.isDirect && buffer.remaining() % stride == 0)
        var offset = buffer.position()
        val skip = minOf(delay, buffer.remaining() / stride)
        delay -= skip
        offset += skip * stride
        while (offset < buffer.limit()) {
            checkActive()
            val count = minOf(4096, (buffer.limit() - offset) / stride)
            if (frames < rate * 120L + padding) {
                check(feed(handle, buffer, offset, count, bytes, floating))
            }
            offset += count * stride
            frames += count
            check(frames <= rate * 6L * 3600)
        }
    }

    val durationMs get() = (frames - padding).coerceAtLeast(0) * 1000 / rate

    @Synchronized
    fun result(): String? {
        check(handle != 0L)
        return try {
            if (durationMs < 10_000) null else finish(handle)
        } finally {
            close()
        }
    }

    @Synchronized
    override fun close() {
        if (handle != 0L) destroy(handle)
        handle = 0
    }

    private external fun create(rate: Int, channels: Int, padding: Int): Long
    private external fun feed(handle: Long, pcm: ByteBuffer, offset: Int, frames: Int, bytes: Int, floating: Boolean): Boolean
    private external fun finish(handle: Long): String?
    private external fun destroy(handle: Long)

    companion object {
        const val ALGORITHM = "chromaprint-1.6.2-test2-120s-v1"
        val available by lazy {
            NativeAudioSafetyGuard.canLoadNativeLibrary() &&
                runCatching { System.loadLibrary("rhythm_fingerprint") }.isSuccess
        }
    }
}
