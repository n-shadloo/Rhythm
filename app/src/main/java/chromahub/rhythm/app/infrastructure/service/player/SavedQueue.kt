package chromahub.rhythm.app.infrastructure.service.player

import androidx.annotation.Keep
import com.google.gson.Gson
import java.util.UUID

@Keep
internal data class QueueSlot(val token: String, val id: String)

/** Timeline order, original (manual shuffle) and Exo traversal all name the same occurrences. */
@Keep
internal data class SavedQueue(
    val slots: List<QueueSlot>,
    val original: List<String>,
    val traversal: List<String>,
    val index: Int,
    val position: Long,
    val source: String?,
    val shuffle: Boolean,
    val repeat: Int,
    val listenToken: String? = null,
    val filters: QueueFilters? = null
) {
    fun validate(): SavedQueue {
        filters?.let {
            it.validate()
            require(slots.distinctBy { slot -> slot.id }.size == slots.size)
        }
        val tokens = slots.map { it.token }.toSet()
        require(slots.all { it.id.isNotBlank() && it.token.isNotBlank() })
        require(tokens.size == slots.size && index in slots.indices && position >= 0 && repeat in 0..2)
        for (order in listOf(original, traversal)) {
            require(order.isEmpty() || (order.size == tokens.size && order.toSet() == tokens))
        }
        return this
    }

    fun encode(): String = Gson().toJson(validate())

    fun originalIds(): List<String> {
        val ids = slots.associate { it.token to it.id }
        return original.map { ids.getValue(it) }
    }

    /** Never apply an unavailable occurrence's position to its neighbour. */
    fun playable(available: Set<String>): SavedQueue? {
        if (filters == null && slots[index].id !in available) return null
        val present = slots.filter { it.id in available }
        if (present.isEmpty()) return null
        val retained = slots[index].id in available
        val tokens = present.mapTo(hashSetOf()) { it.token }
        return copy(slots = present, original = original.filter { it in tokens },
            traversal = traversal.filter { it in tokens }, index = present.indexOf(slots[index]).coerceAtLeast(0),
            position = if (retained) position else 0, listenToken = listenToken.takeIf { retained })
    }

    fun without(id: String): SavedQueue? {
        if (filters != null) return playable(slots.map { it.id }.toSet() - id)
        val remaining = slots.filterNot { it.id == id }
        if (remaining.isEmpty()) return null
        val tokens = remaining.mapTo(hashSetOf()) { it.token }
        val current = slots[index].token
        val order = traversal.ifEmpty { slots.map { it.token } }
        val target = order.drop(order.indexOf(current)).firstOrNull { it in tokens }
            ?: order.first { it in tokens }
        return copy(slots = remaining, original = original.filter { it in tokens },
            traversal = traversal.filter { it in tokens }, index = remaining.indexOfFirst { it.token == target },
            position = if (current == target) position else 0, listenToken = listenToken.takeIf { current == target })
    }

    fun retainMissing(previous: SavedQueue?, missing: Set<String>): SavedQueue {
        if (filters != null || previous == null || missing.isEmpty()) return this
        val active = slots.mapTo(hashSetOf()) { it.token }
        if (previous.slots.none { it.token in active }) return this
        val combined = slots.toMutableList()
        val order = original.toMutableList()
        val shuffled = traversal.toMutableList()
        previous.slots.forEachIndexed { i, slot ->
            if (slot.token in missing) combined.add(i.coerceAtMost(combined.size), slot)
        }
        fun insertMissing(before: List<String>, target: MutableList<String>) {
            if (target.isEmpty()) return
            before.ifEmpty { previous.slots.map { it.token } }.forEachIndexed { i, token ->
                if (token in missing) target.add(i.coerceAtMost(target.size), token)
            }
        }
        insertMissing(previous.original, order)
        insertMissing(previous.traversal, shuffled)
        return copy(slots = combined, original = order, traversal = shuffled, index = combined.indexOf(slots[index]))
    }

    companion object {
        fun decode(payload: String): SavedQueue = Gson().fromJson(payload, SavedQueue::class.java).validate()

        fun import(ids: List<String>, originalIds: List<String>, index: Int, position: Long,
                   source: String?, shuffle: Boolean, repeat: Int): SavedQueue? {
            if (index == -1 || ids.isEmpty()) return null
            val slots = ids.map { QueueSlot(UUID.randomUUID().toString(), it) }
            val remaining = slots.groupBy { it.id }.mapValues { ArrayDeque(it.value) }
            val order = originalIds.mapNotNull { remaining[it]?.removeFirstOrNull()?.token }
            val assigned = order.toSet()
            val original = if (order.isEmpty()) emptyList() else order + slots.map { it.token }.filterNot { it in assigned }
            return SavedQueue(slots, original, emptyList(), index, position, source, shuffle, repeat).validate()
        }
    }
}
