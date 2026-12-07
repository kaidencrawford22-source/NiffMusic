package com.music.bitchord.rhythm

import kotlinx.serialization.Serializable

/** How busy a generated chart is. */
@Serializable
enum class RhythmDifficulty {
    EASY,
    NORMAL,
    HARD,
    EXPERT,
}

/** What the player has to do when a note reaches the line. */
@Serializable
enum class RhythmNoteType {
    TAP,
    HOLD,
}

@Serializable
data class RhythmNote(
    val timeMs: Long,
    val lane: Int,
    val type: RhythmNoteType = RhythmNoteType.TAP,
    val durationMs: Long = 0L,
    val accent: Boolean = false,
)

/**
 * A deterministic, offline-generated note chart for one song.
 *
 * [songKey] is the stable track identity (normally `Song.videoId`, with a
 * local-file variant for MediaStore tracks). [chartId] may include the
 * difficulty so several versions of the same song can be cached side by side.
 */
@Serializable
data class RhythmChart(
    val schemaVersion: Int = SCHEMA_VERSION,
    val chartId: String,
    val songKey: String,
    val difficulty: RhythmDifficulty,
    val generatorVersion: Int,
    val durationMs: Long,
    val bpm: Double,
    val firstBeatMs: Double,
    val offsetMs: Int = 0,
    val notes: List<RhythmNote> = emptyList(),
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

@Serializable
data class RhythmScore(
    val score: Long = 0L,
    val accuracy: Double = 0.0,
    val maxCombo: Int = 0,
    val perfect: Int = 0,
    val great: Int = 0,
    val good: Int = 0,
    val miss: Int = 0,
    val completed: Boolean = false,
)

/** The small set of options the game reads; stored by the phone host. */
data class RhythmGameOptions(
    val difficulty: RhythmDifficulty = RhythmDifficulty.NORMAL,
    val noteSpeed: Float = 1f,
    val offsetMs: Int = 0,
    val haptics: Boolean = true,
)

enum class RhythmJudgement {
    PERFECT,
    GREAT,
    GOOD,
    MISS,
}

object RhythmJudge {
    // Phone screens and fingers are imprecise: a quarter-second window still
    // reads as "on the beat" to a person watching the note cross the line, and
    // it keeps a slightly late tap from feeling like a bug.
    const val PERFECT_MS = 70
    const val GREAT_MS = 125
    const val GOOD_MS = 190

    fun judge(deltaMs: Long): RhythmJudgement = when (kotlin.math.abs(deltaMs)) {
        in 0..PERFECT_MS -> RhythmJudgement.PERFECT
        in (PERFECT_MS + 1)..GREAT_MS -> RhythmJudgement.GREAT
        in (GREAT_MS + 1)..GOOD_MS -> RhythmJudgement.GOOD
        else -> RhythmJudgement.MISS
    }

    fun points(judgement: RhythmJudgement, combo: Int): Long {
        val comboBonus = combo.coerceIn(0, 100).toLong() * 5L
        return when (judgement) {
            RhythmJudgement.PERFECT -> 1_000L + comboBonus
            RhythmJudgement.GREAT -> 700L + comboBonus
            RhythmJudgement.GOOD -> 400L + (comboBonus / 2L)
            RhythmJudgement.MISS -> 0L
        }
    }

    fun accuracyWeight(judgement: RhythmJudgement): Double = when (judgement) {
        RhythmJudgement.PERFECT -> 1.0
        RhythmJudgement.GREAT -> 0.75
        RhythmJudgement.GOOD -> 0.4
        RhythmJudgement.MISS -> 0.0
    }
}
