package com.music.bitchord.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.sync.DeviceIdentity
import com.music.bitchord.data.sync.SetupTransfer
import com.music.bitchord.ui.components.SlideDownBottomSheet
import com.music.bitchord.ui.components.googleSurfaceHigh
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import kotlinx.coroutines.launch

/** What the transfer window shows, from [SetupTransfer.State]. */
private enum class TransferScreen { NEARBY, WAITING, INCOMING, WORKING, DONE, PROBLEM }

/**
 * "Transfer setup to another device". While this window is open the device is
 * visible to other Dials on the same Wi-Fi and lists theirs; one tap on one
 * sends this device's setup there, where it waits for Accept with the same
 * 4-digit code on both screens. Closing the window stops all of it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SetupTransferSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    DisposableEffect(Unit) {
        SetupTransfer.open(context)
        onDispose { SetupTransfer.close() }
    }
    SlideDownBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            LocalContentColor provides com.music.bitchord.ui.components.popupContentColor(),
        ) {
            TransferWindow(
                onClose = {
                    scope.launch {
                        sheetState.hide()
                        onDismiss()
                    }
                },
            )
        }
    }
}

@Composable
private fun TransferWindow(onClose: () -> Unit) {
    val context = LocalContext.current
    val haptics = rememberHaptics()
    val reduce = syncReduceMotion()
    val state by SetupTransfer.state.collectAsStateWithLifecycle()
    val peers by SetupTransfer.peers.collectAsStateWithLifecycle()
    val address by SetupTransfer.address.collectAsStateWithLifecycle()
    val myName by DeviceIdentity.name.collectAsStateWithLifecycle()

    val screen = when (state) {
        SetupTransfer.State.Idle -> TransferScreen.NEARBY
        is SetupTransfer.State.Waiting -> TransferScreen.WAITING
        is SetupTransfer.State.Incoming -> TransferScreen.INCOMING
        is SetupTransfer.State.Working -> TransferScreen.WORKING
        is SetupTransfer.State.Sent, is SetupTransfer.State.Received -> TransferScreen.DONE
        is SetupTransfer.State.Declined, is SetupTransfer.State.Failed -> TransferScreen.PROBLEM
    }
    LaunchedEffect(screen) {
        if (screen == TransferScreen.INCOMING || screen == TransferScreen.DONE) haptics.play(Haptic.Tap)
    }
    BackHandler(enabled = screen == TransferScreen.DONE || screen == TransferScreen.PROBLEM || screen == TransferScreen.WAITING) {
        if (screen == TransferScreen.WAITING) SetupTransfer.cancel() else SetupTransfer.reset()
    }

    Column(
        Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(bottom = 16.dp),
    ) {
        Text(
            text = stringResource(R.string.transfer_title),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.W600),
            color = LocalContentColor.current,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp),
        )
        AnimatedContent(
            targetState = screen,
            transitionSpec = {
                val enter = if (reduce) {
                    fadeIn(tween(120))
                } else {
                    fadeIn(tween(240, delayMillis = 60)) + scaleIn(tween(300), initialScale = 0.96f)
                }
                (enter togetherWith fadeOut(tween(140))).using(
                    SizeTransform(clip = false) { _, _ -> if (reduce) tween(150) else spring(dampingRatio = 0.86f, stiffness = 420f) },
                )
            },
            label = "transferScreen",
        ) { shown ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
            ) {
                when (shown) {
                    TransferScreen.NEARBY -> Nearby(
                        myName = myName,
                        peers = peers,
                        address = address,
                        reduce = reduce,
                        onSend = {
                            haptics.play(Haptic.Select)
                            SetupTransfer.sendTo(context, it)
                        },
                        onSendTo = { host, port -> SetupTransfer.sendTo(context, host, port) },
                    )
                    TransferScreen.WAITING -> (state as? SetupTransfer.State.Waiting)?.let { waiting ->
                        CodeBlock(waiting.code)
                        SyncGap(10.dp)
                        SyncNote(stringResource(R.string.transfer_waiting, waiting.peer), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                        SyncNote(stringResource(R.string.transfer_check_code), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                        SyncGap(18.dp)
                        SyncPillButton(stringResource(R.string.cancel), SyncButtonKind.TONAL, onClick = SetupTransfer::cancel)
                    }
                    TransferScreen.INCOMING -> (state as? SetupTransfer.State.Incoming)?.let { incoming ->
                        Text(
                            text = stringResource(R.string.transfer_incoming, incoming.peer),
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.W600),
                            color = LocalContentColor.current,
                        )
                        SyncGap(6.dp)
                        SyncNote(stringResource(R.string.transfer_incoming_what))
                        SyncGap(14.dp)
                        CodeBlock(incoming.code)
                        SyncNote(stringResource(R.string.transfer_check_code), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                        SyncGap(18.dp)
                        SyncPillButton(stringResource(R.string.transfer_accept), SyncButtonKind.FILLED, onClick = {
                            haptics.play(Haptic.Select)
                            SetupTransfer.answer(true)
                        })
                        SyncGap(10.dp)
                        SyncPillButton(stringResource(R.string.transfer_decline), SyncButtonKind.TONAL, onClick = {
                            SetupTransfer.answer(false)
                        })
                    }
                    TransferScreen.WORKING -> {
                        val sending = (state as? SetupTransfer.State.Working)?.sending == true
                        Column(Modifier.fillMaxWidth().padding(vertical = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            SyncSpinner()
                            SyncGap(14.dp)
                            Text(
                                stringResource(if (sending) R.string.transfer_sending else R.string.transfer_receiving),
                                style = MaterialTheme.typography.bodyLarge,
                                color = LocalContentColor.current,
                            )
                        }
                        SyncPillButton(stringResource(R.string.cancel), SyncButtonKind.TONAL, onClick = SetupTransfer::cancel)
                    }
                    TransferScreen.DONE -> {
                        var checked by remember { mutableStateOf(false) }
                        LaunchedEffect(Unit) { checked = true }
                        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            SyncCheck(shown = checked, size = 64.dp)
                            SyncGap(14.dp)
                            val text = when (val s = state) {
                                is SetupTransfer.State.Sent -> stringResource(R.string.transfer_sent, s.peer)
                                is SetupTransfer.State.Received -> stringResource(R.string.transfer_received, s.peer)
                                else -> ""
                            }
                            Text(
                                text,
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.W600),
                                color = LocalContentColor.current,
                                textAlign = TextAlign.Center,
                            )
                            if ((state as? SetupTransfer.State.Received)?.driveNeedsSignIn == true) {
                                SyncGap(6.dp)
                                SyncNote(stringResource(R.string.transfer_provider_drive), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                            }
                        }
                        SyncGap(8.dp)
                        SyncPillButton(stringResource(R.string.done), SyncButtonKind.FILLED, onClick = onClose)
                    }
                    TransferScreen.PROBLEM -> {
                        val text = when (val s = state) {
                            is SetupTransfer.State.Declined -> stringResource(R.string.transfer_declined, s.peer)
                            is SetupTransfer.State.Failed -> when (s.message) {
                                SetupTransfer.TIMED_OUT, "No answer in time" -> stringResource(R.string.transfer_timed_out)
                                "Socket closed", "Connection reset" -> stringResource(R.string.transfer_cancelled)
                                else -> stringResource(R.string.transfer_failed, s.message)
                            }
                            else -> ""
                        }
                        SyncGap(6.dp)
                        Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.error)
                        SyncGap(18.dp)
                        SyncPillButton(stringResource(R.string.cloud_sync_back), SyncButtonKind.TONAL, onClick = SetupTransfer::reset)
                    }
                }
            }
        }
    }
}

@Composable
private fun Nearby(
    myName: String,
    peers: List<SetupTransfer.Peer>,
    address: String?,
    reduce: Boolean,
    onSend: (SetupTransfer.Peer) -> Unit,
    onSendTo: (String, Int) -> Unit,
) {
    SyncNote(stringResource(R.string.transfer_visible_as, myName), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
    SyncGap(14.dp)
    Text(
        stringResource(R.string.transfer_nearby).uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = LocalContentColor.current.copy(alpha = 0.7f),
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp),
    )
    if (peers.isEmpty()) {
        Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            SearchingRings(reduce)
            SyncGap(10.dp)
            Text(
                stringResource(R.string.transfer_searching),
                style = MaterialTheme.typography.bodyLarge,
                color = LocalContentColor.current,
                textAlign = TextAlign.Center,
            )
            SyncGap(4.dp)
            SyncNote(stringResource(R.string.transfer_hint), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            peers.forEach { peer -> PeerRow(peer, onClick = { onSend(peer) }) }
        }
    }
    SyncGap(16.dp)
    ManualAddress(address = address, onConnect = onSendTo)
}

@Composable
private fun PeerRow(peer: SetupTransfer.Peer, onClick: () -> Unit) {
    val content = LocalContentColor.current
    val fill = googleSurfaceHigh() ?: content.copy(alpha = 0.06f)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by animateFloatAsState(
        if (pressed) 0.97f else 1f,
        spring(dampingRatio = 0.55f, stiffness = 650f),
        label = "peerPress",
    )
    Row(
        Modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = press
                scaleY = press
            }
            .clip(RoundedCornerShape(18.dp))
            .background(fill)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SyncGlyph(Icons.Rounded.Devices)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(peer.name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.W600), color = content)
            Text(
                stringResource(R.string.transfer_send_to, peer.name),
                style = MaterialTheme.typography.bodyMedium,
                color = content.copy(alpha = 0.7f),
            )
        }
    }
}

/** Rings going out from the middle while nothing is found: the window is looking. */
@Composable
private fun SearchingRings(reduce: Boolean) {
    val color = MaterialTheme.colorScheme.primary
    val transition = rememberInfiniteTransition(label = "transferSearch")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(if (reduce) 4000 else 1800, easing = LinearEasing), RepeatMode.Restart),
        label = "transferRings",
    )
    Box(Modifier.size(96.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(96.dp)) {
            val max = size.minDimension / 2f
            repeat(if (reduce) 1 else 3) { i ->
                val p = (phase + i / 3f) % 1f
                drawCircle(
                    color = color.copy(alpha = (1f - p) * 0.5f),
                    radius = max * (0.3f + 0.7f * p),
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
        }
        SyncGlyph(Icons.Rounded.WifiTethering)
    }
}

/** The four digits, large, each in its own cell. */
@Composable
private fun CodeBlock(code: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
    ) {
        code.forEach { digit ->
            Box(
                Modifier
                    .size(width = 52.dp, height = 64.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    digit.toString(),
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.W700, fontSize = 32.sp),
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** For networks that hide devices from each other: this device's address, and a field for the other's. */
@Composable
private fun ManualAddress(address: String?, onConnect: (String, Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var typed by remember { mutableStateOf("") }
    SyncPillButton(stringResource(R.string.transfer_manual), SyncButtonKind.TEXT, onClick = { open = !open })
    AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Column {
            SyncNote(stringResource(R.string.transfer_manual_hint))
            SyncGap(6.dp)
            SyncNote(
                address?.let { stringResource(R.string.transfer_this_address, it) } ?: stringResource(R.string.transfer_no_wifi),
                color = MaterialTheme.colorScheme.primary,
            )
            SyncGap(10.dp)
            val parsed = typed.trim().split(':').takeIf { it.size == 2 }?.let { (h, p) -> p.toIntOrNull()?.let { h to it } }
            SyncTextField(
                value = typed,
                onValueChange = { typed = it },
                label = stringResource(R.string.transfer_address_field),
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Go,
                onIme = { parsed?.let { onConnect(it.first, it.second) } },
            )
            SyncPillButton(
                stringResource(R.string.transfer_connect),
                SyncButtonKind.TONAL,
                enabled = parsed != null,
                onClick = { parsed?.let { onConnect(it.first, it.second) } },
            )
        }
    }
}
