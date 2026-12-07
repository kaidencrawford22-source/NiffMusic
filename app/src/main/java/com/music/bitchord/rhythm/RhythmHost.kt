package com.music.bitchord.rhythm

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.model.Song
import com.music.bitchord.playback.PlaybackPosition
import com.music.bitchord.rhythm.RhythmScore
import com.music.bitchord.ui.rhythm.RhythmGameScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The app-wide home for the rhythm feature.
 *
 * It lives outside `BitChordApp` on purpose: the activity's composable has a
 * hard slot budget, and the controller's flows and callbacks would otherwise
 * be captured by some of its largest lambdas. The only things MainActivity
 * needs are this object's flows, two button callbacks and [Content].
 */
object RhythmHost {

    /** Stop scoring this far ahead of the track's end, before the mix begins. */
    private const val HANDOFF_LEAD_MS = 5_000L

    private var controller: RhythmController? = null

    // Safe defaults for the frames between onCreate and the first composition.
    private val fallbackStatus = MutableStateFlow<RhythmStatus>(RhythmStatus.Idle)
    private val fallbackShowButton = MutableStateFlow(true)
    private val fallbackGameOpen = MutableStateFlow(false)

    fun init(context: Context) {
        RhythmSettings.init(context)
        if (controller == null) controller = RhythmController(context.applicationContext)
    }

    val status: StateFlow<RhythmStatus> get() = controller?.status ?: fallbackStatus
    val showButton: StateFlow<Boolean> get() = controller?.showButton ?: fallbackShowButton
    val gameOpen: StateFlow<Boolean> get() = controller?.gameOpen ?: fallbackGameOpen

    /** Called by either mini-player pill; does nothing when there is no song. */
    fun open(song: Song?, nextSongs: List<Song> = emptyList()) {
        if (song != null) controller?.openOrGenerate(song, nextSongs)
    }

    fun retry() = controller?.retry()

    fun handoff(score: RhythmScore) = controller?.handoff(score)

    fun close() = controller?.closeGame()

    /**
     * Drawn last in the player's surface, so the game covers the player and
     * takes its back presses before the sheet's own handlers see them.
     */
    @Composable
    fun Content(
        playhead: PlaybackPosition,
        durationMs: Long,
        onRestart: () -> Unit,
        modifier: Modifier = Modifier,
    ) {
        val active = controller ?: return
        SideEffect { active.onRestart = onRestart }
        val open by active.gameOpen.collectAsStateWithLifecycle()
        val chart by active.chart.collectAsStateWithLifecycle()
        val options by active.options.collectAsStateWithLifecycle()
        val canHandoff by active.canHandoff.collectAsStateWithLifecycle()
        val currentChart = chart
        if (open && currentChart != null) {
            // A run on the last queued song finishes normally instead of
            // counting down into a game that will never start.
            val handoffAtMs = (durationMs - HANDOFF_LEAD_MS)
                .takeIf { canHandoff && it > 0L }
            RhythmGameScreen(
                chart = currentChart,
                playhead = playhead,
                options = options,
                handoffAtMs = handoffAtMs,
                onOptionsChange = { active.updateOptions(it) },
                onExit = { active.closeGame() },
                onFinish = { active.finishGame(it) },
                onHandoff = { active.handoff(it) },
                modifier = modifier,
            )
        }
    }
}
