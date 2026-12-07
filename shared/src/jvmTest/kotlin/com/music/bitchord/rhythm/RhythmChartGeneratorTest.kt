package com.music.bitchord.rhythm

import com.music.bitchord.playback.smart.BeatSide
import com.music.bitchord.playback.smart.CurveWindow
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RhythmChartGeneratorTest {

    private fun analysis(): TrackAnalysis = TrackAnalysis(
        status = TrackAnalysis.STATUS_READY,
        trackId = "song-1",
        duration = 60.0,
        bpm = 120.0,
        beatInterval = 0.5,
        beatConfidence = 0.9,
        firstBeat = 0.25,
        contentEndTime = 58.0,
        audibleStartTime = 0.0,
        downbeats = listOf(0.25, 2.25, 4.25),
        energyCurve = (0..58).map { EnergySample(it.toDouble(), 0.4 + 0.3 * kotlin.math.sin(it.toDouble())) },
        levelWindows = listOf(
            CurveWindow(0.0, 10.0, FloatArray(600) { 0.55f + 0.25f * kotlin.math.sin(it / 18f).toFloat() }),
        ),
    )

    @Test
    fun generatesAStableChart() {
        val a = RhythmChartGenerator.generate("song-1", RhythmDifficulty.NORMAL, analysis(), 60_000L)
        val b = RhythmChartGenerator.generate("song-1", RhythmDifficulty.NORMAL, analysis(), 60_000L)

        assertTrue(a != null)
        assertEquals(a, b)
        assertEquals("song-1", a.songKey)
        assertTrue(a.notes.isNotEmpty())
        assertTrue(a.notes.first().timeMs <= a.notes.last().timeMs)
    }

    @Test
    fun harderDifficultiesAreDenser() {
        fun count(difficulty: RhythmDifficulty) = RhythmChartGenerator.generate(
            "song-1", difficulty, analysis(), 60_000L,
        )!!.notes.size

        val easy = count(RhythmDifficulty.EASY)
        val normal = count(RhythmDifficulty.NORMAL)
        val expert = count(RhythmDifficulty.EXPERT)

        assertTrue(easy < normal, "easy=$easy normal=$normal")
        assertTrue(normal < expert, "normal=$normal expert=$expert")
    }

    @Test
    fun enforcesPerLaneSpacing() {
        val chart = RhythmChartGenerator.generate("song-1", RhythmDifficulty.EXPERT, analysis(), 60_000L)!!
        val last = LongArray(4) { -1_000_000L }
        for (note in chart.notes) {
            if (note.type == RhythmNoteType.HOLD) continue
            assertTrue(note.timeMs - last[note.lane] >= 100L, "lane ${note.lane} at ${note.timeMs} too close")
            last[note.lane] = note.timeMs
        }
    }

    @Test
    fun leavesARunwayBeforeTheFirstNote() {
        val chart = RhythmChartGenerator.generate("song-1", RhythmDifficulty.NORMAL, analysis(), 60_000L)!!
        assertTrue(chart.notes.first().timeMs >= 2_800L, "first note at ${chart.notes.first().timeMs}ms")
    }

    @Test
    fun refusesUnusableAnalysis() {
        val empty = TrackAnalysis(trackId = "song-1")
        assertEquals(null, RhythmChartGenerator.generate("song-1", RhythmDifficulty.NORMAL, empty, 60_000L))
    }

    @Test
    fun modelBeatsAreMergedIntoTheGrid() {
        val source = analysis().copy(
            headBeats = BeatSide(
                beats = listOf(0.11, 0.63, 1.14, 1.66),
                downbeats = listOf(0.11),
                bpm = 116.0,
                confidence = 0.8,
            ),
        )
        val beats = RhythmChartGenerator.beatTimes(source, 0.0, 8.0, 0.5)
        assertTrue(beats.any { kotlin.math.abs(it - 0.11) < 0.01 })
        assertTrue(beats.any { kotlin.math.abs(it - 1.14) < 0.01 })
    }
}
