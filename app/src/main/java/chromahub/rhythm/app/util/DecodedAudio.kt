package chromahub.rhythm.app.util

import chromahub.rhythm.app.core.domain.backup.hex
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/** Measurements after removing exactly the declared delay and padding, in sample frames. */
@androidx.annotation.Keep
internal data class DecodedAudio(
    val codec: String, val rate: Int, val channels: Int, val frames: Long,
    val bitsPerSecond: Long, val seekable: Boolean, val fingerprint: String,
    val pcm: String, val reduced12: String, val reduced8: String,
    val regions: List<Region>, val precision: Int, val clipped: Boolean, val narrow: Boolean
) {
    val durationMs get() = frames * 1000 / rate
    val lossless get() = codec == "audio/raw" || codec == "audio/flac"

    // One second, including the last partial second. Only the index uses coarse bands.
    @androidx.annotation.Keep
    data class Region(val left: Int, val right: Int, val peak: Int, val crossings: Int)
}

/** Stream through three SHA-256 contexts. Reproducing an exact lower-precision
 * derivative is stronger evidence than a matching spectral envelope. */
internal class PcmAnalysis(
    private val rate: Int, private val channels: Int, delay: Int, padding: Int
) {
    init {
        require(rate in 8000..96000 && channels in 1..2 && delay in 0..65536 && padding in 0..65536)
    }

    private val withheld = ShortArray(padding * channels)
    private var seen = -delay * channels.toLong()
    private val hashes = List(3) { MessageDigest.getInstance("SHA-256") }
    private val bytes = ByteArray(16384)
    private var size = 0
    private var samples = 0L
    private val changingBits = LongArray(17)
    private var clipped = false
    private val regions = mutableListOf<DecodedAudio.Region>()
    private val energy = LongArray(2)
    private var peak = 0
    private var crossings = 0
    private var wide = 0
    private var audible = 0
    private val previous = IntArray(2)
    private val high = DoubleArray(2)
    private var highEnergy = 0.0
    private val window = DoubleArray(32) { i ->
        (0.5 - 0.5 * cos(2 * PI * i / 31)) * (if (i % 2 == 0) 1 else -1)
    }

    fun consume(buffer: ByteBuffer) {
        val input = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        require(input.remaining() % (2 * channels) == 0)
        while (input.hasRemaining()) {
            var sample = input.short
            val n = seen++
            if (n < 0) continue
            if (withheld.isNotEmpty()) {
                val slot = (n % withheld.size).toInt()
                val old = withheld[slot]
                withheld[slot] = sample
                if (n < withheld.size) continue
                sample = old
            }
            bytes[size++] = sample.toByte()
            bytes[size++] = (sample.toInt() shr 8).toByte()
            if (size == bytes.size) flush()
            val value = sample.toInt()
            val channel = (samples % channels).toInt()
            val changed = value xor previous[channel]
            changingBits[Integer.numberOfTrailingZeros(changed).coerceAtMost(16)]++
            if (abs(value) >= 32767) clipped = true
            peak = maxOf(peak, abs(value))
            energy[channel] += value.toLong() * value
            if (changed < 0) crossings++
            previous[channel] = value
            // Hann-windowed Nyquist bin per channel. A persistent cutoff is
            // grounds to abstain, never proof of a transcode or authenticity.
            val bin = ((samples / channels) % window.size).toInt()
            high[channel] += window[bin] * value
            if (bin == window.lastIndex) {
                highEnergy += high[channel] * high[channel]
                high[channel] = 0.0
            }
            samples++
            if (samples % (rate * channels) == 0L) region(rate)
        }
    }

    private fun flush() {
        hashes[0].update(bytes, 0, size)
        for (i in 0 until size step 2) bytes[i] = (bytes[i].toInt() and 0xf0).toByte()
        hashes[1].update(bytes, 0, size)
        for (i in 0 until size step 2) bytes[i] = 0
        hashes[2].update(bytes, 0, size)
        size = 0
    }

    private fun region(frames: Int) {
        require(regions.size < 3600)
        fun rms(index: Int) = sqrt(energy[index].toDouble() / frames).toInt()
        regions.add(DecodedAudio.Region(rms(0), rms(1), peak, crossings))
        if (peak > 256 && frames == rate) {
            audible++
            if (highEnergy > energy.sum() * 0.0001) wide++
        }
        energy.fill(0)
        highEnergy = 0.0
        crossings = 0
        peak = 0
    }

    fun finish(codec: String, encodedBytes: Long, seekable: Boolean, fingerprint: String): DecodedAudio {
        flush()
        val frames = samples / channels
        require(frames > 0 && encodedBytes in 1..Int.MAX_VALUE.toLong())
        if (frames % rate > 0) region((frames % rate).toInt())
        // An isolated flipped bit in a padded stream is not additional precision.
        var varying = 0L
        val paddingBits = changingBits.indexOfFirst { count ->
            varying += count
            varying > samples / 8
        }
        return DecodedAudio(codec, rate, channels, frames, encodedBytes * 8 * rate / frames,
            seekable, fingerprint, hashes[0].digest().hex(), hashes[1].digest().hex(), hashes[2].digest().hex(),
            regions, 16 - paddingBits, clipped, audible < 10 || wide * 4 < audible)
    }
}
