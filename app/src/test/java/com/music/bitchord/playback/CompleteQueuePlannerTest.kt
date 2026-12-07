package com.music.bitchord.playback

import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompleteQueuePlannerTest {

    @Test
    fun `initial plan exposes every played and upcoming context track`() {
        val context = songs(80, "context-")
        val window = QueueWindow(context.size, shuffleSeed = 1234L).startAt(30)
        val plan = CompleteQueuePlanner.buildInitialPlan(
            contextSnapshot = snapshot(context),
            selectedIndex = 30,
            queueWindow = window,
            preservedUserQueue = listOf(song("user-1")),
            existingAutoplay = listOf(song("auto-1")),
        )

        assertEquals((0 until 30).map { "context-$it" }, plan.history.map(Song::videoId))
        assertEquals("context-30", plan.current.videoId)
        assertEquals((31 until 80).map { "context-$it" }, plan.contextUpcoming.map {
            context[it.canonicalIndex].videoId
        })
        assertEquals(
            (0 until 30).map { "context-$it" } +
                listOf("context-30", "user-1") +
                (31 until 80).map { "context-$it" } +
                listOf("auto-1"),
            plan.materializedSongs().map(Song::videoId),
        )
        assertEquals(80, plan.history.size + 1 + plan.contextUpcoming.size)
        assertTrue(plan.userQueue.all { it.queueTier == QueueTier.USER_QUEUE })
        assertTrue(plan.autoplay.all { it.queueTier == QueueTier.AUTOPLAY })
    }

    @Test
    fun `forward jump keeps earlier rows addressable as history`() {
        val context = songs(80, "context-")
        val window = QueueWindow(context.size).startAt(10)
        window.jumpTo(60)
        val plan = CompleteQueuePlanner.buildInitialPlan(
            contextSnapshot = snapshot(context),
            selectedIndex = 60,
            queueWindow = window,
        )

        assertEquals((0 until 60).map { "context-$it" }, plan.history.map(Song::videoId))
        assertEquals("context-60", plan.current.videoId)
        assertEquals((61 until 80).map { "context-$it" }, plan.contextUpcoming.map {
            context[it.canonicalIndex].videoId
        })
    }

    @Test
    fun `continuation growth appends newly loaded tracks after the physical tail`() {
        val context = songs(60, "context-")
        val window = QueueWindow(context.size).startAt(10)
        val materialized = CompleteQueuePlanner.physicalUpcoming(window, allowNextCycle = false)
        assertEquals(49, materialized.size)

        val grown = context + songs(10, "context-", start = 60)
        window.extendTo(grown.size)
        val desired = CompleteQueuePlanner.physicalUpcoming(window, allowNextCycle = false)
        assertEquals(59, desired.size)

        assertEquals(
            (60 until 70).map { it to 0L },
            CompleteQueuePlanner.topUpEntries(window, materialized, false)
                .map { it.canonicalIndex to it.cycleId },
        )
        assertTrue(CompleteQueuePlanner.matchesPrefix(materialized, desired))
    }

    @Test
    fun `repeat all exposes next cycle only after the active cycle ends`() {
        val context = songs(4, "context-")
        val window = QueueWindow(context.size).startAt(0)

        val beforeBoundary = CompleteQueuePlanner.physicalUpcoming(window, allowNextCycle = true)
        assertEquals(listOf(1, 2, 3), beforeBoundary.map(QueueWindowEntry::canonicalIndex))
        assertTrue(beforeBoundary.all { it.cycleId == 0L })

        window.commit(QueueWindowEntry(3, 0L))
        val afterBoundary = CompleteQueuePlanner.physicalUpcoming(window, allowNextCycle = true)
        assertEquals(4, afterBoundary.size)
        assertTrue(afterBoundary.all { it.cycleId == 1L })
        assertEquals((0 until 4).toList(), afterBoundary.map(QueueWindowEntry::canonicalIndex))
    }

    private fun snapshot(
        songs: List<Song>,
        state: ContinuationState = ContinuationState.EXHAUSTED,
    ): ContextSnapshot = ContextSnapshot(
        contextToken = "context-token",
        sourceKey = "source",
        browseId = null,
        songs = songs,
        version = 1L,
        continuationToken = if (state == ContinuationState.AVAILABLE ||
            state == ContinuationState.IN_FLIGHT
        ) "next" else null,
        continuationState = state,
    )

    private fun songs(
        count: Int,
        prefix: String,
        start: Int = 0,
    ): List<Song> = (start until start + count).map { song("$prefix$it") }

    private fun song(id: String): Song = Song(
        videoId = id,
        title = "Title $id",
        artist = "Artist",
        thumbnailUrl = "https://img/$id",
    )
}
