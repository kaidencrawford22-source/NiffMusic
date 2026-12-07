package com.music.bitchord.rhythm

import com.music.bitchord.playback.smart.CurveWindow
import com.music.bitchord.playback.smart.EnergySample
import com.music.bitchord.playback.smart.TrackAnalysis
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Turns the analysis Automix already stores into a playable four-lane chart.
 *
 * Nothing here decodes audio or touches the network. It is deliberately pure
 * and deterministic: the same analysis and difficulty always produce the same
 * notes, so a chart can be cached, versioned and reused offline.
 */
object RhythmChartGenerator {

    const val VERSION = 2

    /**
     * A run always restarts the song at zero. Notes at the very first beat were
     * therefore already at the hit line when the game opened, which felt like
     * being asked to tap before the screen had arrived. Leave a little runway:
     * the intro plays, the first notes come down from the top, then the run
     * begins. Charts for very short tracks skip it rather than lose half the
     * song.
     */
    private const val LEAD_IN_SECONDS = 2.8

    private data class Rules(
        val subdivisions: Int,
        val density: Float,
        val minGapMs: Long,
        val holdEvery: Int,
    )

    private fun rulesFor(difficulty: RhythmDifficulty): Rules = when (difficulty) {
        RhythmDifficulty.EASY -> Rules(1, 1f, 420L, 0)
        RhythmDifficulty.NORMAL -> Rules(2, 0.78f, 260L, 16)
        RhythmDifficulty.HARD -> Rules(4, 0.62f, 175L, 12)
        RhythmDifficulty.EXPERT -> Rules(4, 0.82f, 125L, 8)
    }

    fun chartId(songKey: String, difficulty: RhythmDifficulty): String =
        "$songKey:${difficulty.name}:v$VERSION"

    fun generate(
        songKey: String,
        difficulty: RhythmDifficulty,
        analysis: TrackAnalysis,
        durationMs: Long,
    ): RhythmChart? {
        if (!analysis.isUsable) return null
        val interval = analysis.beatInterval
            .takeIf { it > 0.05 && it < 4.0 }
            ?: (60.0 / analysis.bpm)
        if (interval <= 0.0 || interval > 2.0) return null

        val totalSeconds = durationMs / 1000.0
        val start = analysis.audibleStartTime
            ?.takeIf { it >= 0.0 && it < totalSeconds - 1.0 }
            ?: 0.0
        val end = analysis.contentEndTime
            .takeIf { it > start + 2.0 && it <= totalSeconds + 1.0 }
            ?: totalSeconds
        if (end - start < 4.0) return null

        val beats = beatTimes(analysis, start, end, interval)
        if (beats.size < 8) return null

        val leadIn = if (end - start >= LEAD_IN_SECONDS + 6.0) LEAD_IN_SECONDS else 0.0
        val firstPlayable = start + leadIn
        val rules = rulesFor(difficulty)
        val levels = normalizedLevels(analysis)
        val energyRange = energyBounds(analysis.energyCurve)
        val lastInLane = LongArray(4) { -1_000_000L }
        val notes = mutableListOf<RhythmNote>()

        for ((beatIndex, beat) in beats.withIndex()) {
            for (subdivision in 0 until rules.subdivisions) {
                val timeSec = beat + (subdivision.toDouble() * interval / rules.subdivisions)
                if (timeSec < firstPlayable || timeSec > end) continue
                val timeMs = (timeSec * 1000.0).toLong()

                val energy = levels.valueAt(timeSec) ?: normalizedCurve(analysis.energyCurve, timeSec, energyRange)
                val downbeat = beatIndex % 4 == 0 ||
                    analysis.downbeats.any { abs(it - timeSec) <= interval * 0.2 }

                // Downbeats always land. Off-beats only land where the track has
                // something to hit, and denser subdivisions need more evidence.
                if (subdivision > 0) {
                    val evidence = 0.3 + 0.7 * energy
                    val chance = rules.density * evidence *
                        if (rules.subdivisions > 2 && subdivision == 3) 0.8f else 1f
                    if (hash(beatIndex, subdivision, 17) > chance) continue
                }

                val lane = chooseLane(
                    beatIndex = beatIndex,
                    subdivision = subdivision,
                    timeMs = timeMs,
                    analysis = analysis,
                    energy = energy,
                    timeSec = timeSec,
                    lastInLane = lastInLane,
                    minGapMs = rules.minGapMs,
                ) ?: continue

                notes += RhythmNote(
                    timeMs = timeMs,
                    lane = lane,
                    type = RhythmNoteType.TAP,
                    accent = downbeat,
                )
                lastInLane[lane] = timeMs
            }
        }

        if (rules.holdEvery > 0) {
            val holdEnds = LongArray(4) { -1_000_000L }
            for (beatIndex in rules.holdEvery until beats.size step rules.holdEvery) {
                val beat = beats[beatIndex]
                if (beat < firstPlayable) continue
                val energy = levels.valueAt(beat) ?: 0.5
                if (energy < 0.4) continue
                val timeMs = (beat * 1000.0).toLong()
                val lengthBeats = if (hash(beatIndex, 0, 91) > 0.68) 2 else 1
                val duration = (interval * lengthBeats * 1000.0).toLong()
                val lane = (hash(beatIndex, 0, 53) * 4).toInt().coerceIn(0, 3)
                if (timeMs < holdEnds[lane]) continue

                // A hold owns its lane through a small guard on either side:
                // remove taps that would ask the same finger to do two things
                // at once, including one landing just before the hold.
                notes.removeAll {
                    it.lane == lane &&
                        it.timeMs >= timeMs - rules.minGapMs &&
                        it.timeMs <= timeMs + duration + rules.minGapMs
                }
                notes += RhythmNote(
                    timeMs = timeMs,
                    lane = lane,
                    type = RhythmNoteType.HOLD,
                    durationMs = duration,
                    accent = true,
                )
                holdEnds[lane] = timeMs + duration
            }
        }

        val sorted = notes.sortedWith(compareBy<RhythmNote> { it.timeMs }.thenBy { it.lane })
        if (sorted.size < 8) return null

        return RhythmChart(
            chartId = chartId(songKey, difficulty),
            songKey = songKey,
            difficulty = difficulty,
            generatorVersion = VERSION,
            durationMs = durationMs,
            bpm = analysis.bpm,
            firstBeatMs = (beats.first() * 1000.0),
            notes = sorted,
        )
    }

    /** Uniform grid, with Beat This's intro/outro grids replacing nearby beats. */
    internal fun beatTimes(
        analysis: TrackAnalysis,
        start: Double,
        end: Double,
        interval: Double,
    ): List<Double> {
        val grid = mutableListOf<Double>()
        var t = analysis.firstBeat
        if (!t.isFinite()) t = start
        while (t < start) t += interval
        while (t <= end + interval) {
            if (t >= start && t <= end) grid += t
            t += interval
        }

        val modelBeats = (analysis.headBeats?.beats.orEmpty() + analysis.tailBeats?.beats.orEmpty())
            .filter { it.isFinite() && it >= start && it <= end }
        if (modelBeats.isEmpty()) return grid

        val minSpacing = interval * 0.35
        val merged = (grid + modelBeats).sorted()
        val result = mutableListOf<Double>()
        for (beat in merged) {
            if (result.isEmpty() || beat - result.last() >= minSpacing) result += beat
        }
        return result
    }

    private fun chooseLane(
        beatIndex: Int,
        subdivision: Int,
        timeMs: Long,
        analysis: TrackAnalysis,
        energy: Double,
        timeSec: Double,
        lastInLane: LongArray,
        minGapMs: Long,
    ): Int? {
        val low = analysis.lowEnergyCurve.curveValueAt(timeSec) ?: (energy * 0.5)
        val high = (energy - low * 0.45).coerceIn(0.0, 1.0)
        val pick = hash(beatIndex, subdivision, 31)
        val preferred = when {
            low > high + 0.12 -> if (pick < 0.5) 0 else 1
            high > low + 0.12 -> if (pick < 0.5) 2 else 3
            else -> (pick * 4).toInt().coerceIn(0, 3)
        }

        // Try the musical lane first, then nearby lanes, so a busy passage
        // stays playable without flattening the low/high mapping completely.
        val order = listOf(preferred, (preferred + 1) % 4, (preferred + 3) % 4, (preferred + 2) % 4)
        return order.firstOrNull { lane -> timeMs - lastInLane[lane] >= minGapMs }
    }

    private fun hash(a: Int, b: Int, salt: Int): Float {
        var x = a * 73856093 + b * 19349663 + salt * 83492791
        x = (x xor (x shr 13)) * 1274126177
        x = x xor (x shr 16)
        return ((x.toLong() and 0x7fff_ffffL) / 2_147_483_647f).coerceIn(0f, 1f)
    }

    private class Levels(private val values: List<Double>, private val rate: Double, private val start: Double) {
        fun valueAt(time: Double): Double? {
            if (values.isEmpty() || rate <= 0.0) return null
            val index = ((time - start) * rate).toInt()
            return values.getOrNull(index)
        }
    }

    private fun normalizedLevels(analysis: TrackAnalysis): Levels {
        val window = analysis.levelWindows.firstOrNull()
        if (window != null && window.frameRate > 0.0 && window.values.isNotEmpty()) {
            var min = 1f
            var max = 0f
            for (v in window.values) {
                if (v < min) min = v
                if (v > max) max = v
            }
            val span = (max - min).toDouble().coerceAtLeast(0.05)
            return Levels(
                values = window.values.map { ((it - min) / span).toDouble().coerceIn(0.0, 1.0) },
                rate = window.frameRate,
                start = window.startTime,
            )
        }
        return Levels(emptyList(), 0.0, 0.0)
    }

    private data class Bounds(val min: Double, val max: Double)

    private fun energyBounds(curve: List<EnergySample>): Bounds {
        if (curve.isEmpty()) return Bounds(0.0, 1.0)
        var min = Double.MAX_VALUE
        var max = Double.MIN_VALUE
        for (point in curve) {
            if (point.energy < min) min = point.energy
            if (point.energy > max) max = point.energy
        }
        return Bounds(min, max)
    }

    private fun normalizedCurve(curve: List<EnergySample>, time: Double, bounds: Bounds): Double {
        val raw = curve.curveValueAt(time) ?: return 0.5
        return ((raw - bounds.min) / (bounds.max - bounds.min).coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)
    }

    private fun List<EnergySample>.curveValueAt(time: Double): Double? {
        if (size < 2) return null
        var low = 0
        var high = lastIndex
        while (low < high) {
            val mid = (low + high) / 2
            if (this[mid].time < time) low = mid + 1 else high = mid
        }
        val right = this[low]
        val left = this[max(0, low - 1)]
        val span = right.time - left.time
        if (span <= 0.0 || time < first().time || time > last().time) return null
        val t = ((time - left.time) / span).coerceIn(0.0, 1.0)
        return left.energy + (right.energy - left.energy) * t
    }

    private fun List<CurveWindow>.windowValueAt(time: Double): Double? {
        for (window in this) {
            if (time < window.startTime || time > window.endTime) continue
            val index = ((time - window.startTime) * window.frameRate).toInt()
            return window.values.getOrNull(index)?.toDouble()
        }
        return null
    }

    private fun Double.isFinite(): Boolean = !isNaN() && !isInfinite()
}
