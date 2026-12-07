package com.music.bitchord.playback.soloist

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.music.bitchord.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Soloist, Spotify's own headless player, as this app's playback engine.
 *
 * Soloist owns the audio output: it writes a continuous PCM stream into the
 * FIFO [SoloistAudioPipe] reads, and is driven over its local WebSocket. The
 * bridge turns that stream into one WAV per track for ExoPlayer, so the app's
 * queue, equaliser, MediaSession and scrobbling stay exactly where they were.
 *
 * The process is deliberately small: it downloads Spotify's own build (the
 * binary cannot ship in an APK), runs it from the app's native library dir
 * through Square's glibc launcher, and keeps its credentials between runs.
 * Pairing is done once from the Spotify app's Devices list — the ZeroConf
 * announcement is made by Android because Soloist cannot see an IPv4 address
 * inside the sandbox.
 */
object SoloistEngine {
    private const val TAG = "Soloist"
    private const val PREF = "soloist"

    data class State(
        val running: Boolean = false,
        val loggedIn: Boolean = false,
        /** idle, playing, paused or buffering, as Soloist says it. */
        val status: String = "idle",
        val uri: String? = null,
        val durationMs: Long = 0,
        val positionMs: Long = 0,
        /** Bumped on every track_changed, so the same URI twice is still news. */
        val trackSerial: Int = 0,
    ) {
        val playing: Boolean get() = status == "playing" || status == "buffering"
    }

    data class Setup(
        val account: String? = null,
        val expiresInDays: Int? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _setup = MutableStateFlow(Setup())
    val setup: StateFlow<Setup> = _setup.asStateFlow()

    private val _failed = MutableStateFlow<String?>(null)
    val failed: StateFlow<String?> = _failed.asStateFlow()

    @Volatile
    var deviceId: String? = null
        private set

    private lateinit var context: Context
    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var launching = false

    @Volatile
    private var stopping = false

    @Volatile
    private var crashes = 0

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var expiresInDays: Int? = null

    @Volatile
    private var restartedForPlayAt = 0L

    @Volatile
    private var requestedTrackId: String? = null

    @Volatile
    private var requestedTrackAt = 0L

    private val pending = ArrayDeque<String>()
    private val playLock = Any()

    /** The parser's own clock, so a seek can be answered before Soloist reports. */
    @Volatile
    private var localPositionAt = 0L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** The account Soloist last signed in to, remembered across its restarts. */
    fun signedInAccount(context: Context): String? = prefs(context).getString("account", null)

    /** A key and the binary: all Soloist needs to start. */
    fun canStart(context: Context): Boolean =
        SoloistRuntime.isSupported(context) &&
            SoloistRuntime.isInstalled(context) &&
            SoloistRuntime.key(context).isNotEmpty()

    /** Whether the engine is running and has told us it is signed in. */
    fun isReady(context: Context): Boolean =
        _state.value.loggedIn || signedInAccount(context) != null

    fun isProcessRunning(): Boolean = process?.isAlive == true

    /** The listener's Soloist key, read from the settings at launch. */
    fun key(context: Context): String = SoloistRuntime.key(context)

    @Synchronized
    fun start(context: Context) {
        this.context = context.applicationContext
        if (process?.isAlive == true || launching) return
        if (!SoloistRuntime.isSupported(this.context)) {
            _setup.update { it.copy(error = "Soloist's arm64 runtime is not in this build.") }
            return
        }
        val key = SoloistRuntime.key(this.context)
        if (key.isEmpty()) {
            _setup.update { it.copy(error = "Add your Soloist key first.") }
            return
        }
        launching = true
        _failed.value = null
        lastError = null
        Thread({
            try {
                launch()
            } catch (t: Throwable) {
                Log.e(TAG, "start failed", t)
                lastError = t.message ?: t.javaClass.simpleName
                _setup.update { it.copy(error = lastError) }
            } finally {
                launching = false
            }
        }, "soloist-launch").start()
    }

    @Synchronized
    fun stop() {
        stopping = true
        runCatching { socket?.close(1000, null) }
        socket = null
        process?.let { running ->
            runCatching { running.destroy() }
            runCatching { running.waitFor(3, TimeUnit.SECONDS) }
            if (running.isAlive) runCatching { running.destroyForcibly() }
            runCatching { running.waitFor(2, TimeUnit.SECONDS) }
        }
        process = null
        SoloistAudioPipe.close()
        _state.value = State()
        if (::context.isInitialized) {
            SoloistZeroConf.withdraw(context)
            runCatching { killStrays() }
        }
        stopping = false
    }

    /** Something changed that may let Soloist run again. */
    fun retry(context: Context) {
        crashes = 0
        _failed.value = null
        _setup.update { it.copy(error = null) }
        start(context)
    }

    /**
     * Sends one track to Soloist. The WebSocket command takes a single URI,
     * which is exactly the shape of a queue row here; the app decides what
     * comes next, not Soloist's own context.
     *
     * [force] starts the same track again — a repeat, or a request that
     * arrived after the previous one had already ended. Without it a retried
     * HTTP open for a track sent moments ago is left alone rather than
     * restarting it from the top.
     */
    fun playTrack(trackId: String, force: Boolean = false) {
        val uri = "spotify:track:$trackId"
        val now = System.currentTimeMillis()
        synchronized(playLock) {
            if (!force && requestedTrackId == trackId && now - requestedTrackAt < 20_000) return
            requestedTrackId = trackId
            requestedTrackAt = now
            localPositionAt = 0L
            _state.update { it.copy(positionMs = 0) }
        }
        command("play", "uri" to uri)
    }

    fun prepare(trackId: String) {
        // No-op on Soloist itself; kept as the seam a bridge calls when an
        // item becomes current and its request may be waiting behind others.
        requestedTrackId = trackId
    }

    fun pause() = command("pause")

    fun resume() = command("play")

    fun seek(positionMs: Long) {
        localPositionAt = positionMs
        _state.update { it.copy(positionMs = positionMs) }
        command("seek", "position_ms" to positionMs)
    }

    fun setVolume(volume: Double) = command("set_volume", "volume" to volume)

    fun positionMs(): Long = _state.value.positionMs

    // ------------------------------------------------------------- lifecycle

    private fun launch() {
        val app = context
        killStrays()
        val dir = SoloistRuntime.install(app)
        if (!SoloistRuntime.binary(app).exists()) {
            Log.i(TAG, "Soloist binary missing; fetching it")
            val fetched = kotlinx.coroutines.runBlocking {
                SoloistDownload.fetch(app)
            }
            if (!fetched && !SoloistRuntime.binary(app).exists()) {
                lastError = "Soloist could not be downloaded. Check the connection and try again."
                _setup.update { it.copy(error = lastError) }
                return
            }
        }
        SoloistRuntime.writeResolver(app, dir)
        SoloistRuntime.writeQuality(dir, QUALITY_VERY_HIGH, normalise = true)
        SoloistAudioPipe.open(app)

        val fifo = File(app.cacheDir, "soloist-pcm")
        val key = SoloistRuntime.key(app)
        if (key.isEmpty()) {
            lastError = "Add your Soloist key first."
            _setup.update { it.copy(error = lastError) }
            return
        }

        // A newer build, when Spotify has one: builds stop working about
        // ninety days after release. Taken at the next start.
        scope.launch { SoloistDownload.fetch(app) }

        val builder = ProcessBuilder(
            SoloistRuntime.command(app, dir) + listOf(
                "-n", deviceName(app),
                "-D", File(dir, "data").path,
                "-C", File(dir, "cache").path,
                "-z", cacheSizeMb(dir).toString(),
                "-i", "100",
                "-w", "127.0.0.1:0",
                "-v",
                "-k", key,
            ),
        ).directory(dir).redirectErrorStream(true)
        SoloistRuntime.environment(app, dir, builder.environment())
        builder.environment()["SQUARE_PCM_FIFO"] = fifo.path
        // The bridge is one track at a time and ExoPlayer does the seams:
        // no dissolve, no crossfade, no tail of the old song in the new file.
        builder.environment()["SQUARE_XFADE_MS"] = "0"
        builder.environment()["SQUARE_XFADE_MAX_MS"] = "0"

        val started = builder.start()
        process = started
        launching = false
        _state.update { it.copy(running = true) }
        Log.i(TAG, "started")

        val recent = ArrayDeque<String>()
        runCatching {
            started.inputStream.bufferedReader().forEachLine { line ->
                recent.addLast(line)
                if (recent.size > 40) recent.removeFirst()
                readLog(line)
            }
        }
        val code = runCatching { started.waitFor() }.getOrNull()
        Log.i(TAG, "exited $code")

        val unasked = process === started && !stopping
        runCatching { socket?.close(1000, null) }
        socket = null
        SoloistZeroConf.withdraw(app)
        SoloistAudioPipe.close()
        if (unasked) {
            process = null
            _state.value = State()
            lastError = (recent.lastOrNull { " E [" in it || "rror" in it } ?: recent.lastOrNull())
                ?.replace(COLOUR, "")?.substringAfter("] ")?.trim()
            _setup.update { it.copy(error = lastError) }
            val expired = (expiresInDays ?: 1) <= 0
            if (AppSettings.soloistEnabled.value && !expired && crashes < 1) {
                crashes++
                Thread.sleep(2_000)
                start(app)
            } else {
                _failed.value = lastError ?: "Soloist stopped"
                if (expired) {
                    scope.launch { SoloistDownload.fetch(app, force = true) }
                }
            }
        }
    }

    private fun deviceName(context: Context): String =
        context.applicationInfo.loadLabel(context.packageManager).toString().take(63).ifBlank { "NiffMusic" }

    private fun cacheSizeMb(dir: File): Long {
        val free = runCatching { android.os.StatFs(dir.path).availableBytes / (1024 * 1024) }.getOrDefault(0L)
        return (free / 10).coerceIn(300L, 2_048L)
    }

    /** Kills any Soloist of this app's left alive, found by its command line. */
    private fun killStrays() {
        val data = "/soloist/data"
        val found = File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().mapNotNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
            if (pid == android.os.Process.myPid()) return@mapNotNull null
            val cmdline = runCatching { File(dir, "cmdline").readBytes() }.getOrNull() ?: return@mapNotNull null
            val args = String(cmdline).split('\u0000')
            pid.takeIf { args.firstOrNull()?.endsWith("libsqld.so") == true && args.any { data in it } }
        }
        if (found.isEmpty()) return
        found.forEach {
            Log.w(TAG, "killing a Soloist left running (pid $it)")
            android.os.Process.sendSignal(it, android.os.Process.SIGNAL_KILL)
        }
        val until = SystemClock.elapsedRealtime() + 3_000
        while (SystemClock.elapsedRealtime() < until && found.any { File("/proc/$it").exists() }) {
            Thread.sleep(50)
        }
    }

    private val zeroconfLine = Regex("""ZeroConf service on port (\d+) path (\S+)""")
    private val expiresLine = Regex("""client expires in (-?\d+) days""")
    private val accountLine = Regex("""logged in as (\S+)""")
    private val deviceLine = Regex("""device_id=([0-9a-f-]{8,})""")
    private val socketLine = Regex("""websocket server listening on 127\.0\.0\.1:(\d+)""")
    private val colour = Regex("\u001B\\[[0-9;]*m")
    private val COLOUR = colour

    private fun readLog(raw: String) {
        val line = raw.replace(colour, "")
        if (line.startsWith("SQ") || " E [" in line || " W [" in line) Log.i(TAG, line)
        deviceLine.find(line)?.let { deviceId = it.groupValues[1] }
        socketLine.find(line)?.let { connect(it.groupValues[1].toInt()) }
        zeroconfLine.find(line)?.let {
            SoloistZeroConf.announce(context, it.groupValues[1].toInt(), it.groupValues[2])
        }
        expiresLine.find(line)?.let { match ->
            val days = match.groupValues[1].toInt()
            expiresInDays = days
            _setup.update { it.copy(expiresInDays = days) }
        }
        accountLine.find(line)?.let { match ->
            signedIn(match.groupValues[1])
            crashes = 0
        }
        if (" E [" in line || "rror" in line) {
            lastError = line.replace(colour, "").substringAfter("] ").trim()
            if (!_state.value.loggedIn) _setup.update { it.copy(error = lastError) }
        }
    }

    private fun signedIn(name: String) {
        _setup.update { it.copy(account = name, error = null) }
        prefs(context).edit().putString("account", name).apply()
        _failed.value = null
        _state.update { it.copy(loggedIn = true) }
        Log.i(TAG, "signed in as $name")
    }

    // ------------------------------------------------------------- WebSocket

    private fun connect(port: Int) {
        if (socket != null) return
        val request = Request.Builder().url("ws://127.0.0.1:$port").build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "socket open")
                webSocket.send(json("get_state").toString())
                webSocket.send(json("get_auth_state").toString())
                flushPending(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { onEvent(JSONObject(text)) }
                    .onFailure { Log.w(TAG, "event not understood: $text", it) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "socket failed: $t")
                if (socket === webSocket) socket = null
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket) socket = null
            }
        })
    }

    private fun json(command: String): JSONObject =
        JSONObject().put("type", "command").put("command", command)

    private fun flushPending(webSocket: WebSocket) {
        synchronized(pending) {
            while (pending.isNotEmpty()) {
                runCatching { webSocket.send(pending.removeFirst()) }
            }
        }
    }

    private fun command(name: String, vararg fields: Pair<String, Any>) {
        val message = json(name)
        fields.forEach { (key, value) -> message.put(key, value) }
        val text = message.toString()
        val current = socket
        if (current == null) {
            synchronized(pending) {
                // Only the newest play matters; the rest would start stale tracks.
                if (name == "play") pending.clear()
                pending.addLast(text)
            }
            Log.i(TAG, "queued $name until the socket opens")
            return
        }
        if (!current.send(text)) Log.w(TAG, "not sent: $name")
    }

    private fun onEvent(event: JSONObject) {
        when (event.optString("type")) {
            "auth_state" -> {
                _state.update { it.copy(loggedIn = event.optBoolean("logged_in")) }
                if (event.optBoolean("logged_in")) {
                    val name = listOf("username", "user", "canonical_username", "display_name")
                        .firstNotNullOfOrNull { key -> event.optString(key).takeIf(String::isNotEmpty) }
                    if (name != null) signedIn(name) else _state.update { it.copy(loggedIn = true) }
                }
            }

            "position_sync" -> {
                event.optJSONObject("position")?.let { position ->
                    if (position.has("position_ms")) {
                        _state.update { it.copy(positionMs = position.optLong("position_ms")) }
                    }
                }
            }

            "playback_state", "state", "get_state" -> {
                val item = event.optJSONObject("item")
                val uri = item?.optString("uri")?.takeIf(String::isNotEmpty)
                val status = event.optString("status", _state.value.status)
                val position = event.optJSONObject("position")?.takeIf { it.has("position_ms") }
                    ?.optLong("position_ms")
                _state.update {
                    it.copy(
                        loggedIn = it.loggedIn || event.optBoolean("logged_in", false),
                        status = status,
                        uri = uri ?: it.uri,
                        durationMs = durationOf(item).takeIf { duration -> duration > 0 } ?: it.durationMs,
                        positionMs = position ?: it.positionMs,
                    )
                }
                // A track named here is one Soloist has already been seen on:
                // the pipe uses that to tell a real departure from the old
                // track's state lingering while a play command lands.
                if (uri != null) SoloistAudioPipe.onSoloistTrack(uri)
            }

            "track_changed" -> {
                val item = event.optJSONObject("item")
                val uri = item?.optString("uri")?.takeIf(String::isNotEmpty)
                _state.update {
                    it.copy(
                        uri = uri ?: it.uri,
                        durationMs = durationOf(item).takeIf { duration -> duration > 0 } ?: it.durationMs,
                        trackSerial = it.trackSerial + 1,
                        positionMs = 0,
                    )
                }
                // The seam: Soloist starts decoding the new song now, so the
                // old one's tail is still in the pulse ring and FIFO. The pipe
                // seals the old track at the byte Soloist has decoded to.
                if (uri != null) SoloistAudioPipe.onSoloistTrack(uri)
            }

            "playback_changed" -> {
                _state.update { it.copy(status = event.optString("status", it.status)) }
            }

            "error" -> {
                val message = event.optString("message")
                Log.w(TAG, "Soloist says: $message")
                _setup.update { it.copy(error = message) }
            }
        }
    }

    private fun durationOf(item: JSONObject?): Long =
        item?.optJSONObject("decorations")?.optJSONObject("playback")?.optLong("duration_ms")
            ?: item?.optLong("duration_ms")
            ?: 0L

    private const val QUALITY_VERY_HIGH = 4
}
