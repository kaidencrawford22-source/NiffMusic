package com.music.bitchord.rhythm

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Stable
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.durationMillis
import com.music.bitchord.download.Downloads
import com.music.bitchord.playback.smart.AnalysisStore
import com.music.bitchord.playback.smart.TrackAnalyzerBridge
import com.music.bitchord.playback.smart.TrackAnalysis
import com.music.bitchord.rhythm.RhythmChartGenerator.generate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** What the pill button and the game need to know about chart preparation. */
sealed interface RhythmStatus {
    data object Idle : RhythmStatus
    data class Generating(val songKey: String) : RhythmStatus
    data class Ready(val chart: RhythmChart) : RhythmStatus
    data object NeedDownload : RhythmStatus
    data class Error(val message: String) : RhythmStatus
}

/**
 * Owns the rhythm feature's state outside `BitChordApp`: chart preparation,
 * the game's open/closed state, and settings. Keeping this in one object also
 * keeps the activity's slot budget intact.
 */
@Stable
class RhythmController(private val context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val chartStore = RhythmChartStore
    private val scoreStore = RhythmScoreStore
    private val analysisStore = AnalysisStore { app.filesDir }

    private var generationJob: Job? = null
    private var currentSong: Song? = null
    /** The rest of the playing queue, so a run can hand straight to the next song. */
    private var upcoming: List<Song> = emptyList()

    /**
     * Set by the host while the game surface is up. A run always starts at the
     * head of the track, including when the difficulty changes mid-run, so the
     * generated chart stays in step with the music rather than meeting a listener
     * who joined three minutes in.
     */
    var onRestart: (() -> Unit)? = null

    private val _status = MutableStateFlow<RhythmStatus>(RhythmStatus.Idle)
    val status: StateFlow<RhythmStatus> = _status.asStateFlow()

    private val _chart = MutableStateFlow<RhythmChart?>(null)
    val chart: StateFlow<RhythmChart?> = _chart.asStateFlow()

    private val _gameOpen = MutableStateFlow(false)
    val gameOpen: StateFlow<Boolean> = _gameOpen.asStateFlow()

    private val _lastScore = MutableStateFlow<RhythmScore?>(null)
    val lastScore: StateFlow<RhythmScore?> = _lastScore.asStateFlow()

    /** Whether the active run has another queued song to hand off to. */
    private val _canHandoff = MutableStateFlow(false)
    val canHandoff: StateFlow<Boolean> = _canHandoff.asStateFlow()

    val options: StateFlow<RhythmGameOptions> get() = RhythmSettings.options
    val showButton: StateFlow<Boolean> get() = RhythmSettings.showButton

    /** Called by the mini pill: generate if needed, then open the game. */
    fun openOrGenerate(song: Song, nextSongs: List<Song> = emptyList()) {
        currentSong = song
        upcoming = nextSongs
        _canHandoff.value = nextSongs.isNotEmpty()
        prepare(song, openWhenReady = true, restart = true)
    }

    fun retry() {
        currentSong?.let { prepare(it, openWhenReady = true, restart = true) }
    }

    fun setDifficulty(value: RhythmDifficulty) {
        RhythmSettings.setDifficulty(value)
        currentSong?.let { prepare(it, openWhenReady = false, restart = true) }
    }

    /** Applies one options snapshot from the in-game settings panel. */
    fun updateOptions(next: RhythmGameOptions) {
        val previous = RhythmSettings.options.value
        RhythmSettings.setNoteSpeed(next.noteSpeed)
        RhythmSettings.setOffsetMs(next.offsetMs)
        RhythmSettings.setHaptics(next.haptics)
        if (previous.difficulty != next.difficulty) {
            setDifficulty(next.difficulty)
        }
    }

    fun setShowButton(value: Boolean) = RhythmSettings.setShowButton(value)

    fun closeGame() {
        _gameOpen.value = false
        _canHandoff.value = false
    }

    fun finishGame(score: RhythmScore) {
        saveScore(score)
        _gameOpen.value = false
        _canHandoff.value = false
    }

    /**
     * The current song is mixing into the next one. Bank this run's score, then
     * prepare the following song's chart and reopen without rewinding playback.
     */
    fun handoff(score: RhythmScore) {
        saveScore(score)
        val next = upcoming.firstOrNull()
        if (next == null) {
            _gameOpen.value = false
            _canHandoff.value = false
            return
        }
        upcoming = upcoming.drop(1)
        _canHandoff.value = upcoming.isNotEmpty()
        currentSong = next
        // Let the finished chart leave the screen while the next one is made.
        _chart.value = null
        prepare(next, openWhenReady = true, restart = false)
    }

    private fun saveScore(score: RhythmScore) {
        val song = currentSong
        val difficulty = RhythmSettings.options.value.difficulty
        _lastScore.value = if (song != null) {
            scoreStore.saveIfBetter(app, songKey(song), difficulty, score)
        } else {
            score
        }
    }

    fun dispose() {
        generationJob?.cancel()
        generationJob = null
        scope.launch { /* keeps the scope's job from being garbage-collected mid-feature */ }
    }

    private fun prepare(song: Song, openWhenReady: Boolean, restart: Boolean) {
        generationJob?.cancel()
        val key = songKey(song)
        val difficulty = RhythmSettings.options.value.difficulty
        val chartId = RhythmChartGenerator.chartId(key, difficulty)

        _status.value = RhythmStatus.Generating(key)
        generationJob = scope.launch {
            val result = runCatching { loadOrCreate(song, key, chartId, difficulty) }
                .getOrElse { RhythmStatus.Error(it.message ?: "Could not make a chart") }
            _status.value = result
            if (result is RhythmStatus.Ready) {
                _chart.value = result.chart
                if (restart) onRestart?.invoke()
                if (openWhenReady) _gameOpen.value = true
            }
        }
    }

    private suspend fun loadOrCreate(
        song: Song,
        key: String,
        chartId: String,
        difficulty: RhythmDifficulty,
    ): RhythmStatus {
        val cached = withContext(Dispatchers.IO) { chartStore.load(app, chartId) }
        if (cached != null) return RhythmStatus.Ready(cached)

        val duration = song.durationMillis().takeIf { it > 0L } ?: 180_000L
        var analysis = withContext(Dispatchers.IO) { analysisStore.load(key) }
        if (analysis == null || !analysis.isUsable) {
            analysis = TrackAnalyzerBridge.instance?.analysisFor(key)?.takeIf { it.isUsable }
        }

        if (analysis == null || !analysis.isUsable) {
            val analyzer = TrackAnalyzerBridge.instance
            val uri = localUri(song)
            if (analyzer == null || uri == null) return RhythmStatus.NeedDownload

            analyzer.request(key, uri, duration / 1000.0)
            analysis = withTimeoutOrNull(120_000L) {
                while (true) {
                    val ready = analyzer.analysisFor(key)
                    if (ready.isUsable) return@withTimeoutOrNull ready
                    delay(300L)
                }
                @Suppress("UNREACHABLE_CODE")
                null
            }
        }

        if (analysis == null || !analysis.isUsable) return RhythmStatus.NeedDownload
        val chart = generate(key, difficulty, analysis, duration)
            ?: return RhythmStatus.Error("No beat map could be made for this song")
        withContext(Dispatchers.IO) { chartStore.save(app, chart) }
        return RhythmStatus.Ready(chart)
    }

    private suspend fun localUri(song: Song): Uri? {
        Downloads.savedUri(app, song.videoId)?.let { return it }
        val raw = song.localUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: song.localPath?.takeIf { it.isNotBlank() }?.let { Uri.fromFile(File(it)) }
            ?: return null
        return when (raw.scheme?.lowercase()) {
            "file", "content" -> raw
            else -> null
        }
    }

    private fun songKey(song: Song): String {
        val base = song.videoId.ifBlank { "${song.title} — ${song.artist}" }
        val local = base.startsWith("content://") || base.startsWith("file://")
        return if (local) "$base@${song.localDateModifiedSeconds}" else base
    }

    private fun TrackAnalysis?.isUsable(): Boolean = this?.isUsable == true
}
