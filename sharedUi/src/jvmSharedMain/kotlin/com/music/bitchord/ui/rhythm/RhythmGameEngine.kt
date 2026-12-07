package com.music.bitchord.ui.rhythm

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.music.bitchord.playback.PlaybackPosition
import com.music.bitchord.rhythm.RhythmChart
import com.music.bitchord.rhythm.RhythmJudgement
import com.music.bitchord.rhythm.RhythmNote
import com.music.bitchord.rhythm.RhythmNoteType
import com.music.bitchord.rhythm.RhythmScore
import com.music.bitchord.rhythm.RhythmJudge
import kotlin.math.abs

/** The frame-driven state of one play-through. No playback control lives here. */
internal class RhythmGameEngine(
    private val chart: RhythmChart,
    private val playhead: PlaybackPosition,
    private val offsetMs: Int,
    /** When the host wants the run to stop so the next song can take over. */
    private val handoffAtMs: Long? = null,
) {
    private val clock = RhythmClock(playhead)
    // Leave a quiet beat before the handoff instead of cutting off mid-note:
    // nothing may start, or still be held, inside the final second.
    private val activeNotes: List<RhythmNote> = handoffAtMs?.let { cutoff ->
        val quietAt = cutoff - QUIET_TAIL_MS
        chart.notes.filter { it.timeMs + it.durationMs <= quietAt }
    } ?: chart.notes
    private val resolved = BooleanArray(activeNotes.size)
    private var missCursor = 0

    /** The active hold note in each lane, and the judgement earned at its head. */
    private val holdNote = IntArray(4) { -1 }
    private val holdJudgement = IntArray(4) { -1 }
    private val holdStart = LongArray(4)

    var timeMs by mutableLongStateOf(0L)
        private set
    var score by mutableLongStateOf(0L)
        private set
    var combo by mutableIntStateOf(0)
        private set
    var maxCombo by mutableIntStateOf(0)
        private set
    var perfect by mutableIntStateOf(0)
        private set
    var great by mutableIntStateOf(0)
        private set
    var good by mutableIntStateOf(0)
        private set
    var miss by mutableIntStateOf(0)
        private set
    var lastJudgement by mutableStateOf<RhythmJudgement?>(null)
        private set
    var lastJudgeLane by mutableIntStateOf(-1)
        private set
    var lastJudgeAtMs by mutableLongStateOf(-1_000L)
        private set
    /** Bumped on every hit, miss and hold completion so visuals can react once each. */
    var judgeSerial by mutableLongStateOf(0L)
        private set
    var finished by mutableStateOf(false)
        private set
    /** True when the run stopped for the next song rather than reaching its own result. */
    var handoff by mutableStateOf(false)
        private set

    /** Read by the lane canvas; the chart itself is immutable. */
    val notes: List<RhythmNote> get() = activeNotes

    private var judged = 0
    private var weight = 0.0

    val accuracy: Int
        get() = if (judged == 0) 100 else ((weight / judged) * 100).toInt()

    fun frame(frameNanos: Long) {
        timeMs = clock.frame(frameNanos).coerceAtLeast(0L) - offsetMs

        for (lane in 0 until 4) {
            val index = holdNote[lane]
            if (index < 0) continue
            val note = activeNotes[index]
            if (timeMs >= note.timeMs + note.durationMs - HOLD_RELEASE_GRACE_MS) {
                finishHold(lane, note, RhythmJudgement.entries.getOrElse(holdJudgement[lane]) { RhythmJudgement.GOOD })
            }
        }

        while (missCursor < activeNotes.size &&
            activeNotes[missCursor].timeMs < timeMs - RhythmJudge.GOOD_MS
        ) {
            if (!resolved[missCursor]) registerMiss(activeNotes[missCursor].lane)
            missCursor++
        }

        val handoffDue = handoffAtMs != null && timeMs >= handoffAtMs
        if (handoffDue) {
            // The fading mix into the next track makes the playhead unreliable.
            // Close this run before it starts instead of scoring against a
            // song that is already on its way out.
            handoff = true
            finished = true
        } else {
            val lastNote = activeNotes.lastOrNull()?.timeMs ?: 0L
            if (!finished && (timeMs >= chart.durationMs || timeMs > lastNote + 2_000L)) {
                finished = true
            }
        }
    }

    /** A finger going down in [lane]: hit the nearest note, or begin its hold. */
    fun press(lane: Int) {
        if (finished) return
        // A tap on an empty lane is ignored, not punished. Stray fingers are
        // part of holding a phone; the note that was actually missed will be
        // counted when it passes the line.
        val index = nearestNote(lane) ?: return
        val note = activeNotes[index]
        val judgement = RhythmJudge.judge(abs(note.timeMs - timeMs))
        resolved[index] = true
        if (note.type == RhythmNoteType.HOLD) {
            holdNote[lane] = index
            holdJudgement[lane] = judgement.ordinal
            holdStart[lane] = timeMs
            lastJudgement = judgement
            lastJudgeLane = lane
            lastJudgeAtMs = timeMs
            // Light the lane as soon as the hold is caught; the score lands at
            // its tail, but the visual response should not wait that long.
            judgeSerial++
        } else {
            registerHit(judgement, note, lane)
        }
    }

    /** A finger lifting from [lane]: an early release breaks the hold it started. */
    fun release(lane: Int) {
        val index = holdNote[lane]
        if (index < 0) return
        val note = activeNotes[index]
        val held = timeMs - maxOf(holdStart[lane], note.timeMs)
        if (held >= note.durationMs - HOLD_RELEASE_GRACE_MS) {
            finishHold(lane, note, RhythmJudgement.entries.getOrElse(holdJudgement[lane]) { RhythmJudgement.GOOD })
        } else {
            holdNote[lane] = -1
            holdJudgement[lane] = -1
            registerMiss(lane)
        }
    }

    /**
     * Programmatic tap, used by previews and tests. Unlike a real finger it
     * completes a hold without waiting for a release.
     */
    fun tap(lane: Int) {
        if (finished) return
        // A tap on an empty lane is ignored, not punished. Stray fingers are
        // part of holding a phone; the note that was actually missed will be
        // counted when it passes the line.
        val index = nearestNote(lane) ?: return
        val note = activeNotes[index]
        resolved[index] = true
        registerHit(RhythmJudge.judge(abs(note.timeMs - timeMs)), note, lane)
    }

    fun result(): RhythmScore = RhythmScore(
        score = score,
        accuracy = accuracy / 100.0,
        maxCombo = maxCombo,
        perfect = perfect,
        great = great,
        good = good,
        miss = miss,
        completed = finished,
    )

    private fun nearestNote(lane: Int): Int? {
        var best = -1
        var bestDelta = Long.MAX_VALUE
        for (index in activeNotes.indices) {
            val note = activeNotes[index]
            if (resolved[index] || note.lane != lane) continue
            if (note.timeMs < timeMs - RhythmJudge.GOOD_MS) continue
            if (note.timeMs > timeMs + RhythmJudge.GOOD_MS) break
            val delta = abs(note.timeMs - timeMs)
            if (delta < bestDelta) {
                best = index
                bestDelta = delta
            }
        }
        return best.takeIf { it >= 0 }
    }

    private fun finishHold(lane: Int, note: RhythmNote, judgement: RhythmJudgement) {
        holdNote[lane] = -1
        holdJudgement[lane] = -1
        registerHit(judgement, note, lane)
    }

    private fun registerHit(judgement: RhythmJudgement, note: RhythmNote, lane: Int) {
        judged++
        weight += RhythmJudge.accuracyWeight(judgement)
        combo++
        if (combo > maxCombo) maxCombo = combo
        score += RhythmJudge.points(judgement, combo) + if (note.accent) 100L else 0L
        when (judgement) {
            RhythmJudgement.PERFECT -> perfect++
            RhythmJudgement.GREAT -> great++
            RhythmJudgement.GOOD -> good++
            RhythmJudgement.MISS -> miss++
        }
        lastJudgement = judgement
        lastJudgeLane = lane
        lastJudgeAtMs = timeMs
        judgeSerial++
    }

    private fun registerMiss(lane: Int) {
        judged++
        miss++
        combo = 0
        lastJudgement = RhythmJudgement.MISS
        lastJudgeLane = lane
        lastJudgeAtMs = timeMs
        judgeSerial++
    }

    /**
     * Extrapolates the half-second playhead reports to every frame.
     *
     * A report is only useful when the player actually moved. The app also
     * reads the position on every player event, so a buffering or state change
     * can re-report the very same position with a newer timestamp. Treating
     * those as fresh samples made the clock run ahead and then snap backwards
     * by a hundred-odd milliseconds when the next real reading arrived — quite
     * visible when a note travels most of the screen in 1.8 seconds.
     *
     * Now only a forward move contributes, distance is compared with the time
     * it took, and any mismatch is spent a fraction of a millisecond per frame
     * instead of jumping. Only an explicit seek is allowed to move the clock
     * outright.
     */
    private class RhythmClock(private val playhead: PlaybackPosition) {
        private var displayedMs = 0.0
        private var lastNowMs = Double.NaN
        private var lastReported = -1L
        private var lastSampled = Double.NaN
        private var lastSeeks = -1

        /** How far our extrapolation has drifted from the player, paid back over time. */
        private var driftMs = 0.0

        fun frame(frameNanos: Long): Long {
            // A vsync stamp is on System.nanoTime's clock on Android, but the
            // desktop has been known to hand over a different epoch. Choose
            // whichever clock actually matches the playhead's sample instead
            // of letting a seconds-wide gap get clamped into a fake half-second.
            val systemNanos = System.nanoTime()
            val nowNanos = if (abs(systemNanos - frameNanos) < SAME_CLOCK_NANOS) {
                frameNanos
            } else {
                systemNanos
            }
            val nowMs = nowNanos / 1_000_000.0
            val reported = playhead.positionMs.coerceAtLeast(0L)
            val sampled = if (playhead.sampledAtNanos > 0L) {
                playhead.sampledAtNanos / 1_000_000.0
            } else {
                nowMs
            }
            val advancing = playhead.advancing
            val step = if (lastNowMs.isNaN()) 0.0 else (nowMs - lastNowMs).coerceIn(0.0, 250.0)
            val seeking = playhead.seeks != lastSeeks

            when {
                lastReported < 0L || lastNowMs.isNaN() || seeking -> {
                    displayedMs = reported.toDouble() +
                        if (advancing) (nowMs - sampled).coerceIn(0.0, 500.0) else 0.0
                    driftMs = 0.0
                    lastReported = reported
                    lastSampled = sampled
                }

                !advancing -> {
                    displayedMs = reported.toDouble()
                    driftMs = 0.0
                    lastReported = reported
                    lastSampled = sampled
                }

                else -> {
                    if (reported > lastReported && sampled >= lastSampled) {
                        // A genuine movement: compare the ground the player
                        // covered with the time in which it covered it.
                        val expected = sampled - lastSampled
                        val actual = (reported - lastReported).toDouble()
                        driftMs = (driftMs + (actual - expected) * CORRECTION)
                            .coerceIn(-MAX_DRIFT_MS, MAX_DRIFT_MS)
                        lastReported = reported
                        lastSampled = sampled
                    }
                    // Equal, stale or out-of-order positions say nothing about
                    // the song's clock. Keep the last real sample and carry on.
                    // Never take more back than the frame advanced: a late or
                    // oddly dated report must not make notes travel upwards.
                    val driftStep = driftMs.coerceIn(-step, MAX_DRIFT_PER_FRAME_MS)
                    displayedMs += step + driftStep
                    driftMs -= driftStep
                }
            }

            lastNowMs = nowMs
            lastSeeks = playhead.seeks
            return displayedMs.toLong().coerceAtLeast(0L)
        }
    }

    private companion object {
        /** A note-free breather before the handoff so the run does not cut mid-tap. */
        const val QUIET_TAIL_MS = 1_000L
        const val HOLD_RELEASE_GRACE_MS = 140L
        const val SAME_CLOCK_NANOS = 250_000_000L
        const val CORRECTION = 0.35
        const val MAX_DRIFT_MS = 120.0
        const val MAX_DRIFT_PER_FRAME_MS = 0.75
    }
}
