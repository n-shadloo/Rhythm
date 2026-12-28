package chromahub.rhythm.app

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.FlagSet
import androidx.media3.common.Player
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import chromahub.rhythm.app.features.local.data.database.RhythmDatabase
import chromahub.rhythm.app.features.local.data.database.verifyListening
import chromahub.rhythm.app.infrastructure.service.player.ListeningItem
import chromahub.rhythm.app.infrastructure.service.player.ListeningMeter
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.data.repository.StatsStore
import chromahub.rhythm.app.shared.data.repository.StatsTimeRange
import chromahub.rhythm.app.infrastructure.service.player.ListeningRecorder
import chromahub.rhythm.app.infrastructure.service.player.ListeningWriter
import chromahub.rhythm.app.infrastructure.service.player.RhythmPlayerEngine
import chromahub.rhythm.app.infrastructure.service.player.queueItem
import chromahub.rhythm.app.shared.data.model.Song
import chromahub.rhythm.app.shared.data.model.TransitionSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ListeningAndroidTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    @get:Rule val temp = TemporaryFolder(app.cacheDir)
    private val zone = ZoneId.of("Asia/Tehran")
    private val item = ListeningItem("slot", "local", "recording", 1)

    private suspend fun fixture(block: suspend (RhythmDatabase) -> Unit) {
        val db = Room.databaseBuilder(app, RhythmDatabase::class.java,
            temp.root.resolve("listening.db").absolutePath).build()
        try { block(db) } finally { db.close() }
    }

    @Test fun failedTransactionCannotAcknowledgeAndReplayedDeltaCannotQualifyTwice() = runBlocking {
        val meter = ListeningMeter("test", zone)
        val start = meter.sample(1, item, true, 1, 1)
        val play = meter.sample(1, item, true, 5001, 5001)
        val interrupted = CompletableDeferred<Boolean>()
        fixture { db ->
            val dao = db.listeningDao()
            val writer = ListeningWriter(db, null) { interrupted.complete(it) }
            writer.offer(start)
            writer.barrier().await()
            db.openHelper.writableDatabase.execSQL("""CREATE TRIGGER full BEFORE INSERT ON personal_listen_deltas
                BEGIN SELECT RAISE(ABORT, 'disk full'); END""")
            writer.offer(play)
            assertTrue(runCatching { writer.barrier().await() }.isFailure)
            assertEquals(false, interrupted.await())
            writer.close()
            writer.finished.join()
            assertEquals(start.single().listen, dao.latest())
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER full")
            dao.commit(play)
        }
        fixture { db ->
            val dao = db.listeningDao()
            dao.commit(play)
            dao.commit(start)
            val recovery = CompletableDeferred<Boolean>()
            val writer = ListeningWriter(db, null) { recovery.complete(it) }
            val saved = checkNotNull(writer.initial.await())
            assertTrue(recovery.await() && saved.incomplete && !saved.playing)
            assertEquals(5000L, saved.durationMs)
            assertEquals(5001L, saved.qualifiedMs)
            assertEquals(2, dao.deltas(saved.token).size)
            verifyListening(db.openHelper.readableDatabase)
            db.openHelper.writableDatabase.execSQL("UPDATE personal_listens SET qualifiedMs=5000")
            assertTrue(runCatching { verifyListening(db.openHelper.readableDatabase) }.isFailure)
            writer.close()
            writer.finished.join()
        }
    }

    @Test fun saturatedWriterReportsFailureWithoutBlockingTheProducer() = runBlocking {
        fixture { db ->
            val result = CompletableDeferred<Boolean>()
            val writer = ListeningWriter(db, null) { result.complete(it) }
            val gate = CompletableDeferred<Unit>()
            writer.barrier(gate).await()
            val meter = ListeningMeter("test", zone)
            repeat(100) { writer.offer(meter.sample(1, item, true, it.toLong(), it.toLong())) }
            assertTrue(result.isCompleted)
            assertEquals(false, result.await())
            gate.complete(Unit)
            assertTrue(runCatching { writer.barrier().await() }.isFailure)
            writer.close()
            writer.finished.join()
        }
    }

    @Test fun actualMasterHandoffUsesOneClockThroughPauseSeekAndSpeed() = runBlocking {
        // The engine requests audio focus. API 35 requires a foreground owner.
        val activity = androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java)
        try {
            exerciseHandoff()
        } finally {
            activity.close()
        }
    }

    private suspend fun exerciseHandoff() {
        val audio = temp.newFile("fixture.wav")
        val bytes = 16000 * 25
        val wav = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(bytes + 36).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(bytes)
        audio.writeBytes(wav.array())
        val song = Song("external_test", "Synthetic", "A", "B", duration = 25000,
            uri = android.net.Uri.fromFile(audio))
        val queue = listOf(song.queueItem("a"), song.queueItem("b"))
        fixture { db ->
            withContext(Dispatchers.Main) {
                val engine = RhythmPlayerEngine(app)
                engine.initialize()
                val player = engine.masterPlayer
                val isolated = object : android.content.ContextWrapper(app) {
                    override fun getFilesDir() = temp.root
                    override fun getNoBackupFilesDir() = temp.root
                    override fun getSharedPreferences(name: String, mode: Int) =
                        super.getSharedPreferences("${temp.root.name}_$name", mode)
                }
                val stats = PlaybackStatsRepository(StatsStore(isolated, db, zone))
                val recorder = ListeningRecorder(db, this, "test", zone, prepare = { stats.activate() }) {
                    error("capture failed")
                }
                // Independent integration over changes of the foreground player and isPlaying.
                var start: Long? = null
                var heard = 0L
                fun state(playing: Boolean) {
                    val now = SystemClock.elapsedRealtime()
                    start?.let { heard += now - it }
                    start = now.takeIf { playing }
                }
                val trace = object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) = state(isPlaying)
                }
                val swap = CompletableDeferred<Long>()
                engine.beforeHandoff = { recorder.cutoff() }
                engine.addPlayerSwapListener { incoming ->
                    player.removeListener(trace)
                    state(incoming.isPlaying)
                    swap.complete(heard)
                    incoming.addListener(trace)
                    recorder.attach(incoming)
                }
                player.addListener(trace)
                recorder.attach(player)
                val retired = ListeningRecorder::class.java.getDeclaredField("listener").run {
                    isAccessible = true
                    get(recorder) as Player.Listener
                }
                try {
                    withTimeout(20000) {
                        player.setMediaItems(queue)
                        player.prepare()
                        player.play()
                        while (!player.isPlaying) delay(20)
                        delay(500)
                        player.pause()
                        delay(300)
                        player.seekTo(8000)
                        player.setPlaybackSpeed(1.5f)
                        player.play()
                        while (!player.isPlaying) delay(20)
                        engine.prepareNext(queue[1], 1, queue)
                        delay(500)
                        engine.performTransition(TransitionSettings(durationMs = 800, isManualSkip = true))
                        val first = swap.await()
                        delay(2600)
                        retired.onMediaItemTransition(queue[0], Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT)
                        val events = Player.Events(FlagSet.Builder().add(Player.EVENT_MEDIA_ITEM_TRANSITION).build())
                        retired.onEvents(player, events)
                        delay(2700)
                        val incoming = engine.masterPlayer
                        check(incoming.isPlaying)
                        val checkpoint = checkNotNull(db.listeningDao().latest())
                        check(checkpoint.slot == "b" && checkpoint.playing && checkpoint.qualifiedMs != null)
                        ListeningRecorder.withCutoff(db) { through ->
                            check(through != null)
                            val atExport = checkNotNull(db.listeningDao().latest())
                            check(atExport.playing && atExport.durationMs > checkpoint.durationMs)
                            incoming.pause()
                            delay(50)
                            assertEquals(atExport, db.listeningDao().latest())
                        }
                        check(recorder.cutoff())
                        val last = checkNotNull(db.listeningDao().latest())
                        assertEquals("b", last.slot)
                        val outgoing = withContext(Dispatchers.IO) {
                            verifyListening(db.openHelper.readableDatabase)
                            db.openHelper.readableDatabase.query("SELECT durationMs FROM personal_listens WHERE slot='a'").use {
                                check(it.count == 1 && it.moveToFirst())
                                it.getLong(0)
                            }
                        }
                        Log.i("ListeningTest", "engine trace=$first/${heard-first} ledger=$outgoing/${last.durationMs}")
                        val read = stats.loadSummary(StatsTimeRange.ALL_TIME)
                        assertEquals(outgoing + last.durationMs, read.totalDurationMs)
                        assertEquals(1L, read.totalPlayCount)
                        assertEquals(1L, read.totalSessions)
                        assertEquals(read.totalDurationMs, read.topSongs.single().totalDurationMs)
                        assertTrue(kotlin.math.abs(outgoing - first) <= 250)
                        assertTrue(kotlin.math.abs(last.durationMs - (heard - first)) <= 250)
                    }
                } finally {
                    recorder.release()
                    engine.release()
                }
            }
            ListeningRecorder.withCutoff(db) {}
        }
    }
}
