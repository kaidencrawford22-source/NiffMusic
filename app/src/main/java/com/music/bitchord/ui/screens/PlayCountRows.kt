package com.music.bitchord.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.DetailPage
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.playcount.PlayCountSource
import com.music.bitchord.data.playcount.PlayCounts
import com.music.bitchord.data.playcount.SpotifyPlayCounts
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.spotify.SpotifyPlayCountsApi

/**
 * Where the play counts on song rows come from now: the choice in Settings,
 * and YouTube Music in place of Spotify while no Spotify account is signed in.
 */
@Composable
internal fun rememberPlayCountSource(): PlayCountSource {
    val chosen by AppSettings.playCountSource.collectAsStateWithLifecycle()
    val spotifyToken by AppSettings.spotifySpdcToken.collectAsStateWithLifecycle()
    return chosen.effective(spotifyToken.isNotBlank())
}

/**
 * With Spotify as the source, gets Spotify's counts for the [songs] of an
 * artist page or an album page. The counts arrive in [PlayCounts]. A page of
 * a different type, and a different source, send nothing. True while the
 * counts are being looked for, for the rows to show the loading wave in
 * their place (see [playCountLabel]).
 */
@Composable
internal fun SpotifyPlayCountLoader(page: DetailPage, songs: List<Song>, source: PlayCountSource): Boolean {
    val asks = spotifyCountsAsked(source, page.type, songs.any { it.localUri == null })
    val loading = remember(page.browseId, source) { mutableStateOf(asks) }
    LaunchedEffect(page.browseId, page.title, page.type, source, songs) {
        if (!spotifyCountsAsked(source, page.type, songs.any { it.localUri == null })) {
            loading.value = false
            return@LaunchedEffect
        }
        loading.value = true
        val rows = songs.filter { it.localUri == null }.map { it.playCountRow() }
        try {
            when (page.type) {
                BrowseType.ARTIST -> {
                    SpotifyPlayCountsApi.install()
                    SpotifyPlayCounts.loadArtist(page.title, rows)
                }
                BrowseType.ALBUM -> {
                    SpotifyPlayCountsApi.install()
                    SpotifyPlayCounts.loadAlbum(page.title, songs.firstOrNull()?.artist.orEmpty(), rows)
                }
                else -> Unit
            }
        } catch (failure: Exception) {
            if (failure is kotlinx.coroutines.CancellationException) throw failure
        } finally {
            // Over, counted or not: the rows with none go back to their artist.
            loading.value = false
        }
    }
    return loading.value && asks
}

/** Whether Spotify is asked for a page's counts at all: its source, an artist or album page, songs not on the device. Pure. */
internal fun spotifyCountsAsked(source: PlayCountSource, type: BrowseType, hasRemoteSongs: Boolean): Boolean =
    source == PlayCountSource.SPOTIFY && hasRemoteSongs && (type == BrowseType.ARTIST || type == BrowseType.ALBUM)

internal fun Song.playCountRow() = SpotifyPlayCounts.Row(videoId, title, artist)

/**
 * The play count that a row shows for [videoId], or null when [source] has
 * none. YouTube Music's count is in YouTube's own words, which round it
 * ("4.8M plays"): that is all YouTube Music gives for a list. Spotify's is
 * exact, and shown in full, in the phone's own digit grouping ("4,123,456").
 */
internal fun playCountLabel(
    videoId: String,
    source: PlayCountSource,
    /** Spotify's counts for the page are still being looked for: no count yet is the loading wave. */
    loading: Boolean = false,
): String? = when (source) {
    PlayCountSource.OFF -> null
    PlayCountSource.YOUTUBE -> PlayCounts.youtubeText(videoId)?.let(::playCountShown)
    PlayCountSource.SPOTIFY -> PlayCounts.spotifyCount(videoId)?.let { PLAY_GLYPH + fullCount(it) }
        ?: com.music.bitchord.ui.components.PLAY_COUNT_LOADING.takeIf { loading }
}

/** [count] in full, grouped as the phone's language groups digits. Pure, for the tests. */
internal fun fullCount(count: Long, locale: java.util.Locale = java.util.Locale.getDefault()): String =
    java.text.NumberFormat.getIntegerInstance(locale).format(count)

/**
 * A play count as a row shows it: a filled play glyph and the short number,
 * "▶ 4.1M", the word "plays" left off. A count in YouTube's own words keeps
 * its number ("4.1M plays" is 4.1M); one with no number first is shown whole.
 */
internal fun playCountShown(text: String): String {
    // Only an English count is read for its number; one in another language is shown whole.
    val english = PlayCounts.tallyNumber(text) != null || PlayCounts.tallyNumber("$text plays") != null
    val number = PLAY_COUNT_NUMBER.find(text.trim())?.value?.trim()?.takeIf { english } ?: text.trim()
    return "$PLAY_GLYPH$number"
}

/** The mark before a count, which the row draws as the filled play icon: see [com.music.bitchord.ui.components.PlayCountAwareText]. */
internal const val PLAY_GLYPH = com.music.bitchord.ui.components.PLAY_COUNT_MARK

private val PLAY_COUNT_NUMBER = Regex("""^\d[\d.,\u00A0 ]*\s*[KMBkmb]?(?=\s|$)""")

/**
 * The row's second line on an artist or album page. With YouTube Music's
 * counts, the artist and then the count ("Porter Robinson · ▶︎ 4.1M"; the row
 * cuts the artist short before the count); with Spotify's, the full count
 * alone ("▶︎ 4,123,456"), the page already saying whose songs these are. The
 * artist alone where the row has no count (Play Counts off, or not known yet).
 */
internal fun playCountSubtitle(count: String?, artist: String, source: PlayCountSource): String = when {
    count == null -> artist
    // The wave alone, in the count's place: Spotify's count stands alone on the line.
    count == com.music.bitchord.ui.components.PLAY_COUNT_LOADING -> count
    source == PlayCountSource.YOUTUBE && artist.isNotBlank() -> "$artist · $count"
    else -> count
}
