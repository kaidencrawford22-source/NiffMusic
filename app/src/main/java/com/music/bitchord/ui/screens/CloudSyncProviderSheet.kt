package com.music.bitchord.ui.screens

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.sync.CloudSync
import com.music.bitchord.data.sync.FirstSync
import com.music.bitchord.data.sync.GoogleDriveAuth
import com.music.bitchord.data.sync.RemoteStoreException
import com.music.bitchord.data.sync.SyncProvider
import com.music.bitchord.data.sync.SyncStatus
import com.music.bitchord.data.sync.SyncStep
import com.music.bitchord.data.sync.WebDavRemoteStore
import com.music.bitchord.ui.components.SlideDownBottomSheet
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where the provider window is. */
private enum class SyncWindowStep { LIST, DRIVE, WEBDAV, FOLDER, FIRST, RUNNING, DONE, ERROR }

/**
 * "Choose sync provider": one window with the steps inside it, sliding from
 * one to the next while the sheet changes height smoothly (no second window on
 * top of the first). Back goes one step back, then closes. The sheet is the
 * app's own, so it is Glass, Frost or Solid as the app is, in either theme.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudSyncProviderSheet(onDismiss: () -> Unit, startAt: SyncProvider? = null) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    SlideDownBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        // What reads on the sheet: the glass's own ink with Liquid Glass, the theme's otherwise.
        androidx.compose.runtime.CompositionLocalProvider(
            LocalContentColor provides com.music.bitchord.ui.components.popupContentColor(),
        ) {
            CloudSyncProviderWindow(
                startAt = startAt,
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
private fun CloudSyncProviderWindow(startAt: SyncProvider?, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    val reduce = syncReduceMotion()
    val provider by CloudSync.provider.collectAsStateWithLifecycle()
    val account by CloudSync.account.collectAsStateWithLifecycle()
    val status by CloudSync.status.collectAsStateWithLifecycle()

    // Saved, so a window rebuilt while Google's screen is up comes back on the same step.
    val trail = rememberSaveable(
        saver = androidx.compose.runtime.saveable.listSaver(
            save = { list -> list.map { it.name } },
            restore = { names -> mutableStateListOf(*names.map(SyncWindowStep::valueOf).toTypedArray()) },
        ),
    ) {
        mutableStateListOf(SyncWindowStep.LIST).apply {
            when (startAt) {
                SyncProvider.GOOGLE_DRIVE -> add(SyncWindowStep.DRIVE)
                SyncProvider.WEBDAV -> add(SyncWindowStep.WEBDAV)
                SyncProvider.FOLDER -> add(SyncWindowStep.FOLDER)
                else -> Unit
            }
        }
    }
    var forward by rememberSaveable { mutableStateOf(true) }
    val step = trail.last()
    fun go(next: SyncWindowStep) {
        forward = true
        trail.add(next)
    }
    fun replaceWith(next: SyncWindowStep) {
        forward = true
        trail[trail.lastIndex] = next
    }
    fun back() {
        if (trail.size > 1) {
            forward = false
            trail.removeAt(trail.lastIndex)
        } else {
            onClose()
        }
    }
    // While a sync runs, back leaves it running and only closes the window.
    BackHandler(enabled = trail.size > 1) {
        if (step == SyncWindowStep.RUNNING || step == SyncWindowStep.DONE) onClose() else back()
    }

    var otherNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var failure by rememberSaveable { mutableStateOf<String?>(null) }

    // After a provider is set up: the first sync's question if other devices are there, else the sync.
    fun afterConnect() {
        scope.launch {
            haptics.play(Haptic.Tap)
            if (GoogleDriveAuth.debugFake == GoogleDriveAuth.DebugFake.SUCCESS) {
                // The debug stand-in connected nothing: show the end, run no sync.
                replaceWith(SyncWindowStep.DONE)
                return@launch
            }
            val others = CloudSync.inspect().getOrNull().orEmpty()
            if (others.isNotEmpty() && !CloudSync.firstSyncDone && CloudSync.options.value.settings) {
                otherNames = others.map { it.deviceName.ifBlank { it.deviceId.take(8) } }
                replaceWith(SyncWindowStep.FIRST)
            } else {
                CloudSync.start(null)
                replaceWith(SyncWindowStep.RUNNING)
            }
        }
    }

    // The running step follows the sync to its end.
    LaunchedEffect(step, status) {
        if (step != SyncWindowStep.RUNNING) return@LaunchedEffect
        when (val s = status) {
            is SyncStatus.Done -> if (s.result != null) {
                haptics.play(Haptic.Tap)
                replaceWith(SyncWindowStep.DONE)
            }
            is SyncStatus.Failed -> {
                failure = describe(context, s.kind, s.message)
                replaceWith(SyncWindowStep.ERROR)
            }
            else -> Unit
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(bottom = 16.dp),
    ) {
        WindowHeader(
            title = when (step) {
                SyncWindowStep.DRIVE -> stringResource(R.string.cloud_sync_provider_drive)
                SyncWindowStep.WEBDAV -> stringResource(R.string.cloud_sync_provider_webdav)
                SyncWindowStep.FOLDER -> stringResource(R.string.cloud_sync_provider_folder)
                SyncWindowStep.FIRST -> stringResource(R.string.cloud_sync_first_title)
                else -> stringResource(R.string.cloud_sync_window_title)
            },
            canGoBack = trail.size > 1 && step != SyncWindowStep.RUNNING && step != SyncWindowStep.DONE,
            onBack = ::back,
        )
        AnimatedContent(
            targetState = step,
            transitionSpec = { stepTransition(forward, reduce) },
            label = "syncWindowStep",
            modifier = Modifier.fillMaxWidth(),
        ) { shown ->
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp),
            ) {
                when (shown) {
                    SyncWindowStep.LIST -> ProviderList(
                        current = provider,
                        reduce = reduce,
                        onPick = { picked ->
                            haptics.play(Haptic.Select)
                            when (picked) {
                                SyncProvider.OFF -> {
                                    CloudSync.setProvider(SyncProvider.OFF)
                                    scope.launch {
                                        delay(if (reduce) 0 else 380)
                                        onClose()
                                    }
                                }
                                SyncProvider.GOOGLE_DRIVE -> go(SyncWindowStep.DRIVE)
                                SyncProvider.WEBDAV -> go(SyncWindowStep.WEBDAV)
                                SyncProvider.FOLDER -> go(SyncWindowStep.FOLDER)
                            }
                        },
                    )
                    SyncWindowStep.DRIVE -> DriveStep(
                        connected = provider == SyncProvider.GOOGLE_DRIVE,
                        account = account,
                        onConnected = ::afterConnect,
                    )
                    SyncWindowStep.WEBDAV -> WebDavStep(onConnected = ::afterConnect)
                    SyncWindowStep.FOLDER -> FolderStep(
                        connected = provider == SyncProvider.FOLDER,
                        account = account,
                        onConnected = ::afterConnect,
                    )
                    SyncWindowStep.FIRST -> FirstSyncStep(
                        names = otherNames,
                        onChoose = { choice ->
                            haptics.play(Haptic.Select)
                            CloudSync.start(choice)
                            replaceWith(SyncWindowStep.RUNNING)
                        },
                    )
                    SyncWindowStep.RUNNING -> RunningStep(
                        status = status,
                        providerName = providerName(provider, context),
                        onCancel = {
                            CloudSync.cancel()
                            onClose()
                        },
                    )
                    SyncWindowStep.DONE -> DoneStep(status = status, onDone = onClose)
                    SyncWindowStep.ERROR -> ErrorStep(
                        message = failure.orEmpty(),
                        onRetry = {
                            CloudSync.start(null)
                            replaceWith(SyncWindowStep.RUNNING)
                        },
                        onBack = { replaceWith(SyncWindowStep.LIST) },
                    )
                }
            }
        }
    }
}

/** Steps slide a little and fade; the window's height follows on a spring. */
private fun androidx.compose.animation.AnimatedContentTransitionScope<SyncWindowStep>.stepTransition(
    forward: Boolean,
    reduce: Boolean,
): ContentTransform {
    if (reduce) {
        return (fadeIn(tween(120)) togetherWith fadeOut(tween(90))).using(SizeTransform(clip = false) { _, _ -> tween(160) })
    }
    val sign = if (forward) 1 else -1
    val enter = slideInHorizontally(tween(320, easing = FastOutSlowInEasing)) { sign * it / 5 } +
        fadeIn(tween(260, delayMillis = 60))
    val exit = slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) { -sign * it / 5 } +
        fadeOut(tween(160))
    return (enter togetherWith exit).using(
        SizeTransform(clip = false) { _, _ -> spring(dampingRatio = 0.86f, stiffness = 420f) },
    )
}

@Composable
private fun WindowHeader(title: String, canGoBack: Boolean, onBack: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .height(48.dp),
    ) {
        AnimatedVisibility(
            visible = canGoBack,
            enter = fadeIn(tween(160)),
            exit = fadeOut(tween(120)),
            modifier = Modifier.align(Alignment.CenterStart),
        ) {
            val back = stringResource(R.string.cloud_sync_back)
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = back, tint = LocalContentColor.current)
            }
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.W600),
            color = LocalContentColor.current,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 52.dp),
        )
    }
}

private data class ProviderChoice(
    val provider: SyncProvider?,
    val icon: ImageVector,
    val name: Int,
    val line: Int?,
    /** A mark in its own colours (Google's G) in place of [icon]. */
    val logo: Int? = null,
)

private val CHOICES = listOf(
    ProviderChoice(SyncProvider.OFF, Icons.Rounded.CloudOff, R.string.cloud_sync_provider_off, R.string.cloud_sync_provider_off_line),
    ProviderChoice(
        SyncProvider.GOOGLE_DRIVE,
        Icons.Rounded.Cloud,
        R.string.cloud_sync_provider_drive,
        R.string.cloud_sync_provider_drive_line,
        logo = R.drawable.google_g_mono,
    ),
    ProviderChoice(SyncProvider.WEBDAV, Icons.Rounded.Dns, R.string.cloud_sync_provider_webdav, R.string.cloud_sync_provider_webdav_line),
    ProviderChoice(SyncProvider.FOLDER, Icons.Rounded.Folder, R.string.cloud_sync_provider_folder, R.string.cloud_sync_provider_folder_line),
    // OneDrive, Dropbox and Proton Drive are hidden until they work.
)

@Composable
private fun ProviderList(current: SyncProvider, reduce: Boolean, onPick: (SyncProvider) -> Unit) {
    val context = LocalContext.current
    val driveAvailable = remember { GoogleDriveAuth.available(context) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        CHOICES.forEachIndexed { index, choice ->
            // The rows come in one after another, as the app's lists do.
            val shown = remember { Animatable(if (reduce) 1f else 0f) }
            LaunchedEffect(Unit) {
                if (!reduce) {
                    delay(STAGGER_MS * index)
                    shown.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = 380f))
                }
            }
            val unavailable = choice.provider == SyncProvider.GOOGLE_DRIVE && !driveAvailable
            ProviderRow(
                icon = choice.icon,
                logo = choice.logo?.let { androidx.compose.ui.res.painterResource(it) },
                name = stringResource(choice.name),
                line = when {
                    choice.provider == null -> null
                    unavailable -> stringResource(R.string.cloud_sync_drive_unavailable)
                    else -> choice.line?.let { stringResource(it) }
                },
                badge = if (choice.provider == null) stringResource(R.string.cloud_sync_coming_later) else null,
                checked = choice.provider == current,
                enabled = choice.provider != null && !unavailable,
                onClick = { choice.provider?.let(onPick) },
                modifier = Modifier.graphicsLayer {
                    alpha = shown.value.coerceIn(0f, 1f)
                    translationY = (1f - shown.value) * 24.dp.toPx()
                },
            )
        }
    }
    SyncGap(8.dp)
}

@Composable
private fun ProviderRow(
    icon: ImageVector,
    logo: androidx.compose.ui.graphics.painter.Painter? = null,
    name: String,
    line: String?,
    badge: String?,
    checked: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val content = LocalContentColor.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val press by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 650f),
        label = "providerRowPress",
    )
    val fill = content.copy(alpha = 0.06f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = press
                scaleY = press
            }
            .clip(RoundedCornerShape(18.dp))
            .background(if (checked) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else fill)
            .clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.5f },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SyncGlyph(icon, enabled = enabled, logo = logo)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.W600),
                    color = content,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (badge != null) {
                    Spacer(Modifier.width(8.dp))
                    Badge(badge)
                }
            }
            if (line != null) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodyMedium,
                    color = content.copy(alpha = 0.7f),
                )
            }
        }
        Spacer(Modifier.width(10.dp))
        SyncCheck(shown = checked)
    }
}

@Composable
private fun DriveStep(connected: Boolean, account: String, onConnected: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // What the step showed when it opened. A sign-in that works makes Drive the
    // provider a moment before the window moves on; the step must not grow a
    // "connected" line and a delete button in that moment.
    val wasConnected = rememberSaveable { connected }
    val shownAccount = rememberSaveable { account }
    // Saved, so a window rebuilt behind Google's screen still waits for its answer.
    var busy by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }

    fun fail(e: Throwable) {
        busy = false
        error = describe(context, e)
        GoogleDriveAuth.log("window: shows ${(e as? RemoteStoreException)?.kind ?: e.javaClass.simpleName}")
    }
    fun finish(token: String) {
        scope.launch {
            CloudSync.connectGoogleDrive(token).fold(
                onSuccess = {
                    // Busy until the window moves on, so the button cannot be tapped twice.
                    GoogleDriveAuth.log("window: connected, moving on")
                    onConnected()
                },
                onFailure = ::fail,
            )
        }
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        runCatching { GoogleDriveAuth.fromActivityResult(context, result.resultCode, result.data) }.fold(
            onSuccess = { outcome -> if (outcome is GoogleDriveAuth.Outcome.Token) finish(outcome.token) },
            onFailure = ::fail,
        )
    }

    SyncGap(4.dp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        SyncGlyph(Icons.Rounded.Cloud, size = 48.dp, logo = androidx.compose.ui.res.painterResource(R.drawable.google_g_mono))
        Spacer(Modifier.width(14.dp))
        SyncNote(stringResource(R.string.cloud_sync_drive_explain), modifier = Modifier.weight(1f))
    }
    if (wasConnected && shownAccount.isNotBlank()) {
        SyncGap()
        SyncNote(stringResource(R.string.cloud_sync_connected, shownAccount), color = MaterialTheme.colorScheme.primary)
    }
    SyncGap(16.dp)
    StatusSlot(error)
    SyncPillButton(
        label = stringResource(R.string.cloud_sync_drive_sign_in),
        kind = SyncButtonKind.FILLED,
        busy = busy,
        busyLabel = stringResource(R.string.cloud_sync_drive_signing_in),
        onClick = {
            if (busy) return@SyncPillButton
            busy = true
            error = null
            GoogleDriveAuth.log("window: sign-in tapped")
            scope.launch {
                runCatching { GoogleDriveAuth.authorize(context, interactive = true) }.fold(
                    onSuccess = { outcome ->
                        when (outcome) {
                            is GoogleDriveAuth.Outcome.Token -> finish(outcome.token)
                            is GoogleDriveAuth.Outcome.NeedsUser -> {
                                GoogleDriveAuth.log("window: opening Google's screen")
                                runCatching {
                                    launcher.launch(IntentSenderRequest.Builder(outcome.intent.intentSender).build())
                                }.onFailure(::fail)
                            }
                        }
                    },
                    onFailure = ::fail,
                )
            }
        },
    )
    if (wasConnected) {
        SyncGap(10.dp)
        AnimatedVisibility(visible = confirmDelete, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            SyncNote(stringResource(R.string.cloud_sync_drive_delete_confirm), modifier = Modifier.padding(bottom = 10.dp))
        }
        SyncPillButton(
            label = stringResource(if (confirmDelete) R.string.cloud_sync_delete else R.string.cloud_sync_drive_delete),
            kind = if (confirmDelete) SyncButtonKind.FILLED else SyncButtonKind.TEXT,
            danger = true,
            enabled = !busy,
            onClick = {
                if (!confirmDelete) {
                    confirmDelete = true
                } else {
                    busy = true
                    scope.launch {
                        CloudSync.deleteDriveData().fold(
                            onSuccess = {
                                com.music.bitchord.ui.components.DialToast.makeText(
                                    context,
                                    R.string.cloud_sync_drive_deleted,
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            },
                            onFailure = { error = describe(context, it) },
                        )
                        busy = false
                        confirmDelete = false
                    }
                }
            },
        )
    }
}

/**
 * Where the Google step says what went wrong: always the room of two lines,
 * so an answer coming or going does not move the button or the window; a
 * longer one grows it smoothly.
 */
@Composable
private fun StatusSlot(error: String?) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .animateContentSize(spring(dampingRatio = 0.9f, stiffness = 500f)),
        contentAlignment = Alignment.BottomStart,
    ) {
        androidx.compose.animation.Crossfade(targetState = error, animationSpec = tween(180), label = "driveStatus") { shown ->
            if (shown != null) {
                Text(
                    text = shown,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                )
            }
        }
    }
}

@Composable
private fun WebDavStep(onConnected: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saved = remember { CloudSync.webDavServer() }
    var address by remember { mutableStateOf(saved?.first.orEmpty()) }
    var user by remember { mutableStateOf(saved?.second.orEmpty()) }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var addressError by remember { mutableStateOf<String?>(null) }
    var passwordError by remember { mutableStateOf<String?>(null) }
    var generalError by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // With the keyboard up, the button scrolls into view above it, with the field in use.
    val buttonInView = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    val showButton: () -> Unit = {
        scope.launch {
            delay(KEYBOARD_SETTLE_MS)
            buttonInView.bringIntoView()
        }
    }

    fun connect() {
        if (busy) return
        addressError = null
        passwordError = null
        generalError = null
        if (WebDavRemoteStore.normalize(address) == null) {
            addressError = context.getString(R.string.cloud_sync_webdav_address)
            return
        }
        busy = true
        job = scope.launch {
            CloudSync.connectWebDav(address, user, password).fold(
                onSuccess = {
                    busy = false
                    onConnected()
                },
                onFailure = { e ->
                    busy = false
                    val kind = (e as? RemoteStoreException)?.kind
                    val text = e.message.orEmpty()
                    when (kind) {
                        RemoteStoreException.Kind.NEEDS_SIGN_IN -> passwordError = text
                        RemoteStoreException.Kind.NOT_FOUND,
                        RemoteStoreException.Kind.NETWORK,
                        RemoteStoreException.Kind.CERTIFICATE,
                        -> addressError = describe(context, kind, text)
                        else -> generalError = describe(context, kind, text)
                    }
                },
            )
        }
    }

    SyncGap(4.dp)
    SyncTextField(
        value = address,
        onValueChange = {
            address = it
            addressError = null
        },
        label = stringResource(R.string.cloud_sync_webdav_address),
        keyboardType = KeyboardType.Uri,
        error = addressError,
        enabled = !busy,
        onFocused = showButton,
    )
    AnimatedVisibility(
        visible = WebDavRemoteStore.isPlainHttp(address),
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        SyncNote(
            stringResource(R.string.cloud_sync_webdav_http),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }
    SyncTextField(
        value = user,
        onValueChange = { user = it },
        label = stringResource(R.string.cloud_sync_webdav_user),
        keyboardType = KeyboardType.Email,
        enabled = !busy,
        onFocused = showButton,
    )
    SyncTextField(
        value = password,
        onValueChange = {
            password = it
            passwordError = null
        },
        label = stringResource(R.string.cloud_sync_webdav_password),
        password = true,
        imeAction = ImeAction.Done,
        onIme = ::connect,
        error = passwordError,
        enabled = !busy,
        onFocused = showButton,
    )
    SyncNote(stringResource(R.string.cloud_sync_webdav_app_password))
    SyncGap(8.dp)
    SyncNote(
        stringResource(R.string.cloud_sync_webdav_examples),
        color = LocalContentColor.current.copy(alpha = 0.55f),
    )
    SyncGap(16.dp)
    ErrorLine(generalError)
    Column(Modifier.bringIntoViewRequester(buttonInView)) {
    if (busy) {
        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) { SyncSpinner() }
        SyncPillButton(
            label = stringResource(R.string.cancel),
            kind = SyncButtonKind.TONAL,
            onClick = {
                job?.cancel()
                busy = false
            },
        )
    } else {
        SyncPillButton(
            label = stringResource(R.string.cloud_sync_webdav_connect),
            kind = SyncButtonKind.FILLED,
            enabled = address.isNotBlank(),
            onClick = ::connect,
        )
    }
    }
}

@Composable
private fun FolderStep(connected: Boolean, account: String, onConnected: () -> Unit) {
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { picked ->
        if (picked != null) {
            CloudSync.connectFolder(context, picked)
            onConnected()
        }
    }
    SyncGap(4.dp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        SyncGlyph(Icons.Rounded.Folder, size = 48.dp)
        Spacer(Modifier.width(14.dp))
        SyncNote(stringResource(R.string.cloud_sync_folder_explain), modifier = Modifier.weight(1f))
    }
    if (connected && account.isNotBlank()) {
        SyncGap()
        SyncNote(stringResource(R.string.cloud_sync_connected, account), color = MaterialTheme.colorScheme.primary)
    }
    SyncGap(20.dp)
    SyncPillButton(
        label = stringResource(if (connected) R.string.cloud_sync_folder_change else R.string.cloud_sync_folder_pick),
        kind = SyncButtonKind.FILLED,
        onClick = { picker.launch(null) },
    )
    if (connected) {
        SyncGap(10.dp)
        SyncPillButton(
            label = stringResource(R.string.cloud_sync_sync_now),
            kind = SyncButtonKind.TONAL,
            onClick = onConnected,
        )
    }
}

@Composable
private fun FirstSyncStep(names: List<String>, onChoose: (FirstSync) -> Unit) {
    SyncGap(4.dp)
    SyncNote(stringResource(R.string.cloud_sync_first_found, names.distinct().joinToString(", ")))
    SyncGap(16.dp)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        ProviderRow(
            icon = Icons.Rounded.Cloud,
            name = stringResource(R.string.cloud_sync_first_cloud),
            line = stringResource(R.string.cloud_sync_first_cloud_line),
            badge = null,
            checked = false,
            enabled = true,
            onClick = { onChoose(FirstSync.FROM_CLOUD) },
        )
        ProviderRow(
            icon = Icons.Rounded.PhoneAndroid,
            name = stringResource(R.string.cloud_sync_first_local),
            line = stringResource(R.string.cloud_sync_first_local_line),
            badge = null,
            checked = false,
            enabled = true,
            onClick = { onChoose(FirstSync.KEEP_LOCAL) },
        )
    }
    SyncGap(8.dp)
}

@Composable
private fun RunningStep(status: SyncStatus, providerName: String, onCancel: () -> Unit) {
    val running = status as? SyncStatus.Running
    val label = when (running?.step) {
        SyncStep.READING_DEVICES -> stringResource(R.string.cloud_sync_step_devices)
        SyncStep.SETTINGS -> stringResource(R.string.cloud_sync_step_settings)
        SyncStep.DOWNLOADING -> stringResource(R.string.cloud_sync_step_downloading)
        SyncStep.UPLOADING -> stringResource(R.string.cloud_sync_step_uploading)
        SyncStep.FINISHING -> stringResource(R.string.cloud_sync_step_finishing)
        else -> stringResource(R.string.cloud_sync_step_listing, providerName)
    }
    val fraction by androidx.compose.animation.core.animateFloatAsState(
        targetValue = running?.fraction ?: 0f,
        animationSpec = tween(300),
        label = "syncFraction",
    )
    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        SyncSpinner()
        SyncGap(16.dp)
        AnimatedContent(targetState = label, label = "syncStepLabel") {
            Text(
                text = it,
                style = MaterialTheme.typography.bodyLarge,
                color = LocalContentColor.current,
                textAlign = TextAlign.Center,
            )
        }
        SyncGap(14.dp)
        LinearProgressIndicator(
            progress = { fraction },
            color = MaterialTheme.colorScheme.primary,
            trackColor = LocalContentColor.current.copy(alpha = 0.12f),
            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
        )
    }
    SyncPillButton(label = stringResource(R.string.cloud_sync_cancel_sync), kind = SyncButtonKind.TONAL, onClick = onCancel)
}

@Composable
private fun DoneStep(status: SyncStatus, onDone: () -> Unit) {
    val result = (status as? SyncStatus.Done)?.result
    var months by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { months = ListeningStats.months().size }
    var checked by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(60)
        checked = true
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        SyncCheck(shown = checked, size = 64.dp)
        SyncGap(14.dp)
        Text(
            text = stringResource(R.string.cloud_sync_done_title),
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.W600),
            color = LocalContentColor.current,
        )
        SyncGap(6.dp)
        Text(
            text = stringResource(R.string.cloud_sync_done_line, (result?.otherDevices?.size ?: 0) + 1, months),
            style = MaterialTheme.typography.bodyMedium,
            color = LocalContentColor.current.copy(alpha = 0.72f),
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        if ((result?.settingsApplied ?: 0) > 0) {
            Text(
                text = stringResource(R.string.cloud_sync_done_settings, result!!.settingsApplied),
                style = MaterialTheme.typography.bodyMedium,
                color = LocalContentColor.current.copy(alpha = 0.72f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    SyncGap(12.dp)
    SyncPillButton(label = stringResource(R.string.done), kind = SyncButtonKind.FILLED, onClick = onDone)
}

@Composable
private fun ErrorStep(message: String, onRetry: () -> Unit, onBack: () -> Unit) {
    SyncGap(8.dp)
    Text(
        text = message,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.fillMaxWidth(),
    )
    SyncGap(20.dp)
    SyncPillButton(label = stringResource(R.string.cloud_sync_try_again), kind = SyncButtonKind.FILLED, onClick = onRetry)
    SyncGap(10.dp)
    SyncPillButton(label = stringResource(R.string.cloud_sync_choose_provider), kind = SyncButtonKind.TONAL, onClick = onBack)
}

/** An error over a button, fading in and out without moving what is under it more than its own line. */
@Composable
private fun ErrorLine(error: String?) {
    AnimatedVisibility(visible = error != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Text(
            text = error.orEmpty(),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
        )
    }
}

internal fun providerName(provider: SyncProvider, context: android.content.Context): String = context.getString(
    when (provider) {
        SyncProvider.OFF -> R.string.cloud_sync_off
        SyncProvider.GOOGLE_DRIVE -> R.string.cloud_sync_provider_drive
        SyncProvider.WEBDAV -> R.string.cloud_sync_provider_webdav
        SyncProvider.FOLDER -> R.string.cloud_sync_provider_folder
    },
)

/** A provider failure in words, with what kind of failure leading. */
internal fun describe(
    context: android.content.Context,
    kind: RemoteStoreException.Kind?,
    message: String,
    code: Int? = null,
): String = when (kind) {
    RemoteStoreException.Kind.NOT_CONFIGURED -> context.getString(R.string.cloud_sync_drive_developer, context.packageName)
    RemoteStoreException.Kind.CANCELLED -> context.getString(R.string.cloud_sync_drive_cancelled)
    RemoteStoreException.Kind.ACCESS_BLOCKED -> context.getString(R.string.cloud_sync_drive_blocked)
    RemoteStoreException.Kind.NO_PLAY_SERVICES -> context.getString(R.string.cloud_sync_drive_no_play_services)
    RemoteStoreException.Kind.API_DISABLED -> context.getString(R.string.cloud_sync_drive_api_off)
    RemoteStoreException.Kind.SCOPE_NOT_GRANTED -> context.getString(R.string.cloud_sync_drive_scope)
    RemoteStoreException.Kind.SIGN_IN_FAILED ->
        if (code != null) context.getString(R.string.cloud_sync_drive_failed, code, message) else message
    RemoteStoreException.Kind.NEEDS_SIGN_IN -> context.getString(R.string.cloud_sync_error_sign_in, message)
    RemoteStoreException.Kind.NETWORK ->
        if (code == com.music.bitchord.data.sync.GoogleSignInErrors.NETWORK_ERROR) {
            context.getString(R.string.cloud_sync_drive_no_network)
        } else {
            context.getString(R.string.cloud_sync_error_network, message)
        }
    RemoteStoreException.Kind.CERTIFICATE -> context.getString(R.string.cloud_sync_error_certificate, message)
    RemoteStoreException.Kind.NO_SPACE -> context.getString(R.string.cloud_sync_error_space, message)
    else -> message
}

internal fun describe(context: android.content.Context, error: Throwable): String {
    val remote = error as? RemoteStoreException
    return describe(context, remote?.kind, error.message.orEmpty(), remote?.code)
}

private const val STAGGER_MS = 40L

/** How long the keyboard takes to come up before the window scrolls to the button. */
private const val KEYBOARD_SETTLE_MS = 350L
