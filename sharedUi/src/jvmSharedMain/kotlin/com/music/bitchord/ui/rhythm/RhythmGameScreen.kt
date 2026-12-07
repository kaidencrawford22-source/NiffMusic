package com.music.bitchord.ui.rhythm

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.music.bitchord.playback.PlaybackPosition
import com.music.bitchord.rhythm.RhythmChart
import com.music.bitchord.rhythm.RhythmDifficulty
import com.music.bitchord.rhythm.RhythmGameOptions
import com.music.bitchord.rhythm.RhythmJudge
import com.music.bitchord.rhythm.RhythmJudgement
import com.music.bitchord.rhythm.RhythmScore
import com.music.bitchord.sharedui.resources.*
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.player.PlayerBackHandler
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.jetbrains.compose.resources.stringResource

private val LANE_COLORS = listOf(
    Color(0xFF4FC3F7),
    Color(0xFFB388FF),
    Color(0xFFFF80AB),
    Color(0xFFFFD54F),
)

/**
 * An instant, judgement-free answer to a finger landing.
 *
 * Scoring has to wait for the next frame clock reading, but a tap should never
 * feel like it went nowhere: the lane lights the moment the finger goes down,
 * whether or not there happened to be a note in the window.
 */
private class RhythmPressFeedback {
    private var version by mutableLongStateOf(0L)
    val tick: Long get() = version
    val downAtMs = LongArray(4) { Long.MIN_VALUE }

    fun down(lane: Int, nowMs: Long) {
        downAtMs[lane] = nowMs
        version++
    }
}

private const val MAX_PARTICLES = 96
private const val DUST_COUNT = 32
private const val PI_F = 3.14159265f

/**
 * All canvas atmosphere lives in fixed arrays.Effects are spawned once per
 * judgement, aged from timestamps on each draw and recycled in a ring, so a
 * busy chart never allocates or grows the composition while notes are moving.
 */
private class RhythmEffects {
    private val random = Random(20261122)

    private val x = FloatArray(MAX_PARTICLES)
    private val y = FloatArray(MAX_PARTICLES)
    private val vx = FloatArray(MAX_PARTICLES)
    private val vy = FloatArray(MAX_PARTICLES)
    private val bornAt = LongArray(MAX_PARTICLES)
    private val lifetime = LongArray(MAX_PARTICLES)
    private val radius = FloatArray(MAX_PARTICLES)
    private val particleLane = IntArray(MAX_PARTICLES)
    private val particleMiss = ByteArray(MAX_PARTICLES)
    private var cursor = 0
    private var seenSerial = 0L

    private val dustX = FloatArray(DUST_COUNT) { random.nextFloat() }
    private val dustPhase = FloatArray(DUST_COUNT) { random.nextFloat() }
    private val dustSpeed = FloatArray(DUST_COUNT) { 0.5f + random.nextFloat() }

    /** Spawn one burst when the engine reports a new hit or miss. */
    fun observe(engine: RhythmGameEngine, nowMs: Long, laneWidth: Float, hitY: Float) {
        val serial = engine.judgeSerial
        if (serial == seenSerial) return
        seenSerial = serial

        val lane = engine.lastJudgeLane.coerceIn(0, 3)
        val miss = engine.lastJudgement == RhythmJudgement.MISS
        val centreX = (lane + 0.5f) * laneWidth
        val count = if (miss) 10 else 18

        repeat(count) {
            val index = cursor
            cursor = (cursor + 1) % MAX_PARTICLES
            // Hits fly up and outward; misses fall like spent embers.
            val angle = if (miss) random.nextFloat() * PI_F else PI_F + random.nextFloat() * PI_F
            val speed = laneWidth * (0.35f + random.nextFloat() * 0.9f)
            x[index] = centreX + (random.nextFloat() - 0.5f) * laneWidth * 0.32f
            y[index] = hitY
            vx[index] = cos(angle) * speed
            vy[index] = sin(angle) * speed * 0.8f
            bornAt[index] = nowMs
            lifetime[index] = 440L + (random.nextFloat() * 280L).toLong()
            radius[index] = (if (miss) 2f else 3f) + random.nextFloat() * 4f
            particleLane[index] = lane
            particleMiss[index] = if (miss) 1 else 0
        }
    }

    /** Coloured pools, drifting dust and dark edge vignettes. */
    fun DrawScope.drawAmbience(
        nowMs: Long,
        width: Float,
        height: Float,
        laneWidth: Float,
        hitY: Float,
    ) {
        for (lane in 0 until 4) {
            val centre = (lane + 0.5f) * laneWidth
            val pulse = 0.5f + 0.5f * sin(nowMs / 430f + lane * 1.4f)
            drawCircle(
                color = LANE_COLORS[lane].copy(alpha = 0.028f + 0.028f * pulse),
                center = Offset(centre, hitY),
                radius = laneWidth * (1.7f + 0.35f * pulse),
            )
        }

        // Fade the far edges of the highway so the notes sit on a dark stage.
        val topBands = 7
        val bandHeight = height * 0.075f
        for (i in 0 until topBands) {
            val t = 1f - i.toFloat() / topBands
            drawRect(
                color = Color.Black.copy(alpha = 0.30f * t * t),
                topLeft = Offset(0f, i * bandHeight),
                size = Size(width, bandHeight + 1f),
            )
        }
        val bottomBands = 5
        val bottomBandHeight = height * 0.056f
        for (i in 0 until bottomBands) {
            val t = (i + 1).toFloat() / bottomBands
            drawRect(
                color = Color.Black.copy(alpha = 0.24f * t * t),
                topLeft = Offset(0f, height - (bottomBands - i) * bottomBandHeight),
                size = Size(width, bottomBandHeight + 1f),
            )
        }

        for (i in 0 until DUST_COUNT) {
            val t = (nowMs * 0.000018f * dustSpeed[i] + dustPhase[i]) % 1f
            val px = dustX[i] * width + sin(nowMs / 1700f + dustPhase[i] * 9f) * 10f
            val py = (1f - t) * height
            val twinkle = 0.5f + 0.5f * sin(nowMs / 620f + dustPhase[i] * 12f)
            drawCircle(
                color = Color.White.copy(alpha = 0.035f + 0.055f * twinkle),
                center = Offset(px, py),
                radius = 1f + dustSpeed[i],
            )
        }
    }

    /** Draw the recycled bursts over the notes and contact line. */
    fun DrawScope.drawParticles(nowMs: Long) {
        for (i in 0 until MAX_PARTICLES) {
            val elapsed = nowMs - bornAt[i]
            val life = lifetime[i]
            if (elapsed < 0L || elapsed >= life) continue
            val t = elapsed.toFloat() / life
            val fade = 1f - t
            val px = x[i] + vx[i] * t
            val py = y[i] + vy[i] * t + 110f * t * t
            val base = if (particleMiss[i] == 1.toByte()) {
                Color(0xFFFF5252)
            } else {
                LANE_COLORS[particleLane[i].coerceIn(0, 3)]
            }
            val color = base.copy(alpha = fade * fade * 0.92f)
            drawCircle(
                color = color.copy(alpha = color.alpha * 0.16f),
                center = Offset(px, py),
                radius = radius[i] * (0.8f + 2.6f * fade),
            )
            drawCircle(
                color = color,
                center = Offset(px, py),
                radius = radius[i] * (0.35f + 0.75f * fade),
            )
        }
    }
}

/** Layered translucent rounded rects give notes a soft neon bloom. */
private fun DrawScope.drawGlowingRoundRect(
    color: Color,
    topLeft: Offset,
    size: Size,
    cornerRadius: CornerRadius,
    glow: Float = 1f,
    bodyAlpha: Float = 1f,
) {
    val strength = glow.coerceIn(0f, 1.5f)
    val spread = 8f * strength
    drawRoundRect(
        color = color.copy(alpha = 0.10f * strength),
        topLeft = Offset(topLeft.x - spread * 2f, topLeft.y - spread * 2f),
        size = Size(size.width + spread * 4f, size.height + spread * 4f),
        cornerRadius = CornerRadius(cornerRadius.x + spread * 2f),
    )
    drawRoundRect(
        color = color.copy(alpha = 0.22f * strength),
        topLeft = Offset(topLeft.x - spread, topLeft.y - spread),
        size = Size(size.width + spread * 2f, size.height + spread * 2f),
        cornerRadius = CornerRadius(cornerRadius.x + spread),
    )
    drawRoundRect(
        color = color.copy(alpha = bodyAlpha),
        topLeft = topLeft,
        size = size,
        cornerRadius = cornerRadius,
    )
}

/**
 * A self-contained four-lane rhythm game over the app's existing playback.
 * The song keeps playing in PlaybackService; this screen only reads the
 * playhead and turns touches into scores.
 */
@Composable
fun RhythmGameScreen(
    chart: RhythmChart,
    playhead: PlaybackPosition,
    options: RhythmGameOptions,
    onOptionsChange: (RhythmGameOptions) -> Unit,
    onExit: () -> Unit,
    onFinish: (RhythmScore) -> Unit,
    onHandoff: (RhythmScore) -> Unit,
    handoffAtMs: Long? = null,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberHaptics()
    val engine = remember(chart, playhead, options.offsetMs, handoffAtMs) {
        RhythmGameEngine(chart, playhead, options.offsetMs, handoffAtMs)
    }
    val pressFeedback = remember { RhythmPressFeedback() }
    val effects = remember(engine) { RhythmEffects() }
    val hudScrim = remember {
        Brush.verticalGradient(
            colors = listOf(
                Color.Black.copy(alpha = 0.86f),
                Color.Black.copy(alpha = 0.34f),
                Color.Transparent,
            ),
        )
    }
    var showSettings by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }
    var handoffSeconds by remember { mutableIntStateOf(5) }
    // The generator leaves a runway before the first note. Show a quiet cue
    // until then so the player knows the opening seconds are intentional.
    val readyUntilMs = remember(chart) {
        minOf(chart.notes.firstOrNull()?.timeMs ?: 0L, 3_200L)
    }

    fun hapticSince(before: Long) {
        if (!options.haptics || engine.lastJudgeAtMs == before) return
        haptics.play(
            if (engine.lastJudgement == RhythmJudgement.MISS) Haptic.Tick else Haptic.Bump,
        )
    }

    // Later handlers win while several are enabled. The confirm dialog gets
    // its own back handler so backing out of it cannot close the player sheet
    // and leave a run running behind a closed surface.
    PlayerBackHandler(enabled = showSettings) { showSettings = false }
    PlayerBackHandler(enabled = confirmExit) { confirmExit = false }
    PlayerBackHandler(enabled = !showSettings && !confirmExit && !engine.finished && !engine.handoff) { confirmExit = true }
    PlayerBackHandler(enabled = engine.finished && !engine.handoff) { onFinish(engine.result()) }
    PlayerBackHandler(enabled = engine.handoff) { onFinish(engine.result()) }

    LaunchedEffect(engine) {
        while (!engine.finished) {
            withFrameNanos { nanos -> engine.frame(nanos) }
        }
    }

    // The mix into the next track has already started by the time we cut the
    // run short. Hold the finished score on screen for five quiet ticks, then
    // let the controller load the next song's chart and reopen the game.
    LaunchedEffect(engine.handoff) {
        if (!engine.handoff) return@LaunchedEffect
        handoffSeconds = 5
        while (handoffSeconds > 0) {
            delay(1_000L)
            handoffSeconds--
        }
        onHandoff(engine.result())
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF050507)),
    ) {
        // Touches belong to the lanes alone. Keeping them off the root Box
        // leaves the HUD buttons and the two overlay panels free to receive
        // their own clicks instead of being swallowed as a fifth-lane tap.
        RhythmLanes(
            engine = engine,
            noteSpeed = options.noteSpeed,
            feedback = pressFeedback,
            effects = effects,
            enabled = !showSettings && !confirmExit && !engine.finished,
            onPress = { lane ->
                // Judge against the touch, not against the last vsync reading:
                // that alone can be a whole frame stale.
                engine.frame(System.nanoTime())
                pressFeedback.down(lane, engine.timeMs)
                val before = engine.lastJudgeAtMs
                engine.press(lane)
                hapticSince(before)
            },
            onRelease = { lane ->
                engine.frame(System.nanoTime())
                val before = engine.lastJudgeAtMs
                engine.release(lane)
                hapticSince(before)
            },
        )

        // Top HUD. The glyphs are buttons, not decoration: tapping them asks to
        // leave or opens the run's settings rather than dropping a note in lane 4.
        // The dark gradient keeps them legible without flattening the lanes.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                // The status bar/cutout owns the very top strip on this phone.
                // Without this the glyphs look right but taps never reach them.
                .windowInsetsPadding(WindowInsets.statusBars)
                .background(hudScrim)
                .padding(horizontal = 20.dp, vertical = 18.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                HudAccuracy(engine = engine, modifier = Modifier.padding(end = 10.dp))
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clickable(onClickLabel = stringResource(Res.string.rhythm_exit)) {
                            confirmExit = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "✕", color = Color.White, fontSize = 22.sp)
                }
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clickable(onClickLabel = stringResource(Res.string.rhythm_settings)) {
                            showSettings = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text = "⚙", color = Color.White, fontSize = 22.sp)
                }
            }
        }

        // The score is the focal point now: big, centred and softly lit, with
        // its own tiny composable so only these two lines change on a hit.
        CentreScore(engine = engine)

        // Both of these read the ticking playhead. They live in their own tiny
        // composables so a frame only redraws the line of text that changes,
        // instead of recomposing the HUD, panels and sliders sixty times a
        // second — which made the lanes stutter on the phone.
        if (readyUntilMs > 0L) {
            GetReady(engine = engine, untilMs = readyUntilMs)
        }
        JudgementFlash(engine = engine)

        AnimatedVisibility(showSettings, enter = fadeIn(), exit = fadeOut()) {
            RhythmSettingsPanel(options, onOptionsChange) { showSettings = false }
        }

        AnimatedVisibility(confirmExit, enter = fadeIn(), exit = fadeOut()) {
            RhythmConfirmPanel(
                message = stringResource(Res.string.rhythm_exit_confirm),
                onCancel = { confirmExit = false },
                onConfirm = onExit,
            )
        }

        AnimatedVisibility(engine.handoff, enter = fadeIn(), exit = fadeOut()) {
            RhythmHandoffPanel(engine.result(), handoffSeconds)
        }

        AnimatedVisibility(engine.finished && !engine.handoff, enter = fadeIn(), exit = fadeOut()) {
            RhythmResultPanel(engine.result()) { onFinish(engine.result()) }
        }
    }
}

/** Accuracy only changes when a judgement lands, so it gets its own tiny slot. */
@Composable
private fun HudAccuracy(engine: RhythmGameEngine, modifier: Modifier = Modifier) {
    engine.judgeSerial
    Surface(
        shape = RoundedCornerShape(50),
        color = Color.White.copy(alpha = 0.08f),
        modifier = modifier,
    ) {
        Text(
            text = stringResource(Res.string.rhythm_accuracy, engine.accuracy) + "%",
            style = MaterialTheme.typography.titleSmall,
            color = Color.White,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/** Big, centred score with a glow that lifts as the combo grows. */
@Composable
private fun BoxScope.CentreScore(engine: RhythmGameEngine) {
    val score = engine.score
    val combo = engine.combo
    val glow = 10f + minOf(combo, 60) * 0.35f
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .align(Alignment.TopCenter)
            .padding(top = 118.dp),
    ) {
        Text(
            text = stringResource(Res.string.rhythm_score).uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.copy(alpha = 0.45f),
        )
        Text(
            text = score.toString(),
            style = MaterialTheme.typography.displayMedium.copy(
                shadow = Shadow(color = LANE_COLORS[0].copy(alpha = 0.9f), blurRadius = glow),
            ),
            color = Color.White,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = stringResource(Res.string.rhythm_combo, combo),
            style = MaterialTheme.typography.titleMedium.copy(
                shadow = Shadow(color = LANE_COLORS[2].copy(alpha = 0.7f), blurRadius = glow),
            ),
            color = LANE_COLORS[2],
            fontWeight = FontWeight.Bold,
        )
    }
}

/** Only this composable recomposes on each tick while the cue is on screen. */
@Composable
private fun BoxScope.GetReady(engine: RhythmGameEngine, untilMs: Long) {
    var dismissed by remember { mutableStateOf(false) }
    if (dismissed || engine.finished) return
    if (engine.timeMs >= untilMs) {
        dismissed = true
        return
    }
    Text(
        text = stringResource(Res.string.rhythm_get_ready),
        style = MaterialTheme.typography.titleLarge.copy(
            shadow = Shadow(color = Color.Black, blurRadius = 12f),
        ),
        color = Color.White.copy(alpha = 0.72f),
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier
            .align(Alignment.Center)
            .padding(bottom = 250.dp),
    )
}

/** Only this composable recomposes for the short-lived judgement text. */
@Composable
private fun BoxScope.JudgementFlash(engine: RhythmGameEngine) {
    var hiddenSerial by remember { mutableLongStateOf(-1L) }
    val serial = engine.judgeSerial
    val judgement = engine.lastJudgement
    if (judgement == null || serial == hiddenSerial) return
    if (engine.timeMs - engine.lastJudgeAtMs >= 450L) {
        hiddenSerial = serial
        return
    }
    val tint = if (judgement == RhythmJudgement.MISS) Color(0xFFFF5252) else Color.White
    Text(
        text = when (judgement) {
            RhythmJudgement.PERFECT -> stringResource(Res.string.rhythm_perfect)
            RhythmJudgement.GREAT -> stringResource(Res.string.rhythm_great)
            RhythmJudgement.GOOD -> stringResource(Res.string.rhythm_good)
            RhythmJudgement.MISS -> stringResource(Res.string.rhythm_miss)
        },
        color = tint,
        style = MaterialTheme.typography.headlineMedium.copy(
            shadow = Shadow(color = tint, blurRadius = 18f),
        ),
        fontWeight = FontWeight.Bold,
        modifier = Modifier
            .align(Alignment.Center)
            .padding(bottom = 120.dp),
    )
}

@Composable
private fun RhythmLanes(
    engine: RhythmGameEngine,
    noteSpeed: Float,
    feedback: RhythmPressFeedback,
    effects: RhythmEffects,
    enabled: Boolean,
    onPress: (Int) -> Unit,
    onRelease: (Int) -> Unit,
) {
    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (!enabled) Modifier else Modifier.pointerInput(engine, feedback) {
                    awaitEachGesture {
                        val first = awaitFirstDown(requireUnconsumed = true)
                        val active = mutableMapOf<PointerId, Int>()
                        fun laneOf(x: Float) = (x / (size.width / 4f)).toInt().coerceIn(0, 3)

                        val firstLane = laneOf(first.position.x)
                        active[first.id] = firstLane
                        first.consume()
                        onPress(firstLane)

                        // A second finger is not a new gesture: it arrives in
                        // this same event stream. Track every pointer by id so
                        // chords work, every down is consumed (otherwise the
                        // player's pull-down drag sees it), and every finger
                        // releases its own hold.
                        while (active.isNotEmpty()) {
                            val event = awaitPointerEvent()
                            for (change in event.changes) {
                                when {
                                    change.pressed && !change.previousPressed -> {
                                        val lane = laneOf(change.position.x)
                                        active[change.id] = lane
                                        change.consume()
                                        onPress(lane)
                                    }
                                    !change.pressed && change.previousPressed -> {
                                        val lane = active.remove(change.id)
                                        if (lane != null) {
                                            change.consume()
                                            onRelease(lane)
                                        }
                                    }
                                    change.pressed -> change.consume()
                                }
                            }
                        }
                    }
                },
            ),
    ) {
        val laneWidth = size.width / 4f
        // The contact line sits above the very bottom edge, where a thumb can
        // actually rest without fighting the screen's curve.
        val hitY = size.height * 0.72f
        val topY = size.height * 0.08f
        val travelMs = 1_800f / noteSpeed.coerceAtLeast(0.25f)
        // Make the note about as tall as the timing window it represents. At
        // the default speed that is roughly 60dp; fast charts shrink it, but
        // never below a comfortable thumb-sized target.
        val noteHeight = ((RhythmJudge.GOOD_MS * 2L).toFloat() / travelMs * (hitY - topY))
            .coerceIn(36f, 78f)
        val holdCap = noteHeight * 0.32f
        val noteInset = laneWidth * 0.14f

        // Reading the tick makes the canvas redraw on a touch even when the
        // touch was too early or too late to earn a judgement.
        feedback.tick
        val now = engine.timeMs
        effects.observe(engine, now, laneWidth, hitY)

        for (lane in 0 until 4) {
            drawRect(
                color = Color.White.copy(alpha = if (lane % 2 == 0) 0.022f else 0.045f),
                topLeft = Offset(lane * laneWidth, 0f),
                size = Size(laneWidth, size.height),
            )
            drawLine(
                color = Color.White.copy(alpha = 0.06f),
                start = Offset(lane * laneWidth, 0f),
                end = Offset(lane * laneWidth, size.height),
                strokeWidth = 1f,
            )
        }
        with(effects) { drawAmbience(now, size.width, size.height, laneWidth, hitY) }

        for (lane in 0 until 4) {
            val age = now - feedback.downAtMs[lane]
            if (age in 0L..160L) {
                val fade = 1f - age / 160f
                drawRect(
                    color = LANE_COLORS[lane].copy(alpha = 0.10f * fade),
                    topLeft = Offset(lane * laneWidth, hitY - noteHeight * 2.4f),
                    size = Size(laneWidth, noteHeight * 4.8f),
                )
                drawGlowingRoundRect(
                    color = LANE_COLORS[lane],
                    topLeft = Offset(lane * laneWidth + noteInset, hitY - 5f),
                    size = Size(laneWidth - noteInset * 2f, 10f),
                    cornerRadius = CornerRadius(5f),
                    glow = 1.2f * fade,
                    bodyAlpha = 0.5f * fade,
                )
            }
        }

        for (note in engine.notes) {
            val delta = note.timeMs - now
            val endDelta = delta + note.durationMs
            if (endDelta < -180L || delta > travelMs) continue
            val laneLeft = note.lane * laneWidth + noteInset
            val laneRight = (note.lane + 1) * laneWidth - noteInset
            val y = hitY - (delta.toFloat() / travelMs) * (hitY - topY)
            val endY = hitY - (endDelta.toFloat() / travelMs) * (hitY - topY)
            val color = LANE_COLORS[note.lane.coerceIn(0, 3)]
            if (note.durationMs > 0L) {
                val top = minOf(y, endY) - holdCap
                val height = kotlin.math.abs(endY - y) + holdCap * 2f
                drawGlowingRoundRect(
                    color = color,
                    topLeft = Offset(laneLeft, top),
                    size = Size(laneRight - laneLeft, height),
                    cornerRadius = CornerRadius(14f),
                    glow = 0.65f,
                    bodyAlpha = 0.58f,
                )
                // The tail brightens while the finger holds it down. Use the
                // same generous window as scoring so the two agree.
                val held = now >= note.timeMs - RhythmJudge.GOOD_MS &&
                    now <= note.timeMs + note.durationMs + RhythmJudge.GOOD_MS
                if (held) {
                    drawRoundRect(
                        color = color.copy(alpha = 0.30f),
                        topLeft = Offset(laneLeft, top),
                        size = Size(laneRight - laneLeft, height),
                        cornerRadius = CornerRadius(14f),
                    )
                }
            } else {
                drawGlowingRoundRect(
                    color = color,
                    topLeft = Offset(laneLeft, y - noteHeight / 2f),
                    size = Size(laneRight - laneLeft, noteHeight),
                    cornerRadius = CornerRadius(14f),
                )
            }
        }

        // A layered contact line reads like a neon rail rather than a rule.
        drawRect(
            color = Color.White.copy(alpha = 0.08f),
            topLeft = Offset(0f, hitY - 20f),
            size = Size(size.width, 40f),
        )
        drawRect(
            color = Color.White.copy(alpha = 0.22f),
            topLeft = Offset(0f, hitY - 7f),
            size = Size(size.width, 14f),
        )
        drawRect(
            color = Color.White.copy(alpha = 0.95f),
            topLeft = Offset(0f, hitY - 2f),
            size = Size(size.width, 4f),
        )
        for (lane in 0 until 4) {
            drawRoundRect(
                color = LANE_COLORS[lane].copy(alpha = 0.55f),
                topLeft = Offset(lane * laneWidth + noteInset, hitY - 4f),
                size = Size(laneWidth - noteInset * 2f, 8f),
                cornerRadius = CornerRadius(4f),
            )
        }
        if (now - engine.lastJudgeAtMs < 220L && engine.lastJudgeLane in 0 until 4) {
            val lane = engine.lastJudgeLane
            drawGlowingRoundRect(
                color = if (engine.lastJudgement == RhythmJudgement.MISS) Color(0xFFFF5252) else LANE_COLORS[lane],
                topLeft = Offset(lane * laneWidth + noteInset, hitY - 6f),
                size = Size(laneWidth - noteInset * 2f, 12f),
                cornerRadius = CornerRadius(6f),
                glow = 1.4f,
                bodyAlpha = 0.8f,
            )
            drawRect(
                color = LANE_COLORS[lane].copy(alpha = 0.22f),
                topLeft = Offset(lane * laneWidth, hitY - noteHeight * 2f),
                size = Size(laneWidth, noteHeight * 4f),
            )
        }
        with(effects) { drawParticles(now) }
    }
}

@Composable
private fun RhythmSettingsPanel(
    options: RhythmGameOptions,
    onChange: (RhythmGameOptions) -> Unit,
    onClose: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.78f)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF16161B),
            modifier = Modifier.padding(24.dp),
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(Res.string.rhythm_settings),
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                )
                Text(stringResource(Res.string.rhythm_difficulty), color = Color.White.copy(alpha = 0.7f))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RhythmDifficulty.entries.forEach { difficulty ->
                        Button(
                            onClick = { onChange(options.copy(difficulty = difficulty)) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (options.difficulty == difficulty) Color(0xFF6750A4) else Color(0xFF2A2A31),
                            ),
                        ) { Text(difficulty.name) }
                    }
                }
                Text(stringResource(Res.string.rhythm_note_speed), color = Color.White.copy(alpha = 0.7f))
                Slider(
                    value = options.noteSpeed,
                    valueRange = 0.5f..2.5f,
                    steps = 8,
                    onValueChange = { onChange(options.copy(noteSpeed = it)) },
                )
                Text(stringResource(Res.string.rhythm_offset), color = Color.White.copy(alpha = 0.7f))
                Slider(
                    value = options.offsetMs.toFloat(),
                    valueRange = -250f..250f,
                    steps = 20,
                    onValueChange = { onChange(options.copy(offsetMs = it.toInt())) },
                )
                Text(
                    text = stringResource(Res.string.rhythm_offset_value, options.offsetMs),
                    color = Color.White,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(Res.string.rhythm_haptics), color = Color.White, modifier = Modifier.weight(1f))
                    Switch(
                        checked = options.haptics,
                        onCheckedChange = { onChange(options.copy(haptics = it)) },
                    )
                }
                Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(Res.string.rhythm_done))
                }
            }
        }
    }
}

@Composable
private fun RhythmConfirmPanel(message: String, onCancel: () -> Unit, onConfirm: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.82f)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(shape = RoundedCornerShape(20.dp), color = Color(0xFF16161B)) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(message, color = Color.White, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onCancel) { Text(stringResource(Res.string.cancel)) }
                    Button(onClick = onConfirm) { Text(stringResource(Res.string.rhythm_exit)) }
                }
            }
        }
    }
}

@Composable
private fun RhythmHandoffPanel(score: RhythmScore, seconds: Int) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.88f)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color(0xFF16161B)) {
            Column(
                Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(Res.string.rhythm_result),
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White.copy(alpha = 0.7f),
                )
                Text(
                    text = score.score.toString(),
                    style = MaterialTheme.typography.displayMedium,
                    color = LANE_COLORS[1],
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(Res.string.rhythm_max_combo, score.maxCombo),
                    style = MaterialTheme.typography.titleMedium,
                    color = Color.White,
                )
                Text(
                    text = stringResource(Res.string.rhythm_next_in, seconds),
                    style = MaterialTheme.typography.headlineSmall,
                    color = LANE_COLORS[2],
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

@Composable
private fun RhythmResultPanel(score: RhythmScore, onDone: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.88f)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color(0xFF16161B)) {
            Column(
                Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(Res.string.rhythm_result), color = Color.White, style = MaterialTheme.typography.headlineSmall)
                Text(score.score.toString(), color = LANE_COLORS[1], style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.Bold)
                Text(
                    text = stringResource(Res.string.rhythm_accuracy, (score.accuracy * 100).toInt()) + "%",
                    color = Color.White,
                )
                Text(stringResource(Res.string.rhythm_combo, score.maxCombo), color = Color.White)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("${stringResource(Res.string.rhythm_perfect)} ${score.perfect}", color = LANE_COLORS[1])
                    Text("${stringResource(Res.string.rhythm_miss)} ${score.miss}", color = Color(0xFFFF5252))
                }
                Spacer(Modifier.height(8.dp))
                Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(Res.string.rhythm_done))
                }
            }
        }
    }
}
