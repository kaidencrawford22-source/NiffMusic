package com.music.bitchord.playback

import com.music.bitchord.data.model.QueueTier
import com.music.bitchord.data.model.Song

/**
 * Materializes the whole active context cycle instead of a small moving window.
 *
 * Vivi keeps every item of the timeline, including played ones, and seeks to a
 * row by its physical index. [BoundedQueuePlanner] intentionally keeps only a
 * recent history and a short look-ahead; that is what made the queue appear to
 * lose its top rows as playback advanced. This planner reuses the same logical
 * [QueueWindow] but exposes its complete order to Media3, so the UI, the media
 * session and the restart snapshot all see the same full playlist.
 */
object CompleteQueuePlanner {

    /** A plan whose history and upcoming context entries cover the whole cycle. */
    fun buildInitialPlan(
        contextSnapshot: ContextSnapshot,
        selectedIndex: Int,
        queueWindow: QueueWindow,
        preservedUserQueue: List<Song> = emptyList(),
        existingAutoplay: List<Song> = emptyList(),
    ): BoundedContextPlan {
        val canonical = contextSnapshot.songs
        require(canonical.isNotEmpty()) { "contextSnapshot must contain songs" }
        require(selectedIndex in canonical.indices) {
            "selectedIndex $selectedIndex is outside canonicalContext"
        }
        require(queueWindow.canonicalSize == canonical.size) {
            "QueueWindow and contextSnapshot must have the same size"
        }
        require(queueWindow.currentCanonicalIndex == selectedIndex) {
            "QueueWindow must be started at selectedIndex"
        }

        val cursor = queueWindow.cursor
        val history = (0 until cursor).map { position ->
            canonical[queueWindow.order[position]].asContext()
        }
        // A fresh start never exposes the next repeat cycle before this one has
        // finished. The next transition/top-up can append it when appropriate.
        val upcoming = physicalUpcoming(queueWindow, allowNextCycle = false)
        val state = contextSnapshot.continuationState
        return BoundedContextPlan(
            canonicalContext = canonical.toList(),
            currentCanonicalIndex = selectedIndex,
            history = history,
            current = canonical[selectedIndex].asContext(),
            userQueue = preservedUserQueue.map { it.asUserQueue() },
            contextUpcoming = upcoming,
            autoplay = existingAutoplay.map { it.asAutoplay() },
            contextTrulyExhausted = upcoming.isEmpty() && state == ContinuationState.EXHAUSTED,
            continuationPending = state == ContinuationState.AVAILABLE ||
                state == ContinuationState.IN_FLIGHT,
            continuationState = state,
            repeatAll = false,
        )
    }

    /**
     * Every context entry still ahead of the current one, in physical order.
     *
     * [QueueWindow.upcoming] caps its answer at [WINDOW_AHEAD] and filters
     * consumed shuffled entries. A physical timeline must not do either: a row
     * the listener jumped past is history, not something to hide or replay, and
     * a played row must remain addressable from the queue.
     */
    fun physicalUpcoming(
        window: QueueWindow,
        allowNextCycle: Boolean,
    ): List<QueueWindowEntry> {
        val cursor = window.cursor
        if (cursor < 0 || window.canonicalSize == 0) return emptyList()
        val active = window.slice(
            fromPos = cursor + 1,
            count = window.canonicalSize - cursor - 1,
            repeatAll = false,
        )
        if (active.isNotEmpty() || !allowNextCycle) return active
        if (window.cycleId == Long.MAX_VALUE) return active
        return window.slice(
            fromPos = window.canonicalSize,
            count = window.canonicalSize,
            repeatAll = true,
        )
    }

    /** Context entries that must be appended to an already matching physical tail. */
    fun topUpEntries(
        window: QueueWindow,
        materialized: List<QueueWindowEntry>,
        allowNextCycle: Boolean,
    ): List<QueueWindowEntry> {
        val desired = physicalUpcoming(window, allowNextCycle)
        if (!matchesPrefix(materialized, desired)) return emptyList()
        return desired.drop(materialized.size)
    }

    fun matchesPrefix(
        materialized: List<QueueWindowEntry>,
        desired: List<QueueWindowEntry>,
    ): Boolean = materialized.size <= desired.size &&
        materialized.indices.all { sameEntry(materialized[it], desired[it]) }

    fun sameEntry(left: QueueWindowEntry, right: QueueWindowEntry): Boolean =
        left.canonicalIndex == right.canonicalIndex && left.cycleId == right.cycleId

    private fun Song.asContext(): Song =
        if (queueTier == QueueTier.CONTEXT) this else copy(queueTier = QueueTier.CONTEXT)

    private fun Song.asUserQueue(): Song =
        if (queueTier == QueueTier.USER_QUEUE) this else copy(queueTier = QueueTier.USER_QUEUE)

    private fun Song.asAutoplay(): Song =
        if (queueTier == QueueTier.AUTOPLAY) this else copy(queueTier = QueueTier.AUTOPLAY)
}
