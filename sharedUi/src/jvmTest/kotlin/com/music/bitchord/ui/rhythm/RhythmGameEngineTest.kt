package com.music.bitchord.ui.rhythm

import com.music.bitchord.playback.PlaybackPosition
import com.music.bitchord.rhythm.RhythmChart
import com.music.bitchord.rhythm.RhythmDifficulty
import com.music.bitchord.rhythm.RhythmJudgement
import com.music.bitchord.rhythm.RhythmNote
import com.music.bitchord.rhythm.RhythmNoteType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The scoring state machine, with a playhead that can be parked on a beat. */
class RhythmGameEngineTest {

    private fun run(vararg notes: RhythmNote): Pair<PlaybackPosition, RhythmGameEngine> {
        val playhead = PlaybackPosition()
        playhead.report(notes.firstOrNull()?.timeMs ?: 1_000L, System.nanoTime())
        val chart = RhythmChart(
            chartId = "test",
            songKey = "test",
            difficulty = RhythmDifficulty.NORMAL,
            generatorVersion = 1,
            durationMs = 10_000L,
            bpm = 120.0,
            firstBeatMs = 0.0,
            notes = notes.toList(),
        )
        return playhead to RhythmGameEngine(chart, playhead, 0)
    }

    private fun PlaybackPosition.moveTo(ms: Long) {
        seeks++
        report(ms, System.nanoTime())
    }

    @Test
    fun tappingTheBeatEarnsAPerfect() {
        val (_, engine) = run(RhythmNote(timeMs = 1_000L, lane = 0))
        engine.frame(System.nanoTime())

        engine.press(0)

        assertEquals(RhythmJudgement.PERFECT, engine.lastJudgement)
        assertEquals(1, engine.perfect)
        assertEquals(1, engine.combo)
        assertTrue(engine.score > 0L)
    }

    @Test
    fun holdingToTheTailCompletesTheNote() {
        val (playhead, engine) = run(
            RhythmNote(
                timeMs = 1_000L,
                lane = 2,
                type = RhythmNoteType.HOLD,
                durationMs = 500L,
            ),
        )
        engine.frame(System.nanoTime())
        engine.press(2)
        assertEquals(0, engine.perfect)

        playhead.moveTo(1_700L)
        engine.frame(System.nanoTime())

        assertEquals(1, engine.perfect)
        assertEquals(0, engine.miss)
        assertTrue(engine.score > 0L)
    }

    @Test
    fun releasingAHoldEarlyIsAMiss() {
        val (_, engine) = run(
            RhythmNote(
                timeMs = 1_000L,
                lane = 2,
                type = RhythmNoteType.HOLD,
                durationMs = 500L,
            ),
        )
        engine.frame(System.nanoTime())
        engine.press(2)

        engine.release(2)

        assertEquals(RhythmJudgement.MISS, engine.lastJudgement)
        assertEquals(1, engine.miss)
        assertEquals(0, engine.perfect)
    }

    @Test
    fun tappingAnEmptyLaneIsIgnored() {
        val (_, engine) = run(RhythmNote(timeMs = 1_000L, lane = 0))
        engine.frame(System.nanoTime())

        engine.press(3)

        assertEquals(0, engine.miss)
        assertEquals(100, engine.accuracy)
    }

    @Test
    fun passingANoteWithoutTouchingItIsAMiss() {
        val (playhead, engine) = run(RhythmNote(timeMs = 1_000L, lane = 1))
        engine.frame(System.nanoTime())

        playhead.moveTo(2_000L)
        engine.frame(System.nanoTime())

        assertEquals(1, engine.miss)
        assertEquals(0, engine.combo)
    }

    @Test
    fun clockEasesReportsInsteadOfSnappingTheNotes() {
        val base = System.nanoTime()
        val playhead = PlaybackPosition()
        playhead.report(1_000L, base)
        val chart = RhythmChart(
            chartId = "clock",
            songKey = "clock",
            difficulty = RhythmDifficulty.NORMAL,
            generatorVersion = 1,
            durationMs = 60_000L,
            bpm = 120.0,
            firstBeatMs = 0.0,
            notes = listOf(RhythmNote(timeMs = 30_000L, lane = 0)),
        )
        val engine = RhythmGameEngine(chart, playhead, 0)
        val times = mutableListOf<Long>()

        fun tick(reportPosition: Long? = null) {
            val now = System.nanoTime()
            if (reportPosition != null) playhead.report(reportPosition, now)
            engine.frame(now)
            times += engine.timeMs
        }

        tick()
        repeat(24) {
            Thread.sleep(16L)
            tick()
        }
        // Player-event syncs can re-report the same position with newer
        // timestamps. None of them means the song moved.
        repeat(3) {
            Thread.sleep(16L)
            tick(1_000L)
        }
        // The next real reading shows the player covered less ground than the
        // clock did. Ease the difference; never jump the playhead backwards.
        Thread.sleep(16L)
        tick(1_300L)
        repeat(12) {
            Thread.sleep(16L)
            tick()
        }

        assertTrue(
            "playhead must never jump: $times",
            times.zipWithNext().all { (before, after) -> after >= before && after - before <= 60L },
        )
        assertTrue("clock should have eased forward: ${engine.timeMs}", engine.timeMs > 1_500L)

        // A real seek is the one exception: it lands at once.
        playhead.seeks++
        tick(5_000L)
        assertTrue(engine.timeMs in 5_000L..5_100L)
    }

    @Test
    fun handoffStopsTheRunBeforeTheFinalMix() {
        val playhead = PlaybackPosition()
        playhead.report(0L, System.nanoTime())
        val chart = RhythmChart(
            chartId = "handoff",
            songKey = "handoff",
            difficulty = RhythmDifficulty.NORMAL,
            generatorVersion = 1,
            durationMs = 60_000L,
            bpm = 120.0,
            firstBeatMs = 0.0,
            notes = listOf(
                RhythmNote(timeMs = 48_500L, lane = 0),
                RhythmNote(timeMs = 49_100L, lane = 1),
                RhythmNote(timeMs = 58_000L, lane = 2),
            ),
        )
        val engine = RhythmGameEngine(chart, playhead, 0, handoffAtMs = 50_000L)

        // The last second before the handoff is silent: no note starts inside
        // it, and nothing the player already passed is left to be missed.
        assertEquals(listOf(48_500L), engine.notes.map { it.timeMs })

        engine.frame(System.nanoTime())
        playhead.moveTo(49_000L)
        engine.frame(System.nanoTime())
        assertFalse(engine.handoff)
        assertFalse(engine.finished)

        playhead.moveTo(50_100L)
        engine.frame(System.nanoTime())
        assertTrue(engine.handoff)
        assertTrue(engine.finished)
    }
}
