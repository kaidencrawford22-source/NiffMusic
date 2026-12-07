package com.music.bitchord.data.sources

/**
 * The engine that turns a Spotify track id into bytes the player can open.
 *
 * Catalogue and audio are deliberately two problems. [SpotifySource] already
 * knows how to ask Spotify what it has; this is the other half, and it is a
 * seam because the honest answer today is "no engine is installed". A build
 * that ships one installs it into [SpotifyPlayback.backend] at start-up.
 *
 * The contract is one track at a time, because that is what [SourceStream] is:
 * a single openable URL. Two of the obvious engines do not fit it —
 *
 *  - Soloist (Spotify's own headless player) writes a continuous PCM stream
 *    into a FIFO, and the Web Playback SDK plays inside a WebView. Neither is
 *    a URL a track can be opened from without a second player path that reads
 *    its own audio clock.
 *  - librespot is the same shape: it owns the output, not the player.
 *
 * So an engine of that kind belongs beside [MusicSource], not behind it. What
 * this seam *can* serve is an engine that hands over exactly one track — a
 * decrypted file, a local proxy scoped to one track, or a remote URL. Keeping
 * it here means a catalogue row is a first-class queue item either way: with
 * no engine, [SourceResolver] falls back to another source that has the same
 * recording instead of failing the tap.
 */
interface SpotifyPlaybackBackend {
    /** Whether this build has an engine that can serve Spotify audio at all. */
    val isAvailable: Boolean

    /**
     * @param trackId Spotify's own base-62 track id, as issued by
     *   [com.music.bitchord.data.spotify.SpotifyTrack.id].
     * @return an openable stream, or null when this engine cannot serve this
     *   track — the same miss [MusicSource.stream] describes.
     */
    suspend fun stream(trackId: String, request: StreamRequest): SourceStream?

    /**
     * The queue item the player has made current, as a media id.
     *
     * An engine that emits one continuous stream (rather than one file per
     * track) has to know when a track is really the one playing: the player
     * opens a request for the next item before the current one has ended, and
     * starting that request early would cut the track being listened to.
     * Called on every media-item transition; null means whatever is current is
     * not a Spotify track. Engines with a per-track URL can ignore it.
     */
    fun onCurrentItem(mediaId: String?) = Unit

    /**
     * A stream this engine produced has just been resolved for [mediaId].
     *
     * The player resolves a queue item's URL the moment it is about to open it
     * — which is before the item is current, and, for a quality upgrade, for a
     * media id that is not a Spotify row at all (a YouTube track whose better
     * copy happens to be on Spotify). An engine whose bridge gates on the
     * current item needs this to learn that the item now playing has a Spotify
     * stream, so it can serve it without waiting for a transition that has
     * already happened. [url] is the resolved URL; engines that do not use a
     * per-track URL can ignore it.
     */
    fun onStreamResolved(mediaId: String?, url: String) = Unit

    /**
     * Whether [mediaId] is playing (or about to play) from this engine.
     *
     * A build that routes everything through Spotify uses this to leave its
     * own tracks alone: the normal quality hunt exists to move a track off a
     * source that only had a lossy copy, but here Spotify *is* the source the
     * listener chose, and swapping it mid-song would be the opposite of what
     * the toggle asked for.
     */
    fun isServing(mediaId: String?): Boolean = false
}

/**
 * The engine installed for this process, if any.
 *
 * Held as a mutable property rather than a constructor argument so a source
 * built once keeps working when the engine is installed or swapped later;
 * [SpotifySource] reads it at call time.
 */
object SpotifyPlayback {
    @Volatile
    var backend: SpotifyPlaybackBackend = Unavailable
        private set

    /** Installs [engine] for the rest of the process, or [Unavailable] when null. */
    fun install(engine: SpotifyPlaybackBackend?) {
        backend = engine ?: Unavailable
    }

    /**
     * The default: a catalogue that searches and falls back.
     *
     * Kept as a real object rather than a nullable check so every caller can
     * ask the same question without one of them forgetting the null branch.
     */
    private object Unavailable : SpotifyPlaybackBackend {
        override val isAvailable: Boolean = false

        override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? = null
    }
}
