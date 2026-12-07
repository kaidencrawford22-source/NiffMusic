package com.music.bitchord

import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import com.music.bitchord.ui.player.splitQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The queue pane must stay complete and lazy-list-safe past four figures. */
class QueueRenderTest {

    private fun song(index: Int, tier: QueueTier): Song = Song(
        videoId = "video-$index",
        title = "Song $index",
        artist = "Artist",
        thumbnailUrl = null,
        queueTier = tier,
        queueEntryId = "entry-$index",
    )

    @Test
    fun `fifteen hundred songs are all represented in one flat running list`() {
        val count = 1_500
        val current = 700
        val queue = List(count) { index ->
            val tier = when {
                index < current -> QueueTier.USER_QUEUE
                index == current -> QueueTier.CONTEXT
                index % 3 == 0 -> QueueTier.USER_QUEUE
                index % 3 == 1 -> QueueTier.CONTEXT
                else -> QueueTier.AUTOPLAY
            }
            song(index, tier)
        }

        val tracks = splitQueue(queue, current)

        assertEquals("the whole queue must reach the lazy list", count, tracks.entries.size)
        assertEquals(
            "the flat list must keep Media3's timeline order",
            (0 until count).toList(),
            tracks.entries.map { it.timelineIndex },
        )
        assertEquals("lazy list keys must be unique", count, tracks.entries.map { it.key }.toSet().size)
        assertEquals(current, tracks.current?.timelineIndex)
        assertEquals("Song $current", tracks.current?.song?.title)
        assertTrue("keys must not depend on a 1,000-item cap", tracks.entries.all { it.key.isNotBlank() })
    }

    @Test
    fun `duplicated entries still get distinct keys in a long queue`() {
        val queue = List(1_100) { index ->
            song(index % 7, QueueTier.CONTEXT).copy(queueEntryId = "shared-entry")
        }

        val tracks = splitQueue(queue, 550)

        assertEquals(queue.size, tracks.entries.size)
        assertEquals(
            "repeated entry ids must not crash a LazyColumn",
            queue.size,
            tracks.entries.map { it.key }.toSet().size,
        )
        assertEquals(550, tracks.current?.timelineIndex)
    }

    @Test
    fun `a missing current track still leaves the whole queue scrollable`() {
        val queue = List(20) { song(it, QueueTier.USER_QUEUE) }

        val tracks = splitQueue(queue, -1)

        assertEquals(queue.size, tracks.entries.size)
        assertEquals(null, tracks.current)
    }
}
