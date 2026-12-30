package chromahub.rhythm.app

import android.media.AudioFormat
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.core.domain.backup.hex
import chromahub.rhythm.app.core.domain.scan.decodeFingerprint
import chromahub.rhythm.app.core.domain.scan.LocalFingerprints
import chromahub.rhythm.app.network.BilingualBenchmarkTest
import chromahub.rhythm.nativeaudio.NativeAudioBridge
import chromahub.rhythm.nativeaudio.NativeDsdDecimator
import chromahub.rhythm.nativeaudio.NativeFingerprint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.sin

class FingerprintAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    @get:Rule val temp = TemporaryFolder(app.cacheDir)
    private val mono = "659b6ab37ea32b13b682a56ccf72014c0be601916d3f8f9204cf99a9f98bc402"
    private val stereo = "adb57c3cca94e6152f1d5af30f421404b0fbd0491d32b26c0b2fb5dd359e9e08"
    private val aac = "9afcf0ddf25715e6d56dfc4c648718722f9f17747a77dad26586625e5b292219"

    private fun String.digest() = MessageDigest.getInstance("SHA-256").digest(toByteArray()).hex()

    private fun wav(rate: Int, channels: Int, seconds: Int = 12, silent: Boolean = false): Uri {
        val size = rate * seconds * channels * 2
        val wav = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
        wav.putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * channels * 2)
        wav.putShort((channels * 2).toShort()).putShort(16).put("data".toByteArray()).putInt(size)
        if (!silent) repeat(rate * seconds) {
            val t = it.toDouble() / rate
            wav.putShort((16000 * sin(2 * PI * (162 * t + 45 * t * t))).toInt().toShort())
            if (channels == 2) wav.putShort((8000 * sin(2 * PI * (2600 * t - 93 * t * t))).toInt().toShort())
        }
        return Uri.fromFile(temp.newFile().apply { writeBytes(wav.array()) })
    }

    @Test fun playbackAndFingerprintLibrariesLoadAndMatchReference() = runBlocking {
        assertTrue(NativeAudioBridge.ensureLoaded())
        assertTrue(NativeFingerprint.available)
        for (rate in listOf(11025, 32000, 44100, 48000)) {
            val channels = if (rate < 44100) 1 else 2
            val result = checkNotNull(decodeFingerprint(app, wav(rate, channels))) { "WAV $rate" }
            assertEquals(12000L, result.durationMs)
            assertEquals("WAV $rate", if (channels == 1) mono else stereo, result.encoded.digest())
        }
    }

    @Test fun nativeDsdDecimatorProcessesAndResetsSilence() {
        NativeDsdDecimator(channelCount = 2, decimationFactor = 16, lsbFirst = true).use { decoder ->
            assertTrue(decoder.isUsingNative)
            val input = ByteArray(128) { 0x55.toByte() }
            val pcm = FloatArray(64)
            assertEquals(0, decoder.processToFloats(input, 0, 64, true, 64, pcm))
            assertEquals(0, decoder.processToFloats(input, 0, input.size, true, 64, FloatArray(63)))
            repeat(2) {
                val samples = decoder.processToFloats(input, 0, input.size, true, 64, pcm)
                assertEquals(pcm.size, samples)
                assertTrue(pcm.all { kotlin.math.abs(it) < 0.05f })
                decoder.reset()
            }
        }
    }

    @Test fun fullProgramRegionsMatchDecodedFlacAndDetectAlteredTail() = runBlocking {
        val raw = wav(44100, 2)
        val reference = checkNotNull(decodeFingerprint(app, raw, analyze = true)?.audio)
        assertTrue(reference.seekable)
        assertEquals(12, reference.regions.size)
        assertEquals(1411200L, reference.bitsPerSecond)
        for (extension in listOf("flac", "m4a")) {
            val file = temp.newFile("44100.$extension")
            InstrumentationRegistry.getInstrumentation().context.assets.open("sweeps/${file.name}").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val audio = checkNotNull(decodeFingerprint(app, Uri.fromFile(file), analyze = true)?.audio) { extension }
            assertTrue(audio.seekable)
            assertEquals(reference.frames, audio.frames)
            assertEquals(extension == "flac", audio.pcm == reference.pcm)
            assertTrue("$extension ${audio.codec} ${audio.bitsPerSecond}", audio.bitsPerSecond in 1 until reference.bitsPerSecond)
        }
        val file = java.io.File(checkNotNull(raw.path))
        val bytes = file.readBytes()
        bytes[bytes.lastIndex] = 127
        bytes[bytes.lastIndex - 1] = -1
        file.writeBytes(bytes)
        val changed = checkNotNull(decodeFingerprint(app, raw, analyze = true)?.audio)
        assertNotEquals(reference.pcm, changed.pcm)
        assertTrue(changed.clipped)
    }

    @Test fun measuredVbrAndReproducibleLowerPrecisionAreIndependentOfBadges() = runBlocking {
        val file = temp.newFile("variable.m4a")
        InstrumentationRegistry.getInstrumentation().context.assets.open("sweeps/44100.m4a").use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        val extractor = android.media.MediaExtractor()
        var bytes = 0L
        val packets = mutableSetOf<Int>()
        try {
            extractor.setDataSource(file.path)
            extractor.selectTrack(0)
            val buffer = ByteBuffer.allocateDirect(65536)
            do {
                val size = extractor.readSampleData(buffer, 0)
                check(size > 0)
                packets.add(size)
                bytes += size
            } while (extractor.advance())
        } finally { extractor.release() }
        assertTrue(packets.size > 10)
        val variable = checkNotNull(decodeFingerprint(app, Uri.fromFile(file), analyze = true)?.audio)
        assertEquals(bytes * 8 / 12, variable.bitsPerSecond)

        val source = wav(44100, 2)
        val wave = java.io.File(checkNotNull(source.path))
        val pcm = wave.readBytes()
        val first = checkNotNull(decodeFingerprint(app, source, analyze = true)?.audio)
        assertTrue(first.narrow)
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 44 until pcm.size step 2) {
            val t = (i - 44) / 4.0 / 44100
            val band = (5000 * sin(2 * PI * (18000 * t + 90 * t * t))).toInt()
            samples.putShort(i, (samples.getShort(i) + band).toShort())
        }
        wave.writeBytes(pcm)
        val full = checkNotNull(decodeFingerprint(app, source, analyze = true)?.audio)
        assertFalse(full.narrow)
        val derivative = temp.newFile("low.wav")
        for (i in 44 until pcm.size step 2) pcm[i] = (pcm[i].toInt() and 0xf0).toByte()
        derivative.writeBytes(pcm)
        val low = checkNotNull(decodeFingerprint(app, Uri.fromFile(derivative), analyze = true)?.audio)
        assertEquals(12, low.precision)
        assertEquals(full.reduced12, low.pcm)
        assertNotEquals(full.pcm, low.pcm)
    }

    @Test fun verifiedDecodeCanBeReusedAfterMemoryEviction() = runBlocking {
        val decoded = checkNotNull(decodeFingerprint(app, wav(11025, 1)))
        LocalFingerprints.store(temp.root, mono, decoded)
        val file = temp.root.resolve("fingerprints").listFiles()!!.single()
        assertFalse(file.readText().contains(decoded.encoded))
        val restored = checkNotNull(LocalFingerprints.cached(temp.root, mono))
        assertEquals(decoded.durationMs, restored.durationMs)
        assertEquals(decoded.encoded, restored.encoded)
        assertNull(LocalFingerprints.cached(temp.root, stereo))
    }

    @Test fun compressedSourcesMatchReferenceWithGaplessTrimming() = runBlocking {
        for ((extension, reference) in listOf("flac" to stereo, "m4a" to aac)) {
            val file = temp.newFile("44100.$extension")
            InstrumentationRegistry.getInstrumentation().context.assets.open("sweeps/${file.name}").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val result = checkNotNull(decodeFingerprint(app, Uri.fromFile(file))) { extension }
            assertEquals(extension, 12000L, result.durationMs)
            assertEquals(extension, reference, result.encoded.digest())
        }
    }

    @Test fun pairedMatchingUsesDecodedDurationAcrossCodecs() = runBlocking {
        val benchmark = BilingualBenchmarkTest()
        val pcm = checkNotNull(decodeFingerprint(app, wav(44100, 2)))
        benchmark.fieldReview("pcm", pcm.durationMs)
        benchmark.recover("pcm", pcm.durationMs)

        for ((extension, codec) in listOf("flac" to "flac", "m4a" to "aac")) {
            val file = temp.newFile("44100.$extension")
            InstrumentationRegistry.getInstrumentation().context.assets.open("sweeps/${file.name}").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val decoded = checkNotNull(decodeFingerprint(app, Uri.fromFile(file)))
            assertEquals(codec, pcm.durationMs, decoded.durationMs)
            benchmark.fieldReview(codec, decoded.durationMs)
            benchmark.recover(codec, decoded.durationMs)
        }
    }

    @Test fun noEvidenceFromShortSilentInvalidOrRemoteSources() = runBlocking {
        assertNull(decodeFingerprint(app, wav(11025, 1, 4)))
        assertNull(decodeFingerprint(app, wav(44100, 2, silent = true)))
        assertNull(decodeFingerprint(app, Uri.fromFile(temp.newFile().apply { writeText("bad stream") })))
        assertNull(decodeFingerprint(app, Uri.parse("https://invalid.example/sound")))
    }

    @Test fun fingerprintStopsAt120SecondsWhileDurationCountsEveryFrame() {
        val bytes = java.io.File(wav(11025, 1).path!!).readBytes()
        val pcm = ByteBuffer.allocateDirect(bytes.size - 44).put(bytes, 44, bytes.size - 44)
        NativeFingerprint(11025, 1, AudioFormat.ENCODING_PCM_16BIT, 0, 0).use { stream ->
            repeat(11) {
                pcm.rewind()
                stream.consume(pcm) {}
            }
            assertEquals(132000L, stream.durationMs)
            assertEquals("eec10ceb61ffb278e45485fd19290d2b6fc0ece827f4a6684a940de769c40a96", stream.result()!!.digest())
        }
    }

    @Test fun integerPcmConversionsAndMalformedFrames() {
        val samples = java.io.File(wav(11025, 1).path!!).readBytes()
        for ((encoding, width) in listOf(AudioFormat.ENCODING_PCM_8BIT to 1,
            AudioFormat.ENCODING_PCM_24BIT_PACKED to 3, AudioFormat.ENCODING_PCM_32BIT to 4)) {
            val data = ByteBuffer.allocateDirect(11025 * 12 * width).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 44 until samples.size step 2) {
                if (width == 1) data.put((samples[i + 1] + 128).toByte())
                else {
                    repeat(width - 2) { data.put(0) }
                    data.put(samples[i]).put(samples[i + 1])
                }
            }
            data.flip()
            NativeFingerprint(11025, 1, encoding, 0, 0).use { stream ->
                stream.consume(data) {}
                assertEquals(mono, stream.result()!!.digest())
            }
        }
        NativeFingerprint(11025, 1, AudioFormat.ENCODING_PCM_FLOAT, 0, 0).use { stream ->
            val bad = ByteBuffer.allocateDirect(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(0, Float.NaN)
            assertThrows(IllegalStateException::class.java) { stream.consume(bad) {} }
            bad.limit(3)
            assertThrows(IllegalStateException::class.java) { stream.consume(bad) {} }
        }
    }

    @Test fun unalignedFloatBuffersTrimAcrossChunksAndCancellationReleasesSession() {
        val buffer = ByteBuffer.allocateDirect(8193).order(ByteOrder.LITTLE_ENDIAN)
        NativeFingerprint(11025, 1, AudioFormat.ENCODING_PCM_FLOAT, 3000, 5000).use { stream ->
            var frame = -3000
            while (frame < 12 * 11025 + 5000) {
                buffer.clear().position(1)
                while (buffer.remaining() >= 4 && frame < 12 * 11025 + 5000) {
                    val t = frame.toDouble() / 11025
                    val value = (16000 * sin(2 * PI * (162 * t + 45 * t * t))).toInt()
                    buffer.putFloat(value / 32768f)
                    frame++
                }
                buffer.flip().position(1)
                stream.consume(buffer) {}
            }
            assertEquals(12000L, stream.durationMs)
            assertEquals(mono, stream.result()!!.digest())
        }
        val session = NativeFingerprint(44100, 2, AudioFormat.ENCODING_PCM_16BIT, 0, 0)
        var chunks = 0
        assertThrows(CancellationException::class.java) {
            session.use { it.consume(ByteBuffer.allocateDirect(65536)) {
                if (++chunks == 2) throw CancellationException()
            } }
        }
        assertEquals(2, chunks)
        assertThrows(IllegalStateException::class.java) { session.result() }
    }
}
