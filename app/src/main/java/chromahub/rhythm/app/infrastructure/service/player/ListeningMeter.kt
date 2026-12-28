package chromahub.rhythm.app.infrastructure.service.player

import chromahub.rhythm.app.features.local.data.database.Listen
import chromahub.rhythm.app.features.local.data.database.LIVE_POLICY
import chromahub.rhythm.app.features.local.data.database.ListenChange
import chromahub.rhythm.app.features.local.data.database.ListenDelta
import chromahub.rhythm.app.features.local.data.database.PLAY_MS
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

internal data class ListeningItem(
    val slot: String, val namespace: String, val id: String, val binding: Long? = null,
    val title: String? = null, val artist: String? = null, val album: String? = null
) {
    fun matches(listen: Listen) =
        slot == listen.slot && namespace == listen.namespace && id == listen.mediaId
}

/** Confined to the master player's looper. A queue slot survives edits, a play token survives pauses. */
internal class ListeningMeter(private val installation: String, private val zone: ZoneId) {
    private var current: Listen? = null
    private var binding: Long? = null
    private var elapsed = 0L
    private var wall = 0L
    private var generation = 0L

    val token get() = current?.token
    val untilCheckpoint get() = current?.takeIf { it.playing }?.let { PLAY_MS - it.durationMs % PLAY_MS }

    fun restore(item: ListeningItem, previous: Listen?) {
        if (current == null && previous != null && !previous.ended && !previous.playing &&
            previous.policy == LIVE_POLICY && previous.installation == installation && previous.zone == zone.id && item.matches(previous)) {
            current = previous
            binding = item.binding
        }
    }

    fun sample(
        player: Long, item: ListeningItem?, playing: Boolean, now: Long, utc: Long,
        restart: Boolean = false, rebind: String? = null
    ): List<ListenChange> {
        if (player < generation) return emptyList()
        generation = player
        val changes = mutableListOf<ListenChange>()
        val old = current
        if (old != null) {
            val ended = restart || item == null || !item.matches(old)
            val active = !ended && playing
            val duration = if (old.playing) now - elapsed else 0L
            check(duration >= 0)
            if (duration > 0 || ended || old.playing != active || binding != item.binding || rebind != null) {
                val start = if (old.playing) wall else utc
                val shift = if (old.playing) utc - (start + duration) else 0L
                val remaining = PLAY_MS - old.durationMs
                val qualified = if (remaining in 1..duration) start + remaining else old.qualifiedMs
                val parts = mutableListOf<ListenDelta>()
                var offset = 0L
                do {
                    val at = start + offset
                    val day = date(at)
                    val midnight = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                    val length = minOf(duration - offset, midnight - at)
                    parts += ListenDelta(old.token, old.sequence + parts.size + 1, day.toString(), at, length,
                        now - duration + offset, if (offset + length == duration) shift else 0L, binding, rebind)
                    offset += length
                } while (offset < duration)
                val next = old.copy(sequence = old.sequence + parts.size, durationMs = old.durationMs + duration,
                    qualifiedMs = qualified, qualifiedDay = qualified?.let { date(it).toString() },
                    playing = active, ended = ended)
                changes += ListenChange(next, parts)
                current = next.takeUnless { ended }
            }
        }
        if (current == null && playing && item != null) {
            val opened = Listen(UUID.randomUUID().toString(), installation, item.slot, item.namespace, item.id,
                item.title, item.artist, item.album, zone.id, utc, policy = LIVE_POLICY, sequence = 1, playing = true)
            current = opened
            changes += ListenChange(opened, listOf(ListenDelta(opened.token, 1, date(utc).toString(),
                utc, 0, now, 0, item.binding, null)))
        }
        binding = item?.binding
        elapsed = now
        wall = utc
        return changes
    }

    private fun date(utc: Long) = Instant.ofEpochMilli(utc).atZone(zone).toLocalDate()
}
