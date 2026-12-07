package com.music.bitchord.ui.screens

import android.text.format.DateUtils
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudSync
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.SyncProblem
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.stats.AutoBackup
import com.music.bitchord.data.stats.DeviceTotal
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.sync.CloudSync
import com.music.bitchord.data.sync.DeviceIdentity
import com.music.bitchord.data.sync.SyncProvider
import com.music.bitchord.data.sync.SyncStatus
import com.music.bitchord.ui.components.AlertAction
import com.music.bitchord.ui.components.AlertRule
import com.music.bitchord.ui.components.DialToast
import com.music.bitchord.ui.components.GlassAlert
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.SlideDownBottomSheet
import kotlinx.coroutines.launch

/*
 * Settings › Cloud Sync and Backup (the page that was "Your Data"). Its own
 * file, so the 240 KB SettingsSheet only calls into it: the main page's row,
 * and the groups at the top of the page. The rows that were in Your Data
 * (Replay, genres, save to file, export, import) stay where they were in
 * SettingsSheet, under them.
 */

/** "Google Drive · synced 5 min ago", "Off", "Needs attention". */
@Composable
internal fun cloudSyncSummary(): String {
    val context = LocalContext.current
    val provider by CloudSync.provider.collectAsStateWithLifecycle()
    val status by CloudSync.status.collectAsStateWithLifecycle()
    val last by CloudSync.lastSyncAt.collectAsStateWithLifecycle()
    val needsSignIn by CloudSync.needsSignIn.collectAsStateWithLifecycle()
    val options by CloudSync.options.collectAsStateWithLifecycle()
    if (provider == SyncProvider.OFF) return stringResource(R.string.cloud_sync_off)
    if (needsSignIn || status is SyncStatus.Failed) return stringResource(R.string.cloud_sync_needs_attention)
    val name = providerName(provider, context)
    return when {
        !options.any -> stringResource(R.string.cloud_sync_summary_backups, name)
        last > 0 -> stringResource(R.string.cloud_sync_summary_synced, name, relative(last))
        else -> stringResource(R.string.cloud_sync_summary_never, name)
    }
}

@Composable
private fun relative(at: Long): String {
    val now = System.currentTimeMillis()
    // "Just now" under a minute: "0 minutes ago" reads like something is wrong.
    if (now - at < DateUtils.MINUTE_IN_MILLIS) return stringResource(R.string.cloud_sync_just_now)
    return DateUtils.getRelativeTimeSpanString(at, now, DateUtils.MINUTE_IN_MILLIS).toString()
}

/** The main page's row, beside Account & integrations. [selected]: marked while its page is open beside the list. */
@Composable
internal fun CloudSyncEntryRow(title: String, selected: Boolean, onOpen: () -> Unit) {
    val mark by androidx.compose.animation.animateColorAsState(
        targetValue = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.16f) else Color.Transparent,
        label = "cloudSyncMark",
    )
    val status by CloudSync.status.collectAsStateWithLifecycle()
    Box(Modifier.background(mark)) {
        // The cloud, whichever provider is in use (its own mark is on the page); no line under it.
        SettingsRow(
            icon = if (status is SyncStatus.Failed) Icons.Rounded.SyncProblem else Icons.Rounded.Cloud,
            title = title,
            onClick = onOpen,
        )
    }
}

/**
 * The groups at the top of the Cloud Sync and Backup page: the provider, the
 * state of the last sync, what to sync, this device and the others, the
 * set-up transfer, and backups. Rows that need a provider are greyed, with one
 * line why, while it is Off.
 */
@Composable
internal fun CloudSyncGroups(search: SettingsSearch) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val provider by CloudSync.provider.collectAsStateWithLifecycle()
    val account by CloudSync.account.collectAsStateWithLifecycle()
    val status by CloudSync.status.collectAsStateWithLifecycle()
    val last by CloudSync.lastSyncAt.collectAsStateWithLifecycle()
    val options by CloudSync.options.collectAsStateWithLifecycle()
    val wifiOnly by CloudSync.wifiOnly.collectAsStateWithLifecycle()
    val needsSignIn by CloudSync.needsSignIn.collectAsStateWithLifecycle()
    val revision by CloudSync.revision.collectAsStateWithLifecycle()
    val deviceName by DeviceIdentity.name.collectAsStateWithLifecycle()
    val frequency by AutoBackup.frequency.collectAsStateWithLifecycle()
    val keep by AutoBackup.keep.collectAsStateWithLifecycle()
    val lastBackupAt by AutoBackup.lastBackupAt.collectAsStateWithLifecycle()
    val lastBackupError by AutoBackup.lastError.collectAsStateWithLifecycle()

    var showProviders by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var showTransfer by remember { mutableStateOf(false) }
    var showRestore by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf<List<DeviceTotal>>(emptyList()) }
    LaunchedEffect(revision, deviceName) { devices = ListeningStats.knownDevices() }

    val off = provider == SyncProvider.OFF
    val needsProvider = stringResource(R.string.cloud_sync_needs_provider)
    val name = providerName(provider, context)
    val where = if (off) name else account.ifBlank { name }

    // 1. The provider.
    SearchableSettingsGroup(search, header = null, topSpacing = 8.dp) {
        val chooseTitle = stringResource(R.string.cloud_sync_choose_provider)
        row(chooseTitle, "google drive", "webdav", "nextcloud", "folder", "cloud", "sync", "provider") {
            val mark = providerMark(provider)
            SettingsRow(
                icon = mark.icon,
                iconPainter = mark.painter,
                title = chooseTitle,
                value = if (off) name else null,
                subtitle = if (off) null else listOf(name, account).filter { it.isNotBlank() }.distinct().joinToString(" · "),
                onClick = { showProviders = true },
            )
        }
        // 2. The last sync, or what went wrong.
        val syncNowTitle = stringResource(R.string.cloud_sync_sync_now)
        row(syncNowTitle, "sync", "last synced") {
            val running = status as? SyncStatus.Running
            SettingsRow(
                icon = when (status) {
                    is SyncStatus.Failed -> Icons.Rounded.SyncProblem
                    else -> Icons.Rounded.Sync
                },
                title = syncNowTitle,
                enabled = !off,
                subtitleContent = {
                    val text = when {
                        off -> needsProvider
                        needsSignIn -> stringResource(R.string.cloud_sync_needs_sign_in, name)
                        running != null -> stringResource(R.string.cloud_sync_running, (running.fraction * 100).toInt())
                        status is SyncStatus.Failed -> (status as SyncStatus.Failed).let {
                            stringResource(R.string.cloud_sync_failed, relative(it.at), describe(context, it.kind, it.message))
                        }
                        !CloudSync.firstSyncDone && options.any -> stringResource(R.string.cloud_sync_first_needed)
                        last > 0 -> stringResource(R.string.cloud_sync_last, relative(last))
                        else -> stringResource(R.string.cloud_sync_never)
                    }
                    Text(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (status is SyncStatus.Failed || needsSignIn) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier.animateContentSize(),
                    )
                },
                trailing = if (running != null) {
                    {
                        CircularProgressIndicator(
                            progress = { running.fraction },
                            strokeWidth = 2.5.dp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                } else {
                    null
                },
                onClick = {
                    when {
                        running != null -> CloudSync.cancel()
                        needsSignIn || !CloudSync.firstSyncDone -> showProviders = true
                        else -> CloudSync.start()
                    }
                },
            )
        }
    }

    // 3. What to sync.
    SearchableSettingsGroup(search, header = stringResource(R.string.cloud_sync_what)) {
        @Composable
        fun switchRow(title: String, subtitle: String?, icon: androidx.compose.ui.graphics.vector.ImageVector, checked: Boolean, set: (Boolean) -> Unit) {
            SettingsRow(
                icon = icon,
                title = title,
                subtitle = if (off) needsProvider else subtitle,
                enabled = !off,
                trailing = { IosSwitch(checked = checked, onCheckedChange = set, enabled = !off) },
                onClick = { set(!checked) },
            )
        }
        val settingsTitle = stringResource(R.string.cloud_sync_settings)
        // Settings carries the song fixes, pins and playlists too: one switch for both.
        row(settingsTitle, "pins", "dial", "appearance", "playlists", "fixes", "song", "sync") {
            switchRow(settingsTitle, stringResource(R.string.cloud_sync_settings_subtitle), Icons.Rounded.Settings, options.settings) {
                CloudSync.setOptions(options.copy(settings = it, songData = it))
            }
        }
        val statsTitle = stringResource(R.string.cloud_sync_stats)
        row(statsTitle, "replay", "listening", "sync") {
            switchRow(statsTitle, null, Icons.Rounded.BarChart, options.stats) {
                CloudSync.setOptions(options.copy(stats = it))
            }
        }
        val wifiTitle = stringResource(R.string.cloud_sync_wifi_only)
        row(wifiTitle, "wi-fi", "mobile data", "sync") {
            switchRow(wifiTitle, null, Icons.Rounded.Wifi, wifiOnly, CloudSync::setWifiOnly)
        }
    }

    // 4. This device, and every device with listening here.
    SearchableSettingsGroup(search, header = stringResource(R.string.cloud_sync_devices)) {
        val thisTitle = stringResource(R.string.cloud_sync_this_device)
        row(thisTitle, "device name", "rename") {
            val me = devices.firstOrNull { it.isThisDevice }
            SettingsRow(
                icon = Icons.Rounded.PhoneAndroid,
                title = thisTitle,
                subtitle = me?.let { stringResource(R.string.cloud_sync_device_line_never, formatListening(it.totalMs)) },
                value = deviceName,
                onClick = { renaming = true },
            )
        }
        devices.filter { !it.isThisDevice }.forEach { device ->
            row(device.name, "devices") {
                DeviceRow(device)
            }
        }
    }

    // 5. Moving the whole setup to a device on the same Wi-Fi.
    SearchableSettingsGroup(search, header = null, topSpacing = 26.dp) {
        val transferTitle = stringResource(R.string.cloud_sync_transfer)
        row(transferTitle, "transfer", "new phone", "send", "receive", "wi-fi", "setup") {
            SettingsRow(
                icon = Icons.Rounded.WifiTethering,
                title = transferTitle,
                subtitle = stringResource(R.string.cloud_sync_transfer_subtitle),
                onClick = { showTransfer = true },
            )
        }
    }

    // 6. Backups, to the provider.
    SearchableSettingsGroup(search, header = stringResource(R.string.cloud_sync_backups)) {
        val autoTitle = stringResource(R.string.auto_backup)
        row(autoTitle, "backup", "automatic", "schedule", "daily", "weekly", "monthly") {
            SettingsRow(
                icon = Icons.Rounded.Backup,
                title = autoTitle,
                enabled = !off,
                subtitle = when {
                    off -> needsProvider
                    lastBackupError != null -> stringResource(R.string.auto_backup_failed, lastBackupError.orEmpty())
                    lastBackupAt > 0L -> stringResource(R.string.auto_backup_last, relative(lastBackupAt))
                    else -> stringResource(R.string.cloud_sync_auto_backup_subtitle, where)
                },
            )
            val frequencies = AutoBackup.Frequency.entries
            SegmentedControl(
                options = listOf(
                    stringResource(R.string.auto_backup_off),
                    stringResource(R.string.auto_backup_daily),
                    stringResource(R.string.auto_backup_weekly),
                    stringResource(R.string.auto_backup_monthly),
                ),
                selectedIndex = frequencies.indexOf(frequency),
                enabled = !off,
                onSelect = { AutoBackup.setFrequency(context, frequencies[it]) },
                modifier = Modifier
                    .padding(start = ROW_INSET, end = ROW_INSET, bottom = 14.dp)
                    .alpha(if (off) 0.45f else 1f),
            )
        }
        val keepTitle = stringResource(R.string.cloud_sync_keep)
        row(keepTitle, "backup", "keep") {
            SettingsRow(
                icon = Icons.Rounded.Inventory2,
                title = keepTitle,
                subtitle = if (off) needsProvider else stringResource(R.string.cloud_sync_keep_subtitle),
                enabled = !off,
            )
            val choices = AutoBackup.KEEP_CHOICES
            SegmentedControl(
                options = choices.map { it.toString() },
                selectedIndex = choices.indexOf(keep).takeIf { it >= 0 } ?: choices.indexOf(AutoBackup.DEFAULT_KEEP),
                enabled = !off,
                onSelect = { AutoBackup.setKeep(context, choices[it]) },
                modifier = Modifier
                    .padding(start = ROW_INSET, end = ROW_INSET, bottom = 14.dp)
                    .alpha(if (off) 0.45f else 1f),
            )
        }
        val nowTitle = stringResource(R.string.cloud_sync_back_up_now)
        row(nowTitle, "backup") {
            var busy by remember { mutableStateOf(false) }
            SettingsRow(
                icon = Icons.Rounded.FileUpload,
                title = nowTitle,
                subtitle = if (off) needsProvider else stringResource(R.string.cloud_sync_back_up_now_subtitle, where),
                enabled = !off && !busy,
                trailing = if (busy) {
                    { CircularProgressIndicator(strokeWidth = 2.5.dp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp)) }
                } else {
                    null
                },
                onClick = {
                    busy = true
                    scope.launch {
                        val result = CloudSync.backUp(keep)
                        busy = false
                        val text = result.fold(
                            onSuccess = { context.getString(R.string.cloud_sync_backed_up, where) },
                            onFailure = { context.getString(R.string.cloud_sync_backup_failed, it.message.orEmpty()) },
                        )
                        DialToast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
            )
        }
        val restoreTitle = stringResource(R.string.cloud_sync_restore)
        row(restoreTitle, "backup", "restore") {
            SettingsRow(
                icon = Icons.Rounded.Restore,
                title = restoreTitle,
                subtitle = if (off) needsProvider else stringResource(R.string.cloud_sync_restore_subtitle, where),
                enabled = !off,
                onClick = { showRestore = true },
            )
        }
    }

    if (showProviders) {
        CloudSyncProviderSheet(
            onDismiss = { showProviders = false },
            startAt = provider.takeIf { needsSignIn && it != SyncProvider.OFF },
        )
    }
    if (showTransfer) SetupTransferSheet(onDismiss = { showTransfer = false })
    if (showRestore) RestoreSheet(where = where, onDismiss = { showRestore = false })
    if (renaming) RenameDeviceAlert(current = deviceName, onDone = { renaming = false })
}

@Composable
private fun DeviceRow(device: DeviceTotal) {
    val listened = formatListening(device.totalMs)
    SettingsRow(
        icon = if (device.isThisDevice) Icons.Rounded.PhoneAndroid else Icons.Rounded.Devices,
        title = device.name,
        badge = if (device.isThisDevice) stringResource(R.string.cloud_sync_device_this) else null,
        // A time before 2001 is no real change time (old files stamped 0 or near it).
        subtitle = if (device.lastChanged > SANE_TIME) {
            stringResource(R.string.cloud_sync_device_line, listened, relative(device.lastChanged))
        } else {
            stringResource(R.string.cloud_sync_device_line_never, listened)
        },
    )
}

private const val SANE_TIME = 978_307_200_000L // 2001-01-01

/** "12 h 5 min", "35 min". */
private fun formatListening(ms: Long): String {
    val minutes = ms / 60_000
    val hours = minutes / 60
    return when {
        hours > 0 -> "$hours h ${minutes % 60} min"
        minutes == 0L && ms > 0 -> "${ms / 1000} s"
        else -> "$minutes min"
    }
}

@Composable
private fun RenameDeviceAlert(current: String, onDone: () -> Unit) {
    var text by remember { mutableStateOf(current) }
    GlassAlert(
        title = stringResource(R.string.cloud_sync_rename_title),
        onDismiss = {
            DeviceIdentity.setName(text)
            onDone()
        },
    ) {
        SyncTextField(
            value = text,
            onValueChange = { text = it.take(DeviceIdentity.MAX_NAME) },
            label = stringResource(R.string.cloud_sync_rename_hint),
            imeAction = androidx.compose.ui.text.input.ImeAction.Done,
            onIme = {
                DeviceIdentity.setName(text)
                onDone()
            },
        )
    }
}

/** The backups in the provider, newest first; one tap asks, then restores through Import's own path. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RestoreSheet(where: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<CloudSync.BackupRow>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var confirming by remember { mutableStateOf<CloudSync.BackupRow?>(null) }
    var restoring by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        CloudSync.listBackups().fold(
            onSuccess = { rows = it },
            onFailure = { error = it.message ?: it.javaClass.simpleName },
        )
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    SlideDownBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.background,
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            LocalContentColor provides com.music.bitchord.ui.components.popupContentColor(),
        ) {
        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 16.dp)
                .animateContentSize(),
        ) {
            Text(
                text = stringResource(R.string.cloud_sync_restore_title, where),
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.W600),
                color = LocalContentColor.current,
                modifier = Modifier.padding(vertical = 14.dp),
            )
            val list = rows
            when {
                error != null -> SyncNote(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                list == null || restoring -> Box(Modifier.fillMaxWidth().height(96.dp), contentAlignment = Alignment.Center) {
                    SyncSpinner()
                }
                list.isEmpty() -> SyncNote(stringResource(R.string.cloud_sync_restore_none))
                else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    list.forEach { row ->
                        val date = DateUtils.formatDateTime(
                            context,
                            row.entry.madeAt,
                            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_SHOW_YEAR,
                        )
                        SettingsRow(
                            icon = Icons.Rounded.Restore,
                            title = date,
                            subtitle = row.deviceName
                                ?: if (row.entry.device == null) stringResource(R.string.cloud_sync_restore_older) else row.entry.device,
                            badge = if (row.isThisDevice && row.entry.device != null) stringResource(R.string.cloud_sync_device_this) else null,
                            onClick = { confirming = row },
                        )
                    }
                }
            }
        }
        }
    }
    confirming?.let { row ->
        GlassAlert(title = stringResource(R.string.import_backup_title), onDismiss = { confirming = null }) {
            SyncNote(stringResource(R.string.cloud_sync_import_warning), modifier = Modifier.padding(bottom = 14.dp))
            AlertRule()
            AlertAction(
                label = stringResource(R.string.cloud_sync_restore),
                emphasised = true,
                destructive = true,
                onClick = {
                    confirming = null
                    restoring = true
                    scope.launch {
                        val text = CloudSync.restore(row.entry.name).fold(
                            onSuccess = {
                                context.getString(
                                    R.string.cloud_sync_restored,
                                    DateUtils.formatDateTime(context, row.entry.madeAt, DateUtils.FORMAT_SHOW_DATE),
                                )
                            },
                            onFailure = { context.getString(R.string.cloud_sync_restore_failed, it.message.orEmpty()) },
                        )
                        restoring = false
                        DialToast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()
                        sheetState.hide()
                        onDismiss()
                    }
                },
            )
        }
    }
}

/** A provider's mark: a glyph, or (Google Drive) Google's G, in one colour like the others. */
internal data class ProviderMark(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val painter: androidx.compose.ui.graphics.painter.Painter? = null,
)

/** The mark of [provider], for the rows that show which one is in use; the sync glyph while it is Off. */
@Composable
internal fun providerMark(provider: SyncProvider): ProviderMark = when (provider) {
    SyncProvider.GOOGLE_DRIVE -> ProviderMark(Icons.Rounded.Cloud, androidx.compose.ui.res.painterResource(R.drawable.google_g_mono))
    SyncProvider.WEBDAV -> ProviderMark(Icons.Rounded.Dns)
    SyncProvider.FOLDER -> ProviderMark(Icons.Rounded.Folder)
    else -> ProviderMark(Icons.Rounded.CloudSync)
}
