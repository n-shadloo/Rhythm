package chromahub.rhythm.app.infrastructure.service.player

import android.net.TestUri
import chromahub.rhythm.app.features.local.presentation.viewmodel.QueueStateHolder
import chromahub.rhythm.app.shared.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

class QueueOccurrenceTest {
    private val local = Song("local_a", "A", "", "", duration = 5000, uri = TestUri("content", "media/7"))
    private val remote = local.copy(id = "server::7", uri = TestUri("https", "example.invalid/7"))

    @Test fun unshuffleDoesNotResurrectRemovedDuplicate() {
        val holder = QueueStateHolder()
        holder.setOriginalQueueOrder(listOf(local, remote, local))
        assertEquals(listOf(local, remote), holder.getFilteredOriginalQueue(listOf(remote, local)))
    }

    @Test fun currentOccurrenceSurvivesPartialRestoreAndReplay() {
        val ids = listOf("offline", remote.id, local.id, local.id)
        val queue = checkNotNull(SavedQueue.import(ids, listOf(local.id, remote.id, local.id, "offline"),
            3, 1241, "Playlist", true, 2))
        val saved = SavedQueue.decode(queue.encode())
        assertEquals(4, saved.slots.distinctBy { it.token }.size)
        assertEquals(listOf(local.id, remote.id, local.id, "offline"), saved.originalIds())
        assertEquals(null, saved.playable(setOf(remote.id)))
        val active = checkNotNull(saved.playable(setOf(local.id, remote.id)))
        assertEquals(2, active.index)
        assertEquals(saved.slots[3], active.slots[2])
        assertEquals(1241L, active.position)
        assertEquals(saved, active.retainMissing(saved, setOf(saved.slots.first().token)))
        val native = saved.copy(traversal = saved.slots.reversed().map { it.token })
        assertEquals(native, SavedQueue.decode(native.encode()))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            saved.copy(slots = saved.slots + saved.slots.last()).encode()
        }
    }
}
