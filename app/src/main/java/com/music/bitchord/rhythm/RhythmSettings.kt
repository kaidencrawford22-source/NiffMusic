package com.music.bitchord.rhythm

import android.content.Context
import com.music.bitchord.rhythm.RhythmDifficulty
import com.music.bitchord.rhythm.RhythmGameOptions
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Small rhythm preferences, stored in the app's main preference file. */
object RhythmSettings {

    private const val KEY_DIFFICULTY = "rhythm_difficulty"
    private const val KEY_SPEED = "rhythm_note_speed"
    private const val KEY_OFFSET = "rhythm_offset_ms"
    private const val KEY_HAPTICS = "rhythm_haptics"
    private const val KEY_SHOW = "rhythm_show_button"

    private var prefs: android.content.SharedPreferences? = null

    private val _options = MutableStateFlow(RhythmGameOptions())
    val options: StateFlow<RhythmGameOptions> = _options.asStateFlow()

    private val _showButton = MutableStateFlow(true)
    val showButton: StateFlow<Boolean> = _showButton.asStateFlow()

    fun init(context: Context) {
        if (prefs != null) return
        val store = context.applicationContext.getSharedPreferences("bitchord_settings", Context.MODE_PRIVATE)
        prefs = store
        val current = _options.value
        _options.value = current.copy(
            difficulty = runCatching {
                RhythmDifficulty.valueOf(store.getString(KEY_DIFFICULTY, current.difficulty.name)!!)
            }.getOrDefault(current.difficulty),
            noteSpeed = store.getFloat(KEY_SPEED, current.noteSpeed).coerceIn(0.5f, 2.5f),
            offsetMs = store.getInt(KEY_OFFSET, current.offsetMs).coerceIn(-250, 250),
            haptics = store.getBoolean(KEY_HAPTICS, current.haptics),
        )
        _showButton.value = store.getBoolean(KEY_SHOW, true)
    }

    fun setDifficulty(value: RhythmDifficulty) {
        _options.value = _options.value.copy(difficulty = value)
        prefs?.edit()?.putString(KEY_DIFFICULTY, value.name)?.apply()
    }

    fun setNoteSpeed(value: Float) {
        val speed = value.coerceIn(0.5f, 2.5f)
        _options.value = _options.value.copy(noteSpeed = speed)
        prefs?.edit()?.putFloat(KEY_SPEED, speed)?.apply()
    }

    fun setOffsetMs(value: Int) {
        val offset = value.coerceIn(-250, 250)
        _options.value = _options.value.copy(offsetMs = offset)
        prefs?.edit()?.putInt(KEY_OFFSET, offset)?.apply()
    }

    fun setHaptics(value: Boolean) {
        _options.value = _options.value.copy(haptics = value)
        prefs?.edit()?.putBoolean(KEY_HAPTICS, value)?.apply()
    }

    fun setShowButton(value: Boolean) {
        _showButton.value = value
        prefs?.edit()?.putBoolean(KEY_SHOW, value)?.apply()
    }
}
