package com.music.bitchord.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.music.bitchord.sharedui.resources.*
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.screens.ARTIST_DIAL_PAGE_KEY
import com.music.bitchord.ui.screens.SPEED_DIAL_PAGE_KEYS
import com.music.bitchord.ui.theme.LocalNowPlayingTint
import kotlin.math.roundToInt
import org.jetbrains.compose.resources.painterResource

/** The new mark is square, replacing the old 3x4 grid. */
const val SQUARE_LOGO_ASPECT = 1f

/** One lap while a list is refreshing. */
private const val SPIN_MS = 1100

/**
 * The app's mark. The artwork is the same pastel critter as the launcher icon,
 * tinted to whatever this surface asks for. Refreshing spins it; a pull scales
 * it up so the gesture still has a visual answer.
 */
@Composable
fun SquareLogo(
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onBackground,
    refreshing: Boolean = false,
    pullFraction: () -> Float = { 0f },
) {
    val latestPull by rememberUpdatedState(pullFraction)
    val spin = remember { Animatable(0f) }
    LaunchedEffect(refreshing) {
        if (!refreshing) {
            spin.snapTo(0f)
            return@LaunchedEffect
        }
        while (true) {
            spin.animateTo(spin.value + 360f, tween(SPIN_MS, easing = LinearEasing))
        }
    }
    Image(
        painter = painterResource(Res.drawable.ic_dial_logo),
        contentDescription = null,
        colorFilter = ColorFilter.tint(color),
        contentScale = ContentScale.Fit,
        modifier = modifier
            .aspectRatio(SQUARE_LOGO_ASPECT)
            .graphicsLayer {
                val pull = latestPull().coerceIn(0f, 1f)
                rotationZ = spin.value
                scaleX = 0.94f + 0.12f * pull
                scaleY = scaleX
                alpha = 0.7f + 0.3f * pull
            },
    )
}

/** The mark's height at rest, in the list's first row. */
val HOME_LOGO_LARGE = 60.dp

/** And pinned, once the list has been scrolled. */
val HOME_LOGO_SMALL = 34.dp

/** The mark's width at rest: [HOME_LOGO_LARGE] high in its square box. */
val HOME_LOGO_WIDTH = HOME_LOGO_LARGE * SQUARE_LOGO_ASPECT

/** Space the list reserves at its top for the mark, so the first section clears it. */
val HOME_LOGO_RESERVE = 72.dp

/**
 * One bump for each old square that used to fill as the page was pulled down.
 * Kept so Home, Library and the refresh puck still answer a pull in the same way.
 */
@Composable
fun LogoPullHaptics(refreshing: Boolean, pullFraction: () -> Float) {
    val haptics = rememberHaptics()
    val latestRefreshing by rememberUpdatedState(refreshing)
    val latestPullFraction by rememberUpdatedState(pullFraction)
    LaunchedEffect(Unit) {
        var filled = 0
        snapshotFlow { (latestPullFraction().coerceIn(0f, 1f) * 12).toInt() }
            .collect { now ->
                if (now > filled && !latestRefreshing) haptics.play(Haptic.Bump)
                filled = now
            }
    }
}

/**
 * The mark on Home: in the list's first row at rest, and there for both
 * dials; scrolled on past them, it rides up to the top left, level with the
 * account button, at the same size.
 */
@Composable
fun HomeStickyLogo(
    listState: LazyListState,
    topPadding: Dp,
    refreshing: Boolean,
    pullFraction: () -> Float,
    modifier: Modifier = Modifier,
    /**
     * A tap on the mark, or null for none. Home's mark takes one only while a
     * category filters the page: the tap goes back to the whole of Home.
     */
    onLogoClick: (() -> Unit)? = null,
    /** Drawn beside the mark and moving with it, e.g. the app's name. */
    trailing: @Composable RowScope.() -> Unit = {},
) {
    LogoPullHaptics(refreshing = refreshing, pullFraction = pullFraction)
    val restTop = topPadding - 20.dp
    val pinnedTop = topPadding - 12.dp -
        26.dp - HOME_LOGO_LARGE / 2
    Box(modifier.fillMaxWidth().height(restTop + HOME_LOGO_LARGE)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .offset {
                    val travel = (restTop - pinnedTop).toPx()
                    val rest = HOME_LOGO_RESERVE.toPx()
                    val dial = listState.layoutInfo.visibleItemsInfo.lastOrNull {
                        it.index <= 2 && (it.key == ARTIST_DIAL_PAGE_KEY || it.key in SPEED_DIAL_PAGE_KEYS)
                    }
                    val scrolled = when {
                        dial != null -> rest - dial.offset
                        listState.firstVisibleItemIndex == 0 -> listState.firstVisibleItemScrollOffset.toFloat()
                        else -> travel
                    }
                    IntOffset(0, (restTop.toPx() - scrolled.coerceIn(0f, travel)).roundToInt())
                }
                .padding(start = PAGE_GUTTER, end = 84.dp)
                .height(HOME_LOGO_LARGE),
        ) {
            SquareLogo(
                color = LocalNowPlayingTint.current ?: MaterialTheme.colorScheme.onBackground,
                refreshing = refreshing,
                pullFraction = pullFraction,
                modifier = Modifier
                    .fillMaxHeight()
                    .then(
                        if (onLogoClick != null) {
                            Modifier.clickable(
                                interactionSource = null,
                                indication = null,
                                onClick = onLogoClick,
                            )
                        } else {
                            Modifier
                        },
                    ),
            )
            trailing()
        }
    }
}
