package com.music.bitchord.playback.soloist

import android.content.Context
import android.util.Log
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.sources.SourceKind
import com.music.bitchord.data.sources.SourceRegistry
import com.music.bitchord.data.sources.SourceStream
import com.music.bitchord.data.sources.SpotifyPlayback
import com.music.bitchord.data.sources.SpotifyPlaybackBackend
import com.music.bitchord.data.sources.StreamRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Spotify audio through the on-device Soloist engine.
 *
 * The catalogue side of Spotify is [com.music.bitchord.data.sources.SpotifySource];
 * this is the audio half, installed into [SpotifyPlayback] at start-up. It
 * answers with a loopback WAV URL from [SoloistBridgeServer], and the bridge's
 * reader owns the one continuous stream Soloist produces.
 *
 * The engine is deliberately optional at every step. With no key, no arm64
 * runtime, or no Spotify pairing, [isAvailable] is false and [stream] returns
 * null — the resolver then plays the same recording from another source,
 * exactly as it did before this engine existed. Once the engine is paired its
 * account is remembered, so later launches return a URL immediately and the
 * bridge waits for the process rather than the resolver waiting for it.
 */
object SoloistSpotifyBackend : SpotifyPlaybackBackend {

    private const val TAG = "SoloistBackend"

    private lateinit var context: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bridge = SoloistBridgeServer()

    /**
     * The Spotify track each media id has resolved to through this engine.
     *
     * A Spotify track reaches playback under two ids: its own
     * `src:<config>::<trackId>` when it is the queue item, and whatever id the
     * item it upgrades or substitutes for carries — usually a YouTube video id.
     * The bridge only knows Spotify track ids, so this is what lets
     * [onCurrentItem] answer for the second case.
     */
    private val mediaToSpotify = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The media id the player last reported as current. */
    @Volatile
    private var currentMediaId: String? = null

    @Volatile
    private var installed = false

    /** The key the running process was started with, so a new key restarts it. */
    @Volatile
    private var appliedKey: String? = null

    /**
     * Installs the backend for this process and starts watching the settings.
     *
     * Idempotent: [com.music.bitchord.BitChordApplication] calls it once, but
     * a test or a future caller may call it again without starting two
     * collectors or two bridges.
     */
    fun install(context: Context) {
        this.context = context.applicationContext
        if (installed) return
        installed = true
        SpotifyPlayback.install(this)
        scope.launch {
            combine(AppSettings.soloistEnabled, AppSettings.soloistKey) { enabled, key ->
                enabled to key
            }
                .distinctUntilChanged()
                .collect { (enabled, key) -> apply(enabled, key) }
        }
    }

    /**
     * Whether this build is configured to play Spotify audio itself.
     *
     * Configured, not ready: the process may still be starting, and pairing
     * happens in the Spotify app rather than here. [stream] asks the stricter
     * questions before it hands out a URL.
     */
    override val isAvailable: Boolean
        get() = installed &&
            AppSettings.soloistEnabled.value &&
            AppSettings.soloistKey.value.isNotBlank() &&
            SoloistRuntime.isSupported(context)

    /** Whether the user has paired this device with Spotify at least once. */
    fun isPaired(): Boolean = installed && SoloistEngine.isReady(context)

    override suspend fun stream(trackId: String, request: StreamRequest): SourceStream? {
        if (!isAvailable) return null
        if (!SoloistEngine.canStart(context) || !SoloistEngine.isReady(context)) {
            // The binary may need downloading, or the device may never have
            // been paired. Starting is the right move either way; this track
            // plays from a matched source instead of waiting for it.
            SoloistEngine.start(context)
            return null
        }
        if (!SoloistEngine.isProcessRunning()) SoloistEngine.start(context)
        val url = bridge.urlFor(trackId) ?: return null
        Log.i(TAG, "serving $trackId from the bridge")
        return SourceStream(url = url, format = bridge.streamFormat())
    }

    /**
     * Tells the bridge which item is current.
     *
     * This is the gate that keeps a preloaded next item from starting Soloist
     * under the track being listened to. The id is mapped to a Spotify track
     * two ways: a Spotify row names itself, and any other item resolves through
     * [mediaToSpotify] — the record [onStreamResolved] keeps of the Spotify
     * copy an upgrade or substitute produced for it. Anything that maps to
     * nothing clears the gate, so a Spotify request that is still waiting gives
     * up rather than opening the engine later.
     */
    override fun onCurrentItem(mediaId: String?) {
        if (!installed) return
        currentMediaId = mediaId
        bridge.onCurrentItem(spotifyTrackFor(mediaId))
    }

    /**
     * Records the Spotify track a resolved stream belongs to.
     *
     * The player resolves an item's URL just before opening it, which is how an
     * upgrade audition reaches the bridge before the swap has happened. When
     * that item is the one already current, the bridge is told at once so the
     * open is served instead of 503'd; a preloaded next item is left gated.
     */
    override fun onStreamResolved(mediaId: String?, url: String) {
        if (!installed || mediaId == null) return
        val trackId = bridge.trackIdIn(url) ?: return
        mediaToSpotify[mediaId] = trackId
        if (mediaId == currentMediaId) bridge.ensureCurrent(trackId)
    }

    /** The Spotify track [mediaId] plays, whether it names one or resolves to one. */
    private fun spotifyTrackFor(mediaId: String?): String? {
        if (mediaId == null) return null
        SourceRegistry.parseTrackKey(mediaId)?.let { (configId, trackId) ->
            if (SourceRegistry.config(configId)?.kind == SourceKind.SPOTIFY) return trackId
        }
        return mediaToSpotify[mediaId]
    }

    /** Whether [mediaId] has a Spotify stream behind it — see [onStreamResolved]. */
    override fun isServing(mediaId: String?): Boolean =
        installed && mediaId != null && mediaToSpotify.containsKey(mediaId)

    private fun apply(enabled: Boolean, key: String) {
        if (!installed) return
        val canRun = enabled && key.isNotBlank() && SoloistRuntime.isSupported(context)
        if (!canRun) {
            SoloistEngine.stop()
            bridge.stop()
            mediaToSpotify.clear()
            currentMediaId = null
            appliedKey = null
            return
        }
        // The key is a launch argument, so a new one means a new process; the
        // old build cannot pick it up.
        if (key != appliedKey) {
            SoloistEngine.stop()
            appliedKey = key
        }
        bridge.start()
        SoloistEngine.start(context)
    }
}
