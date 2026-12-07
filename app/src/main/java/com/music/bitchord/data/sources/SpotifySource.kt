package com.music.bitchord.data.sources

import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.spotify.SpotifyLibrary
import com.music.bitchord.data.spotify.SpotifyTrack
import com.music.bitchord.data.model.Song

/**
 * The listener's Spotify catalogue as one of the app's own sources.
 *
 * This is the catalogue half of Spotify, and it is deliberately independent of
 * the audio half: searching and identity work through the web-player session
 * already connected in Settings, while [SpotifyPlayback] supplies the bytes
 * when a build has an engine for them. Without one, a row is still a real
 * queue item — [SourceResolver] resolves it against the other sources by
 * title, artist and runtime, so tapping a Spotify row plays the same recording
 * from wherever it actually can.
 *
 * Everything the rows need is already in the Spotify client the app uses for
 * the Spotify tab and playlist import: [SpotifyLibrary.searchTracks] signs its
 * requests with the session [com.music.bitchord.data.canvas.SpotifyToken]
 * mints, and the ids it returns are the ids the eventual audio engine will
 * ask Spotify for.
 */
class SpotifySource(
    override val config: SourceConfig,
) : MusicSource, SourceRegistry.ConfigBacked {

    override val configId: String get() = config.id
    override val kind: SourceKind get() = SourceKind.SPOTIFY
    override val displayName: String get() = config.label.ifBlank { SourceKind.SPOTIFY.label }

    /**
     * Cheap on purpose: the Sources screen probes every enabled source, and
     * minting a token means loading the real web player in a WebView. The
     * cookie's presence is enough to show the row as usable; a failed search
     * or stream still reports itself through the normal source paths.
     */
    override suspend fun health(): SourceHealth {
        if (AppSettings.spotifySpdcToken.value.isBlank()) {
            return SourceHealth.Rejected("Connect Spotify in Settings to search its catalogue.")
        }
        return SourceHealth.Ok(
            detail = if (SpotifyPlayback.backend.isAvailable) {
                null
            } else {
                "No Spotify audio engine in this build; tracks play from a matched source."
            },
        )
    }

    override suspend fun search(
        query: String,
        limit: Int,
        waitForAll: Boolean,
        request: StreamRequest?,
    ): List<Song> {
        // Signed out is a miss, not an error: the source stays in the walk and
        // the other catalogues answer the search.
        if (AppSettings.spotifySpdcToken.value.isBlank()) return emptyList()
        return SpotifyLibrary
            .searchTracks(query, limit.coerceIn(1, MAX_TRACKS))
            .map { it.toSourceSong() }
    }

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        val backend = SpotifyPlayback.backend
        return if (backend.isAvailable) backend.stream(trackId, request) else null
    }

    private fun SpotifyTrack.toSourceSong() = Song(
        videoId = SourceRegistry.trackKey(config.id, id),
        title = title,
        artist = artist,
        thumbnailUrl = imageUrl,
        durationText = durationMs.takeIf { it > 0 }?.let(::clock),
        albumName = album,
    )

    /** Spotify states milliseconds; the row states the same thing the way the queue reads it. */
    private fun clock(ms: Int): String {
        val seconds = ms / 1000
        return if (seconds >= 3600) {
            "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
        } else {
            "%d:%02d".format(seconds / 60, seconds % 60)
        }
    }

    private companion object {
        /** Spotify's search endpoint takes a small page; more rows than this only crowd YouTube's. */
        const val MAX_TRACKS = 50
    }
}
