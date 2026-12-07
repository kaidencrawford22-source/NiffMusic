package com.music.bitchord.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin

/**
 * Material 3's contained loading indicator, drawn here: the material3 in use
 * has no LoadingIndicator. A 48 dp round [container] with a shape of
 * [indicator] in it that turns all the time and morphs from one of the
 * expressive shapes to the next (soft burst, 9-sided cookie, pentagon, pill,
 * sunny, 4-sided cookie, oval), as the spec's indeterminate indicator does.
 */
@Composable
fun ContainedLoadingIndicator(
    container: Color,
    indicator: Color,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "containedLoading")
    val morph = transition.animateFloat(
        initialValue = 0f,
        targetValue = LOADING_SHAPES.size.toFloat(),
        animationSpec = infiniteRepeatable(
            tween(LOADING_MORPH_MS * LOADING_SHAPES.size, easing = LinearEasing),
            RepeatMode.Restart,
        ),
        label = "loadingMorph",
    )
    val turn = transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(LOADING_TURN_MS, easing = LinearEasing), RepeatMode.Restart),
        label = "loadingTurn",
    )
    val path = remember { Path() }
    Canvas(modifier.size(LOADING_CONTAINER)) {
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(container, radius = size.minDimension / 2f, center = c)
        val at = morph.value
        val step = floor(at).toInt()
        val local = FastOutSlowInEasing.transform((at - step).coerceIn(0f, 1f))
        val from = LOADING_SHAPES[step % LOADING_SHAPES.size]
        val to = LOADING_SHAPES[(step + 1) % LOADING_SHAPES.size]
        // Each morph adds a quarter turn of its own, on top of the steady turn.
        val angle = Math.toRadians((turn.value + (step + local) * 90f).toDouble()).toFloat()
        val radius = size.minDimension / 2f * LOADING_SHAPE_SHARE
        loadingShapePath(path, c, radius, angle) { theta ->
            from(theta) + (to(theta) - from(theta)) * local
        }
        drawPath(path, indicator)
    }
}

/** [path] made the closed shape of polar [radiusAt] (0..1) about [c], [radius] at most, turned [angle]. */
internal fun loadingShapePath(path: Path, c: Offset, radius: Float, angle: Float, radiusAt: (Float) -> Float) {
    path.reset()
    for (i in 0..LOADING_POINTS) {
        val theta = (i.toFloat() / LOADING_POINTS) * 2f * PI.toFloat()
        val r = radius * radiusAt(theta)
        val x = c.x + r * cos(theta + angle)
        val y = c.y + r * sin(theta + angle)
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    path.close()
}

/** A round shape with [n] soft lobes, [depth] of its radius deep. */
private fun lobed(n: Int, depth: Float): (Float) -> Float = { theta -> 1f - depth * (1f - cos(n * theta)) / 2f }

/** An ellipse [b] as tall as it is wide, rounded toward a stadium by [power]. */
private fun oval(b: Float, power: Float = 2f): (Float) -> Float = { theta ->
    val x = abs(cos(theta)).pow(power)
    val y = abs(sin(theta) / b).pow(power)
    // Kept inside its circle: past the ends, a rounder curve reaches out a hair.
    (x + y).pow(-1f / power).coerceAtMost(1f)
}

/** A rounded polygon of [n] sides: the regular one, a share of the way to the circle. */
private fun roundedPolygon(n: Int, round: Float): (Float) -> Float = { theta ->
    val seg = 2f * PI.toFloat() / n
    val local = ((theta % seg) + seg) % seg - seg / 2f
    val polygon = cos(PI.toFloat() / n) / cos(local)
    polygon + (1f - polygon) * round
}

/** The shapes the indicator morphs through, in order, as polar radii (0..1). */
internal val LOADING_SHAPES: List<(Float) -> Float> = listOf(
    lobed(10, 0.16f), // soft burst
    lobed(9, 0.14f), // 9-sided cookie
    roundedPolygon(5, 0.35f), // pentagon
    oval(0.6f, power = 4f), // pill
    lobed(8, 0.1f), // sunny
    lobed(4, 0.22f), // 4-sided cookie
    oval(0.78f), // oval
)

private val LOADING_CONTAINER = 48.dp

/** The shape's size in the container: 38 dp of 48. */
private const val LOADING_SHAPE_SHARE = 38f / 48f
private const val LOADING_MORPH_MS = 650
private const val LOADING_TURN_MS = 4_666
private const val LOADING_POINTS = 120

/**
 * [ContainedLoadingIndicator] as a pull-to-refresh indicator: while the list
 * is pulled, the shape grows in its container with the pull (a third of its
 * size at the start, whole at the threshold) and turns with it, morphing
 * toward the next shape; let go past the threshold ([refreshing]) it runs as
 * the indeterminate indicator until the refresh is done.
 */
@Composable
fun PullLoadingIndicator(
    container: Color,
    indicator: Color,
    refreshing: Boolean,
    pullFraction: () -> Float,
    modifier: Modifier = Modifier,
) {
    if (refreshing) {
        ContainedLoadingIndicator(container, indicator, modifier)
        return
    }
    val path = remember { Path() }
    Canvas(modifier.size(LOADING_CONTAINER)) {
        val f = pullFraction().coerceIn(0f, 1.5f)
        val c = Offset(size.width / 2f, size.height / 2f)
        drawCircle(container, radius = size.minDimension / 2f, center = c)
        val radius = size.minDimension / 2f * LOADING_SHAPE_SHARE * pullShapeScale(f)
        val local = FastOutSlowInEasing.transform(f.coerceIn(0f, 1f))
        val from = LOADING_SHAPES[0]
        val to = LOADING_SHAPES[1]
        val angle = Math.toRadians((f * PULL_TURN_DEGREES).toDouble()).toFloat()
        loadingShapePath(path, c, radius, angle) { theta -> from(theta) + (to(theta) - from(theta)) * local }
        drawPath(path, indicator)
    }
}

/** How big the pull indicator's shape is at a pull of [fraction]: a third at the start, whole at the threshold. Pure. */
fun pullShapeScale(fraction: Float): Float = 0.35f + 0.65f * fraction.coerceIn(0f, 1f)

/** How far the shape turns over a whole pull. */
private const val PULL_TURN_DEGREES = 270f

/**
 * A page's own mark (Home's, the Podcasts page's, the Library's) shows the
 * page's pull in its squares. In the Google theme the app sets [indicator]
 * (Material 3's loading indicator): the mark then holds still and draws that
 * instead, over its own row, below the top bar at [top].
 */
object MarkPull {
    var indicator: (@Composable (refreshing: Boolean, fraction: () -> Float, top: androidx.compose.ui.unit.Dp, modifier: Modifier) -> Unit)?
        by androidx.compose.runtime.mutableStateOf(null)

    /** Whether a mark hands its pull to [indicator]. */
    val handsOff: Boolean get() = indicator != null
}
