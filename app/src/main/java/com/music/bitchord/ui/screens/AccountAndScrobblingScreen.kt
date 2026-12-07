package com.music.bitchord.ui.screens

import com.music.bitchord.auth.clearSpotifyWebSession
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import com.music.bitchord.sharedui.resources.Res
import com.music.bitchord.sharedui.resources.spotify_logo
import org.jetbrains.compose.resources.painterResource
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.SpeakerGroup
import androidx.compose.material.icons.rounded.SwitchAccount
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import com.music.bitchord.ui.components.IosSwitch
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.model.Account
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.playback.soloist.SoloistDownload
import com.music.bitchord.playback.soloist.SoloistEngine
import com.music.bitchord.playback.soloist.SoloistRuntime
import com.music.bitchord.ui.components.maskedUsername
import kotlin.math.roundToInt

@Composable
fun AccountAndScrobblingScreen(
    signedIn: Boolean,
    account: Account?,
    channelName: String?,
    onSignIn: () -> Unit,
    onSwitchChannel: () -> Unit,
    onSignOut: () -> Unit,
    onOpenListenBrainzLogin: () -> Unit,
    onOpenLastfmLogin: () -> Unit,
    onOpenDiscord: () -> Unit,
    onOpenSpotify: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val lastfmEnabled by AppSettings.lastfmEnabled.collectAsStateWithLifecycle()
    val lastfmUsername by AppSettings.lastfmUsername.collectAsStateWithLifecycle()
    val lastfmSessionKey by AppSettings.lastfmSessionKey.collectAsStateWithLifecycle()
    val lastfmScrobbleEnabled by AppSettings.lastfmScrobbleEnabled.collectAsStateWithLifecycle()
    val lastfmNowPlayingEnabled by AppSettings.lastfmNowPlaying.collectAsStateWithLifecycle()
    val lastfmPrimaryArtistOnly by AppSettings.lastfmPrimaryArtistOnly.collectAsStateWithLifecycle()
    val scrobbleMinDuration by AppSettings.scrobbleMinDuration.collectAsStateWithLifecycle()
    val scrobbleDelayPercent by AppSettings.scrobbleDelayPercent.collectAsStateWithLifecycle()
    val scrobbleDelaySeconds by AppSettings.scrobbleDelaySeconds.collectAsStateWithLifecycle()
    val listenBrainzEnabled by AppSettings.listenBrainzEnabled.collectAsStateWithLifecycle()
    val listenBrainzToken by AppSettings.listenBrainzToken.collectAsStateWithLifecycle()
    val listenBrainzPrimaryArtistOnly by AppSettings.listenBrainzPrimaryArtistOnly.collectAsStateWithLifecycle()
    val discordToken by AppSettings.discordToken.collectAsStateWithLifecycle()
    val discordUsername by AppSettings.discordUsername.collectAsStateWithLifecycle()
    val discordRpcEnabled by AppSettings.discordRpcEnabled.collectAsStateWithLifecycle()
    val spotifyConnected by AppSettings.spotifySpdcToken.collectAsStateWithLifecycle()
    val spotifyAlgorithm by AppSettings.spotifyAlgorithm.collectAsStateWithLifecycle()
    val spotifyLikeSync by AppSettings.spotifyLikeSync.collectAsStateWithLifecycle()
    val spotifyPlayedPlaylist by AppSettings.spotifyPlayedPlaylist.collectAsStateWithLifecycle()
    val soloistEnabled by AppSettings.soloistEnabled.collectAsStateWithLifecycle()
    val soloistKey by AppSettings.soloistKey.collectAsStateWithLifecycle()
    val soloistSetup by SoloistEngine.setup.collectAsStateWithLifecycle()
    val soloistDownload by SoloistDownload.progress.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val soloistSupported = remember(context) { SoloistRuntime.isSupported(context) }
    val hideUserInfo by AppSettings.hideUserInfo.collectAsStateWithLifecycle()
    var showPlayedPlaylist by remember { mutableStateOf(false) }
    if (showPlayedPlaylist) PlayedInDialDialog(onDismiss = { showPlayedPlaylist = false })
    var showSoloistKeyDialog by remember { mutableStateOf(false) }
    if (showSoloistKeyDialog) {
        var keyInput by remember { mutableStateOf(soloistKey) }
        AlertDialog(
            onDismissRequest = { showSoloistKeyDialog = false },
            title = { Text(stringResource(R.string.soloist_key)) },
            text = {
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    label = { Text(stringResource(R.string.soloist_key_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        AppSettings.setSoloistKey(keyInput)
                        showSoloistKeyDialog = false
                    },
                ) {
                    Text(stringResource(R.string.save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSoloistKeyDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        Text(
            text = stringResource(R.string.account_integrations),
            style = MaterialTheme.typography.displayLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 14.dp),
        )

        // One card: who is signed in, which profile is listening, and the way
        // out, with the explanation of profiles underneath.
        SettingsGroup(
            footer = if (signedIn) stringResource(R.string.account_profiles_help) else null,
            topSpacing = 0.dp,
        ) {
            AccountCard(
                signedIn = signedIn,
                account = account,
                onSignIn = onSignIn,
                onClick = onSwitchChannel,
                grouped = true,
            )
            if (signedIn) {
                FullWidthDivider()
                SettingsRow(
                    icon = Icons.Rounded.SwitchAccount,
                    title = stringResource(R.string.listen_as),
                    subtitle = channelName ?: stringResource(R.string.default_youtube_profile),
                    onClick = onSwitchChannel,
                )
                FullWidthDivider()
                DestructiveRow(label = stringResource(R.string.sign_out), danger = true, onClick = onSignOut)
            }
        }

        SettingsGroup(
            header = stringResource(R.string.spotify),
            footer = stringResource(R.string.spotify_connect_subtitle),
        ) {
            SettingsRow(
                iconPainter = painterResource(Res.drawable.spotify_logo),
                title = stringResource(R.string.spotify),
                subtitle = stringResource(
                    if (spotifyConnected.isNotBlank()) R.string.connected else R.string.tap_to_connect,
                ),
                onClick = onOpenSpotify,
            )
            if (spotifyConnected.isNotBlank()) {
                RowDivider()
                SettingsRow(
                    icon = Icons.Rounded.GraphicEq,
                    title = stringResource(R.string.spotify_algorithm),
                    subtitle = stringResource(R.string.spotify_algorithm_subtitle),
                    trailing = {
                        IosSwitch(checked = spotifyAlgorithm, onCheckedChange = AppSettings::setSpotifyAlgorithm)
                    },
                    onClick = { AppSettings.setSpotifyAlgorithm(!spotifyAlgorithm) },
                )
                RowDivider()
                SettingsRow(
                    icon = Icons.Rounded.FavoriteBorder,
                    title = stringResource(R.string.spotify_like_sync),
                    subtitle = stringResource(R.string.spotify_like_sync_summary),
                    trailing = {
                        IosSwitch(checked = spotifyLikeSync, onCheckedChange = AppSettings::setSpotifyLikeSync)
                    },
                    onClick = { AppSettings.setSpotifyLikeSync(!spotifyLikeSync) },
                )
                RowDivider()
                SettingsRow(
                    icon = Icons.Rounded.LibraryMusic,
                    title = stringResource(R.string.spotify_played_playlist),
                    subtitle = stringResource(R.string.spotify_played_playlist_summary),
                    trailing = {
                        IosSwitch(checked = spotifyPlayedPlaylist, onCheckedChange = AppSettings::setSpotifyPlayedPlaylist)
                    },
                    // The switch turns it on; the row opens what it is and how much it keeps.
                    onClick = { showPlayedPlaylist = true },
                )
                RowDivider()
                // Spotify's own engine, when this build carries it. Off by
                // default: without a key it cannot run, and a Spotify row is
                // still playable from whichever source can match it.
                SettingsRow(
                    icon = Icons.Rounded.SpeakerGroup,
                    title = stringResource(R.string.soloist_engine),
                    subtitle = if (soloistSupported) {
                        stringResource(R.string.soloist_engine_subtitle)
                    } else {
                        stringResource(R.string.soloist_engine_unsupported)
                    },
                    enabled = soloistSupported,
                    trailing = {
                        IosSwitch(
                            checked = soloistEnabled && soloistSupported,
                            enabled = soloistSupported,
                            onCheckedChange = { checked ->
                                if (checked && soloistKey.isBlank()) showSoloistKeyDialog = true
                                AppSettings.setSoloistEnabled(checked)
                            },
                        )
                    },
                    onClick = {
                        if (!soloistSupported) return@SettingsRow
                        if (!soloistEnabled && soloistKey.isBlank()) showSoloistKeyDialog = true
                        AppSettings.setSoloistEnabled(!soloistEnabled)
                    },
                )
                if (soloistSupported && soloistEnabled) {
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Rounded.Key,
                        title = stringResource(R.string.soloist_key),
                        subtitle = stringResource(
                            if (soloistKey.isBlank()) R.string.soloist_key_add else R.string.soloist_key_saved,
                        ),
                        onClick = { showSoloistKeyDialog = true },
                    )
                    RowDivider()
                    val account = soloistSetup.account
                    val expires = soloistSetup.expiresInDays
                    val pairingSubtitle = when {
                        soloistSetup.error != null -> soloistSetup.error!!
                        account != null && expires != null ->
                            stringResource(R.string.soloist_pairing_expires, account, expires)
                        account != null -> stringResource(R.string.soloist_paired_as, account)
                        else -> stringResource(R.string.soloist_pairing_waiting)
                    }
                    SettingsRow(
                        icon = Icons.Rounded.SpeakerGroup,
                        title = stringResource(R.string.soloist_pairing),
                        subtitle = pairingSubtitle,
                        // Pairing happens in the Spotify app; this gives a
                        // stopped or failed engine another run at it.
                        onClick = { if (soloistKey.isNotBlank()) SoloistEngine.retry(context) },
                    )
                    when (val download = soloistDownload) {
                        is SoloistDownload.Progress.Running -> {
                            RowDivider()
                            SettingsRow(
                                icon = Icons.Rounded.CloudDownload,
                                title = if (download.fraction != null) {
                                    stringResource(
                                        R.string.soloist_downloading,
                                        (download.fraction!! * 100).roundToInt(),
                                    )
                                } else {
                                    stringResource(R.string.soloist_downloading_unknown)
                                },
                            )
                        }
                        is SoloistDownload.Progress.Failed -> {
                            RowDivider()
                            SettingsRow(
                                icon = Icons.Rounded.CloudDownload,
                                title = stringResource(R.string.soloist_download_failed, download.message),
                            )
                        }
                        else -> Unit
                    }
                }
                FullWidthDivider()
                DestructiveRow(
                    label = stringResource(R.string.spotify_disconnect),
                    danger = true,
                    onClick = {
                        clearSpotifyWebSession()
                        AppSettings.setSpotifySpdcToken("")
                    },
                )
            }
        }

        SettingsGroup(
            header = stringResource(R.string.rich_presence),
            footer = stringResource(R.string.rich_presence_footer),
        ) {
            SettingsRow(
                icon = ImageVector.vectorResource(R.drawable.ic_discord),
                title = "Discord",
                subtitle = when {
                    discordToken.isEmpty() -> stringResource(R.string.tap_to_connect)
                    !discordRpcEnabled -> stringResource(R.string.connected_presence_off)
                    discordUsername.isNotEmpty() -> stringResource(R.string.sharing_as, discordUsername.maskedUsername(hideUserInfo))
                    else -> stringResource(R.string.sharing_listens)
                },
                onClick = onOpenDiscord,
            )
        }

        if (AppSettings.scrobblingAvailable) {
            SettingsGroup(
                header = stringResource(R.string.scrobbling),
                footer = stringResource(R.string.scrobbling_footer),
            ) {
                SettingsRow(
                    icon = Icons.Rounded.Cloud,
                    title = "ListenBrainz",
                    subtitle = if (listenBrainzEnabled && listenBrainzToken.isNotBlank()) {
                        stringResource(R.string.connected)
                    } else {
                        stringResource(R.string.enter_token_to_enable)
                    },
                    trailing = {
                        IosSwitch(
                            checked = listenBrainzEnabled,
                            onCheckedChange = { checked ->
                                if (checked && listenBrainzToken.isBlank()) {
                                    onOpenListenBrainzLogin()
                                } else {
                                    AppSettings.setListenBrainzEnabled(checked)
                                }
                            },
                        )
                    },
                    onClick = onOpenListenBrainzLogin,
                )
                if (listenBrainzEnabled && listenBrainzToken.isNotBlank()) {
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Rounded.GraphicEq,
                        title = stringResource(R.string.scrobble_primary_artist_only),
                        subtitle = stringResource(R.string.scrobble_primary_artist_only_subtitle),
                        trailing = {
                            IosSwitch(
                                checked = listenBrainzPrimaryArtistOnly,
                                onCheckedChange = AppSettings::setListenBrainzPrimaryArtistOnly,
                            )
                        },
                        onClick = { AppSettings.setListenBrainzPrimaryArtistOnly(!listenBrainzPrimaryArtistOnly) },
                    )
                }
                RowDivider()
                SettingsRow(
                    icon = Icons.Rounded.History,
                    title = "Last.fm",
                    subtitle = if (lastfmSessionKey.isNotBlank()) {
                        stringResource(R.string.signed_in_as, lastfmUsername.maskedUsername(hideUserInfo))
                    } else {
                        stringResource(R.string.tap_to_sign_in)
                    },
                    trailing = {
                        IosSwitch(
                            checked = lastfmEnabled,
                            onCheckedChange = { checked ->
                                if (checked && lastfmSessionKey.isBlank()) {
                                    onOpenLastfmLogin()
                                } else {
                                    AppSettings.setLastfmEnabled(checked)
                                }
                            },
                        )
                    },
                    onClick = {
                        if (lastfmSessionKey.isNotBlank()) {
                            AppSettings.setLastfmSessionKey("")
                            AppSettings.setLastfmUsername("")
                            AppSettings.setLastfmEnabled(false)
                            AppSettings.setLastfmScrobbleEnabled(false)
                            AppSettings.setLastfmNowPlaying(false)
                        } else {
                            onOpenLastfmLogin()
                        }
                    },
                )
                if (lastfmEnabled && lastfmSessionKey.isNotBlank()) {
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Rounded.GraphicEq,
                        title = stringResource(R.string.scrobble_tracks),
                        subtitle = stringResource(R.string.scrobble_tracks_subtitle),
                        trailing = {
                            IosSwitch(
                                checked = lastfmScrobbleEnabled,
                                onCheckedChange = AppSettings::setLastfmScrobbleEnabled,
                            )
                        },
                        onClick = { AppSettings.setLastfmScrobbleEnabled(!lastfmScrobbleEnabled) },
                    )
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Rounded.GraphicEq,
                        title = stringResource(R.string.scrobble_primary_artist_only),
                        subtitle = stringResource(R.string.scrobble_primary_artist_only_subtitle),
                        trailing = {
                            IosSwitch(
                                checked = lastfmPrimaryArtistOnly,
                                onCheckedChange = AppSettings::setLastfmPrimaryArtistOnly,
                            )
                        },
                        onClick = { AppSettings.setLastfmPrimaryArtistOnly(!lastfmPrimaryArtistOnly) },
                    )
                    RowDivider()
                    SettingsRow(
                        icon = Icons.Rounded.GraphicEq,
                        title = stringResource(R.string.now_playing),
                        subtitle = stringResource(R.string.lastfm_now_playing_subtitle),
                        trailing = {
                            IosSwitch(
                                checked = lastfmNowPlayingEnabled,
                                onCheckedChange = AppSettings::setLastfmNowPlaying,
                            )
                        },
                        onClick = { AppSettings.setLastfmNowPlaying(!lastfmNowPlayingEnabled) },
                    )
                }
            }

            if (lastfmEnabled && lastfmSessionKey.isNotBlank()) {
                SettingsGroup(header = stringResource(R.string.scrobble_timing)) {
                    SliderRow(
                        icon = Icons.Rounded.Tune,
                        title = stringResource(R.string.min_song_duration),
                        subtitle = stringResource(R.string.min_song_duration_subtitle),
                        value = "${scrobbleMinDuration}s",
                        sliderValue = scrobbleMinDuration.toFloat(),
                        onSliderValue = { AppSettings.setScrobbleMinDuration(it.roundToInt()) },
                        valueRange = 15f..120f,
                        steps = 20,
                    )
                    RowDivider()
                    SliderRow(
                        icon = Icons.Rounded.Tune,
                        title = stringResource(R.string.scrobble_delay),
                        subtitle = stringResource(R.string.scrobble_delay_subtitle),
                        value = "${(scrobbleDelayPercent * 100).roundToInt()}%",
                        sliderValue = scrobbleDelayPercent,
                        onSliderValue = { AppSettings.setScrobbleDelayPercent(it) },
                        valueRange = 0.1f..1.0f,
                        steps = 8,
                    )
                    RowDivider()
                    SliderRow(
                        icon = Icons.Rounded.Tune,
                        title = stringResource(R.string.max_delay),
                        subtitle = stringResource(R.string.max_delay_subtitle),
                        value = "${scrobbleDelaySeconds}s",
                        sliderValue = scrobbleDelaySeconds.toFloat(),
                        onSliderValue = { AppSettings.setScrobbleDelaySeconds(it.roundToInt()) },
                        valueRange = 30f..300f,
                        steps = 26,
                    )
                }
            }
        } else {
            // Left in place rather than dropped: a section that simply vanishes
            // reads as a feature that never existed, and this one is coming back.
            // The rows are dimmed and inert via `enabled = false`.
            SettingsGroup(
                header = stringResource(R.string.scrobbling),
                footer = stringResource(R.string.scrobbling_paused_footer),
            ) {
                SettingsRow(
                    icon = Icons.Rounded.Cloud,
                    title = "ListenBrainz",
                    subtitle = stringResource(R.string.back_in_future_version),
                    enabled = false,
                )
                RowDivider()
                SettingsRow(
                    icon = Icons.Rounded.History,
                    title = "Last.fm",
                    subtitle = stringResource(R.string.back_in_future_version),
                    enabled = false,
                )
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

/** A hairline across the whole card, for setting a destructive row apart from the rows above it. */
@Composable
private fun FullWidthDivider() {
    HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline)
}
