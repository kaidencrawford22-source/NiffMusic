package com.music.bitchord.ui.player

import com.music.bitchord.ui.components.trackArtSize
import androidx.compose.ui.layout.ContentScale
import com.music.bitchord.sharedui.resources.*
import com.music.bitchord.ui.components.ExplicitSongTitle

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.draw.alpha
import kotlin.math.abs
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.RepeatOne
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import org.jetbrains.compose.resources.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Velocity
import coil3.compose.AsyncImage
import com.music.bitchord.ui.components.thumbnailBorder
import com.music.bitchord.data.model.Song
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Swallows whatever scroll the queue list itself didn't use. The player is a
 * ModalBottomSheet, and the sheet's own nested-scroll handler reads that
 * leftover as "drag me down" — so scrolling the queue would slide the player
 * away. Consuming it here keeps the gesture inside the list.
 *
 * A downward *fling* has to be caught in the pre-phase, before the sheet sees
 * it, but only at the top of the list — otherwise the queue could never fling.
 */
internal fun keepScrollInList(listState: LazyListState) = object : NestedScrollConnection {
    override fun onPostScroll(
        consumed: Offset,
        available: Offset,
        source: NestedScrollSource,
    ): Offset = available

    override suspend fun onPreFling(available: Velocity): Velocity =
        if (available.y > 0f && !listState.canScrollBackward) available else Velocity.Zero

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity = available
}

/**
 * How a queue row moves when the running order changes under it.
 *
 * Placement only — the fades are off deliberately. A row Compose treats as
 * removed or inserted goes on being drawn at the slot it used to hold for as
 * long as it takes to fade, and a queue row's background is transparent: the
 * fading copy and whichever row is sliding through that slot both draw their
 * title and artist into the same few pixels, which reads as one song's name
 * printed over another's rather than as anything moving. Without the fades a
 * row that leaves is gone the moment it leaves, so movement is the only thing
 * left to see.
 *
 * Bounded rather than the default spring for a related reason: with one flat
 * list, a track change can move a row a long way from where it was, and a
 * low-stiffness spring is still visibly settling that move long after the
 * track changed.
 */
private val QUEUE_ROW_MOTION = tween<IntOffset>(durationMillis = 200, easing = FastOutSlowInEasing)

/** Softens the list where it meets the header and the scrubber. */
internal fun Modifier.fadingEdges(): Modifier = this
    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
    .drawWithContent {
        drawContent()
        val fade = 28.dp.toPx()
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.Transparent, Color.Black),
                startY = 0f,
                endY = fade,
            ),
            blendMode = BlendMode.DstIn,
        )
        drawRect(
            brush = Brush.verticalGradient(
                colors = listOf(Color.Black, Color.Transparent),
                startY = size.height - fade,
                endY = size.height,
            ),
            blendMode = BlendMode.DstIn,
        )
    }

/** One track in [InlineQueue], and where it sits in the player's timeline. */
internal data class QueueTrack(val timelineIndex: Int, val song: Song, val key: String)

/**
 * The queue as Vivi draws it: one flat, running list from the first track that
 * played to the last one queued. There are no grouped sections — a song's place
 * in this list is its place in the player's timeline, so scrolling up reaches
 * everything already played and scrolling down reaches every upcoming track.
 */
internal class QueueTracks(
    val entries: List<QueueTrack>,
    val current: QueueTrack?,
) {
    companion object {
        val EMPTY = QueueTracks(emptyList(), null)
    }
}

internal fun splitQueue(queue: List<Song>, currentIndex: Int): QueueTracks {
    // Keyed by the entry's own id, so a row keeps its identity through a reorder.
    // Entries without one (a party's tracks, a queue restored from before ids
    // existed) fall back to the song plus how many times it has come up so far
    // — never its position, which changes on every swap and would end the drag.
    val seen = HashMap<String, Int>()
    val occurrence = IntArray(queue.size) { i ->
        val id = queue[i].videoId
        seen.getOrDefault(id, 0).also { seen[id] = it + 1 }
    }
    // A lazy list throws on a repeated key, and two rows can share an entry id
    // (a queue restored twice, an add replayed); the repeat gets a suffix
    // instead of taking the whole player down.
    val usedKeys = HashSet<String>()
    fun track(index: Int): QueueTrack {
        val song = queue[index]
        val base = song.queueEntryId ?: "${song.videoId}#${occurrence[index]}"
        var key = base
        var repeat = 1
        while (!usedKeys.add(key)) key = base + "~" + repeat++
        return QueueTrack(index, song, key)
    }
    val entries = queue.indices.map(::track)
    return QueueTracks(entries, entries.getOrNull(currentIndex))
}

/**
 * How the player asks the queue to scroll back to where it opened. Set by
 * [InlineQueue]; [action] answers whether there was anywhere to scroll.
 */
internal class QueueRecenter {
    var action: (() -> Boolean)? = null
}

/** Placement-only item motion; see [QUEUE_ROW_MOTION]. */
private fun LazyItemScope.queueMotion(): Modifier =
    Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = QUEUE_ROW_MOTION)

/** The live queue, in the player itself. */
@Composable
internal fun InlineQueue(
    queue: List<Song>,
    currentIndex: Int,
    /**
     * Read-only: the party's running order is the host's while this is set, so
     * the queue is here to be looked at and scrolled, not worked. Unlike the
     * edit lock, this also stops a row from being tapped to jump tracks.
     */
    controlsLocked: Boolean,
    onJumpTo: (Int) -> Unit,
    onRemove: (Int) -> Unit,
    onMove: (Int, Int) -> Unit,
    /**
     * Vivi-style queue controls. These are callbacks into Dial's own shuffle and
     * repeat state — the queue is never handed to Media3's shuffle order, so the
     * rewritten running order and its tier metadata stay intact.
     */
    shuffleEnabled: Boolean = false,
    repeatMode: Int = RepeatModes.OFF,
    onToggleShuffle: () -> Unit = {},
    onCycleRepeat: () -> Unit = {},
    /** Vivi's third pill: a live sleep timer, with its remaining time if given. */
    sleepTimerActive: Boolean = false,
    sleepTimerLabel: String? = null,
    /** Null reads the host's timer instead of a caller-supplied one. */
    onToggleSleepTimer: (() -> Unit)? = null,
    /**
     * Vivi's fourth pill. Like Vivi, this only locks editing: drag handles,
     * remove buttons and clearing go away, but every row stays tappable so the
     * whole running playlist can still be inspected and jumped to. The party's
     * [controlsLocked] is the one that disables all four pills.
     */
    queueEditLocked: Boolean = false,
    onToggleQueueLock: () -> Unit = {},
    onScrollingChange: (Boolean) -> Unit = {},
    onDragActiveChange: (Boolean) -> Unit = {},
    /** Phone only: let queue scrolling dismiss/restore the lower half player. */
    collapsePlayerOnScroll: Boolean = false,
    onRevealPlayer: () -> Unit = {},
    onHidePlayer: () -> Unit = {},
    /** Lets the player scroll the list back to where it opened. */
    recenter: QueueRecenter? = null,
    /**
     * How much of the list's foot lies under the player's control deck, where
     * the list runs on under it (see [runsUnderDeck]). Null where it does not.
     */
    underDeck: (() -> Dp)? = null,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect(onScrollingChange)
    }
    val keepScroll = remember(listState) { keepScrollInList(listState) }
    val controlsOnScroll = rememberPlayerControlsOnScroll(
        enabled = collapsePlayerOnScroll,
        onReveal = onRevealPlayer,
        onHide = onHidePlayer,
    )
    // The timer is the host's, so its countdown only recomposes this queue —
    // not the whole player — once a second.
    val sleepTimer = PlayerPlatform.host.sleepTimer
    val hostTimerActive by sleepTimer.active.collectAsStateWithLifecycle()
    val hostTimerLabel by sleepTimer.label.collectAsStateWithLifecycle()
    val timerActive = sleepTimerActive || hostTimerActive
    val timerLabel = sleepTimerLabel ?: hostTimerLabel
    // Vivi's queue is always the whole timeline. A "hide played songs" setting
    // has no say here: played tracks stay above the current one, in order, and
    // are reached simply by scrolling up.
    val tracks = remember(queue) { splitQueue(queue, currentIndex) }
    val drag = rememberQueueDrag(listState, tracks, onMove, onDragActiveChange)

    // Either lock hides the editing affordances. Tapping a row is different:
    // Vivi keeps that on while the queue is locked, because looking at — and
    // jumping to — any part of the playlist is the point of the queue.
    val editingLocked = controlsLocked || queueEditLocked

    // Vivi's adaptive capsule palette: over artwork the active pill is white at
    // 85% with a black glyph; over a light sleeve Dial's ink has gone dark, so
    // the inverse reads the same way. Inactive pills keep translucent ink.
    val darkInk = LocalPlayerInkDark.current
    val activePillBackground = if (darkInk) Color.Black else Color.White.copy(alpha = 0.85f)
    val activePillContent = if (darkInk) Color.White else Color.Black
    val inactivePillBackground = PlayerInk.copy(alpha = 0.15f)
    val inactivePillContent = PlayerInk

    // One animated pair per pill, as Vivi has: a mode change fades the capsule
    // and its glyph together rather than snapping.
    val shufflePillBackground by animateColorAsState(
        targetValue = if (shuffleEnabled) activePillBackground else inactivePillBackground,
        label = "shuffleBg",
    )
    val shufflePillContent by animateColorAsState(
        targetValue = if (shuffleEnabled) activePillContent else inactivePillContent,
        label = "shuffleContent",
    )
    val repeatActive = repeatMode != RepeatModes.OFF
    val repeatPillBackground by animateColorAsState(
        targetValue = if (repeatActive) activePillBackground else inactivePillBackground,
        label = "repeatBg",
    )
    val repeatPillContent by animateColorAsState(
        targetValue = if (repeatActive) activePillContent else inactivePillContent,
        label = "repeatContent",
    )
    val timerPillBackground by animateColorAsState(
        targetValue = if (timerActive) activePillBackground else inactivePillBackground,
        label = "timerBg",
    )
    val timerPillContent by animateColorAsState(
        targetValue = if (timerActive) activePillContent else inactivePillContent,
        label = "timerContent",
    )
    // Vivi shows the remaining time only while the timer runs; keep it to a
    // short stamp so it cannot spill out of a quarter-width capsule.
    val timerPillLabel = timerLabel?.takeIf { timerActive && it.isNotBlank() && it.length <= 6 }
    val lockPillBackground by animateColorAsState(
        targetValue = if (!queueEditLocked) activePillBackground else inactivePillBackground,
        label = "lockBg",
    )
    val lockPillContent by animateColorAsState(
        targetValue = if (!queueEditLocked) activePillContent else inactivePillContent,
        label = "lockContent",
    )

    // Vivi opens the flat list on the playing track. Everything before it is
    // still there, above it; everything after it is below.
    val anchor = if (currentIndex in tracks.entries.indices) currentIndex else 0
    val currentAnchor by rememberUpdatedState(anchor)
    val recenterScope = rememberCoroutineScope()
    DisposableEffect(recenter, listState) {
        recenter?.action = {
            val away = listState.firstVisibleItemIndex != currentAnchor ||
                listState.firstVisibleItemScrollOffset != 0
            if (away) recenterScope.launch { listState.animateScrollToItem(currentAnchor) }
            away
        }
        onDispose { recenter?.action = null }
    }

    // Back to the playing row on a track change, a queue change, or the first
    // composition — snapped the first time, animated after, and never mid-drag.
    // This is Vivi's scrollToItem(currentWindowIndex), with the same flat index.
    var hasScrolledOnce by remember { mutableStateOf(false) }
    LaunchedEffect(currentIndex, tracks.current?.key, tracks.entries.size) {
        val scrolledAway = listState.firstVisibleItemIndex != anchor ||
            listState.firstVisibleItemScrollOffset != 0
        if (drag.held == null && tracks.current != null && (scrolledAway || !hasScrolledOnce)) {
            if (hasScrolledOnce) {
                listState.animateScrollToItem(anchor)
            } else {
                listState.scrollToItem(anchor)
                hasScrolledOnce = true
            }
        }
    }

    Column(modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(Res.string.queue),
                style = MaterialTheme.typography.titleLarge,
                color = PlayerInk,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(12.dp))
        // Vivi's four equal icon-only capsules. Dial keeps its own callbacks —
        // shuffle rewrites the canonical queue, repeat walks Dial's three modes.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            QueueControlPill(
                icon = Icons.Rounded.Shuffle,
                contentDescription = stringResource(
                    if (shuffleEnabled) Res.string.shuffle_on else Res.string.shuffle_off,
                ),
                background = shufflePillBackground,
                content = shufflePillContent,
                enabled = !controlsLocked,
                onClick = onToggleShuffle,
                modifier = Modifier.weight(1f),
            )
            val repeatLabel = when (repeatMode) {
                RepeatModes.ONE -> Res.string.repeat_one
                RepeatModes.ALL -> Res.string.repeat_all
                else -> Res.string.repeat_off
            }
            QueueControlPill(
                icon = if (repeatMode == RepeatModes.ONE) {
                    Icons.Rounded.RepeatOne
                } else {
                    Icons.Rounded.Repeat
                },
                contentDescription = stringResource(repeatLabel),
                background = repeatPillBackground,
                content = repeatPillContent,
                enabled = !controlsLocked,
                onClick = onCycleRepeat,
                modifier = Modifier.weight(1f),
            )
            QueueControlPill(
                icon = Icons.Rounded.Schedule,
                contentDescription = if (timerActive && timerPillLabel != null) {
                    "Sleep Timer, $timerPillLabel"
                } else {
                    "Sleep Timer"
                },
                background = timerPillBackground,
                content = timerPillContent,
                enabled = !controlsLocked,
                onClick = onToggleSleepTimer ?: sleepTimer::onToggle,
                label = timerPillLabel,
                modifier = Modifier.weight(1f),
            )
            QueueControlPill(
                icon = if (queueEditLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                contentDescription = if (queueEditLocked) "Unlock Queue" else "Lock Queue",
                background = lockPillBackground,
                content = lockPillContent,
                enabled = !controlsLocked,
                onClick = onToggleQueueLock,
                modifier = Modifier.weight(1f),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .bleedHorizontally(PLAYER_GUTTER)
                .fadingEdges(),
        ) {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxWidth()
                    // Without this the sheet treats the list's leftover scroll as a
                    // drag on itself and slides the whole player away.
                    .nestedScroll(keepScroll)
                    .then(if (collapsePlayerOnScroll) Modifier.nestedScroll(controlsOnScroll) else Modifier),
                contentPadding = if (underDeck != null) {
                    remember(underDeck) { underDeckPadding(PLAYER_GUTTER, underDeck) }
                } else {
                    PaddingValues(
                        start = PLAYER_GUTTER,
                        end = PLAYER_GUTTER,
                        top = 4.dp,
                        bottom = 120.dp,
                    )
                },
            ) {
                // Vivi's queue is one flat list: the same running order Media3
                // is playing, with the playing row somewhere in the middle. No
                // headings split it, so scrolling reaches the first and last
                // songs of a playlist of any size.
                itemsIndexed(tracks.entries, key = { _, track -> track.key }) { index, track ->
                    val held = drag.held?.key == track.key
                    if (held) {
                        // Scrolled far enough to be disposed, the row takes its
                        // gesture with it and neither drag-end callback runs.
                        DisposableEffect(Unit) { onDispose { drag.end(track.key) } }
                    }
                    InlineQueueRow(
                        song = track.song,
                        isCurrent = track.timelineIndex == currentIndex,
                        onClick = { onJumpTo(track.timelineIndex) },
                        onRemove = { onRemove(track.timelineIndex) },
                        editingLocked = editingLocked,
                        clickEnabled = !controlsLocked,
                        draggable = !editingLocked,
                        onDragStart = { drag.start(track.key) },
                        onDrag = drag::drag,
                        onDragEnd = { drag.end(track.key) },
                        shape = queueRowShape(index, tracks.entries.size),
                        modifier = if (held) Modifier.alpha(0f) else queueMotion(),
                    )
                }
            }
            // The held row, drawn over the list where the finger is. Positioned
            // from the finger alone, so nothing the list does underneath — a
            // swap, a relayout, a scroll — can move it.
            drag.held?.let { held ->
                Box(Modifier.matchParentSize().padding(horizontal = PLAYER_GUTTER)) {
                    InlineQueueRow(
                        song = held.song,
                        isCurrent = false,
                        onClick = {},
                        onRemove = {},
                        clickEnabled = false,
                        draggable = true,
                        lifted = true,
                        modifier = Modifier.offset { IntOffset(0, drag.heldTop.roundToInt()) },
                    )
                }
            }
        }
    }
}

/**
 * Vivi connects the rows of one continuous list: only the first and last rows
 * are rounded on the outside. There are no section boundaries in between.
 */
private fun queueRowShape(index: Int, count: Int): Shape = when {
    count <= 1 -> RoundedCornerShape(12.dp)
    index == 0 -> RoundedCornerShape(
        topStart = 12.dp, topEnd = 12.dp, bottomStart = 2.dp, bottomEnd = 2.dp,
    )
    index == count - 1 -> RoundedCornerShape(
        topStart = 2.dp, topEnd = 2.dp, bottomStart = 12.dp, bottomEnd = 12.dp,
    )
    else -> RoundedCornerShape(2.dp)
}

/**
 * How far in from either end of the queue a held row starts scrolling the list,
 * and how fast it scrolls once it is all the way at the edge.
 *
 * The zone is a shade deeper than the 28.dp the list fades out over, so the
 * list is already moving by the time the row begins to disappear into the fade
 * rather than only once it has. The speed at the edge is about six rows a
 * second: quick enough to cross a long queue without waiting on it, slow
 * enough to still read the titles going past and stop on the right one.
 */
private val QUEUE_EDGE_SCROLL_ZONE = 40.dp
private val QUEUE_EDGE_SCROLL_SPEED = 340.dp

/**
 * The pace, in pixels a second, to scroll a list at while a row occupying
 * [top] to [bottom] is held in a viewport spanning [viewportStart] to
 * [viewportEnd] — negative towards the start of the list, positive towards its
 * end, and zero while the row is clear of both edges.
 *
 * Ramped by how far into the [zone] the row has reached, so how fast the queue
 * goes by stays the user's to choose — but from a fifth of [speed] rather than
 * from nothing, since a row just inside the zone should visibly move the list
 * instead of creeping a pixel a second until it is pushed further. A viewport
 * too short to hold the row clear of both edges at once scrolls neither way,
 * rather than picking one arbitrarily and running away with it.
 */
fun edgeScrollSpeed(
    top: Float,
    bottom: Float,
    viewportStart: Int,
    viewportEnd: Int,
    zone: Float,
    speed: Float,
): Float {
    if (zone <= 0f) return 0f
    val intoStart = (viewportStart + zone) - top
    val intoEnd = bottom - (viewportEnd - zone)
    val reach = when {
        intoStart > 0f && intoEnd <= 0f -> -intoStart
        intoEnd > 0f && intoStart <= 0f -> intoEnd
        else -> return 0f
    }
    val ramp = speed * (0.2f + 0.8f * (abs(reach) / zone).coerceAtMost(1f))
    return if (reach < 0f) -ramp else ramp
}

@Composable
private fun rememberQueueDrag(
    listState: LazyListState,
    tracks: QueueTracks,
    onMove: (Int, Int) -> Unit,
    onActiveChange: (Boolean) -> Unit,
): QueueDrag {
    val drag = remember(listState) { QueueDrag(listState) }
    drag.tracks = tracks
    drag.onMove = onMove
    drag.onActiveChange = onActiveChange
    with(LocalDensity.current) {
        drag.edgeZone = QUEUE_EDGE_SCROLL_ZONE.toPx()
        drag.edgeSpeed = QUEUE_EDGE_SCROLL_SPEED.toPx()
    }
    // Held near either edge, the row scrolls the list under itself. The finger
    // stays put, so each frame's scroll is settled as if the list had moved and
    // the row hadn't — it swaps through the rows going past on the same terms.
    val direction = drag.autoScrollDir
    LaunchedEffect(drag, direction) {
        if (direction == 0) return@LaunchedEffect
        listState.scroll {
            var previous = withFrameNanos { it }
            while (true) {
                val now = withFrameNanos { it }
                // A dropped frame paid back in full lands as a lurch, so it isn't.
                val seconds = ((now - previous) / 1_000_000_000f).coerceAtMost(1f / 30f)
                previous = now
                // Nowhere left to scroll: let go of the list rather than spin.
                if (scrollBy(drag.autoScrollSpeed * seconds) == 0f) break
                drag.scrolled()
            }
        }
    }
    return drag
}

/**
 * The one drag [InlineQueue] can have at a time.
 *
 * Everything turns on [heldCenter], where the finger holds the row's centre in
 * the list's viewport. Only the finger moves it. Swaps are read off the live
 * layout against it, each sent to the player the moment the row crosses a
 * neighbour, and the row itself is drawn at [heldTop] by an overlay — never
 * from its own slot, which jumps a whole row the frame a swap lands.
 */
private class QueueDrag(private val listState: LazyListState) {
    var tracks = QueueTracks.EMPTY
    var onMove: (Int, Int) -> Unit = { _, _ -> }

    /** See [PartySync.beginQueueDrag]: a jam hears about the reorder once, on drop. */
    var onActiveChange: (Boolean) -> Unit = {}

    /** [QUEUE_EDGE_SCROLL_ZONE] and [QUEUE_EDGE_SCROLL_SPEED], in pixels. */
    var edgeZone = 0f
    var edgeSpeed = 0f

    /** The row being moved; null at rest. */
    var held by mutableStateOf<QueueTrack?>(null)
        private set

    /** Where the held row is drawn: its top in the viewport, kept on screen. */
    var heldTop by mutableFloatStateOf(0f)
        private set

    /** -1, 0 or 1 — state, because it starts and stops the scroll loop. */
    var autoScrollDir by mutableIntStateOf(0)
        private set

    /** Signed, px a second. Not state: only the loop reads it, once a frame. */
    var autoScrollSpeed = 0f
        private set

    private var heldCenter = 0f
    private var heldSize = 0

    /** Where the last swap sent will put the row, until the list shows it there. */
    private var awaiting: Int? = null

    fun start(key: String) {
        // The whole queue is one list, so a held row can trade with any other
        // row — exactly as it does in Vivi's flat queue.
        val track = tracks.entries.firstOrNull { it.key == key } ?: return
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        heldSize = item.size
        heldCenter = item.offset + item.size / 2f
        heldTop = item.offset.toFloat()
        awaiting = null
        held = track
        onActiveChange(true)
    }

    fun drag(deltaY: Float) = settle(deltaY)

    fun scrolled() = settle(0f)

    fun end(key: String) {
        if (held?.key != key) return
        held = null
        awaiting = null
        setAutoScroll(0f)
        onActiveChange(false)
    }

    private fun settle(deltaY: Float) {
        val key = held?.key ?: return
        val rows = tracks.entries
        val info = listState.layoutInfo
        val items = info.visibleItemsInfo
        val half = heldSize / 2f

        // Stopped at the two ends of the whole queue where they are on screen,
        // rather than running on past the first or last row.
        var center = heldCenter + deltaY
        rows.firstOrNull()?.let { first ->
            items.firstOrNull { it.key == first.key }?.let { center = center.coerceAtLeast(it.offset + half) }
        }
        rows.lastOrNull()?.let { last ->
            items.firstOrNull { it.key == last.key }?.let { center = center.coerceAtMost(it.offset + it.size - half) }
        }
        heldCenter = center
        val top = center - half
        val minTop = info.viewportStartOffset.toFloat()
        heldTop = top.coerceIn(minTop, (info.viewportEndOffset - heldSize).toFloat().coerceAtLeast(minTop))

        // Its slot is out of view: nothing to swap against until the list brings it back.
        val dragged = items.firstOrNull { it.key == key } ?: return setAutoScroll(0f)
        aimAutoScroll(top, key, rows)

        // A swap already sent but not laid out yet — deciding another off the
        // old layout would send the same one twice.
        awaiting?.let {
            if (dragged.index != it) return
            awaiting = null
        }
        val target = items
            .filter { item -> item.key != key && rows.any { it.key == item.key } }
            .minByOrNull { abs(it.offset + it.size / 2f - center) }
            ?: return
        // Half a row of overlap per swap, so a row isn't traded back and forth
        // over a single pixel of travel.
        if (abs(center - (target.offset + target.size / 2f)) > target.size / 2f) return
        // LazyColumn keeps its place by the key of its first visible row; move
        // that row while there's list above it and the whole list follows it
        // along by a row. Waiting a few frames for the scroll to bring in the
        // next row up avoids it.
        if (target.index == listState.firstVisibleItemIndex && listState.canScrollBackward) return
        val from = rows.firstOrNull { it.key == key }?.timelineIndex ?: return
        val to = rows.firstOrNull { it.key == target.key }?.timelineIndex ?: return
        onMove(from, to)
        awaiting = target.index
    }

    /** Only while there's a row that way to trade with, and list left to scroll. */
    private fun aimAutoScroll(top: Float, key: String, rows: List<QueueTrack>) {
        val info = listState.layoutInfo
        val speed = edgeScrollSpeed(
            top = top,
            bottom = top + heldSize,
            viewportStart = info.viewportStartOffset,
            viewportEnd = info.viewportEndOffset,
            zone = edgeZone,
            speed = edgeSpeed,
        )
        val blocked = when {
            speed < 0f -> rows.firstOrNull()?.key == key || !listState.canScrollBackward
            speed > 0f -> rows.lastOrNull()?.key == key || !listState.canScrollForward
            else -> true
        }
        setAutoScroll(if (blocked) 0f else speed)
    }

    private fun setAutoScroll(speed: Float) {
        autoScrollSpeed = speed
        val direction = when {
            speed > 0f -> 1
            speed < 0f -> -1
            else -> 0
        }
        if (autoScrollDir != direction) autoScrollDir = direction
    }
}

/**
 * One of Vivi's four equal queue capsules: a single 20.dp icon on a 42.dp
 * pill, no label. The running sleep timer's short time stamp is the only text
 * Vivi puts in one of these, and the caller supplies it only when it fits.
 */
@Composable
private fun QueueControlPill(
    icon: ImageVector,
    contentDescription: String,
    background: Color,
    content: Color,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
) {
    val shape = RoundedCornerShape(percent = 50)
    Box(
        modifier = modifier
            .height(42.dp)
            .background(background, shape)
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = content,
                modifier = Modifier.size(20.dp),
            )
            if (label != null) {
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = content,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun InlineQueueRow(
    song: Song,
    isCurrent: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
    /** @see InlineQueue — hides remove and drag, but not the row's tap. */
    editingLocked: Boolean = false,
    /** The party lock is the one thing that also stops jump-to-track. */
    clickEnabled: Boolean = true,
    /** Shows the handle; drags on it go to the callbacks below. */
    draggable: Boolean = false,
    /** The copy drawn under the finger while the row is being moved. */
    lifted: Boolean = false,
    /** Connected-list shape: rounded only at the two ends of the queue. */
    shape: Shape = RoundedCornerShape(12.dp),
    onDragStart: () -> Unit = {},
    onDrag: (Float) -> Unit = {},
    onDragEnd: () -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                when {
                    lifted -> Color.White.copy(alpha = 0.06f)
                    isCurrent -> PlayerInk.copy(alpha = 0.10f)
                    else -> Color.Transparent
                },
                shape,
            )
            // Disabled rather than ignored: a tap that ripples and then does
            // nothing reads as the app having missed it.
            .clickable(enabled = clickEnabled, onClick = onClick)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (draggable) {
            Icon(
                Icons.Rounded.DragHandle,
                contentDescription = stringResource(Res.string.drag_to_reorder),
                tint = playerInk(alpha = 0.4f),
                modifier = Modifier
                    .size(20.dp)
                    // The glyph sits well inset in its own box; this pulls it
                    // back to the row's edge.
                    .offset(x = (-4).dp)
                    .pointerInput(Unit) {
                        detectDragGestures(
                            onDragStart = { onDragStart() },
                            onDragEnd = { onDragEnd() },
                            onDragCancel = { onDragEnd() },
                            onDrag = { change, amount ->
                                change.consume()
                                onDrag(amount.y)
                            },
                        )
                    },
            )
            Spacer(Modifier.width(4.dp))
        }
        AsyncImage(
            model = rememberRemoteArtworkUrl(song),
            contentDescription = null,
            modifier = Modifier
                .trackArtSize(44.dp, song.isVideo)
                .clip(RoundedCornerShape(6.dp))
                .thumbnailBorder(RoundedCornerShape(6.dp))
                .background(Color.White.copy(alpha = 0.08f)),
                contentScale = com.music.bitchord.ui.components.thumbnailContentScale(),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            ExplicitSongTitle(
                song = song,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isCurrent) PlayerInk else playerInk(alpha = 0.92f),
            )
            Text(
                text = song.artist,
                style = MaterialTheme.typography.bodyMedium,
                color = playerInk(alpha = 0.55f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (isCurrent) {
            Icon(
                Icons.Rounded.GraphicEq,
                contentDescription = stringResource(Res.string.now_playing),
                tint = PlayerInk,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
        }
        if (!editingLocked) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onRemove),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = stringResource(Res.string.remove_from_queue),
                    tint = playerInk(alpha = 0.55f),
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
