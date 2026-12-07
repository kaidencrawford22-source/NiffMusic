package com.music.bitchord.rhythm

import android.content.Context
import kotlinx.serialization.json.Json

/** Keeps the best result per song and difficulty beside the other settings. */
object RhythmScoreStore {

    private const val PREFS = "rhythm_scores"
    private val json = Json { ignoreUnknownKeys = true }

    private fun key(songKey: String, difficulty: RhythmDifficulty): String =
        "$songKey:${difficulty.name}"

    fun load(context: Context, songKey: String, difficulty: RhythmDifficulty): RhythmScore? {
        val raw = prefs(context).getString(key(songKey, difficulty), null) ?: return null
        return runCatching { json.decodeFromString<RhythmScore>(raw) }.getOrNull()
    }

    fun saveIfBetter(
        context: Context,
        songKey: String,
        difficulty: RhythmDifficulty,
        score: RhythmScore,
    ): RhythmScore {
        val previous = load(context, songKey, difficulty)
        val best = if (previous != null && previous.score >= score.score) previous else score
        prefs(context).edit()
            .putString(key(songKey, difficulty), json.encodeToString(best))
            .apply()
        return best
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
