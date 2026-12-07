package com.music.bitchord.playback.soloist

import android.util.Log
import com.music.bitchord.data.sources.StreamFormat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import kotlin.concurrent.thread

/**
 * One Spotify track, as one seekable WAV file, on loopback.
 *
 * Soloist owns a single continuous PCM stream: it decides what plays and when,
 * and it has no per-track URL. The player, meanwhile, opens a URL per track
 * and seeks by reopening it at a byte offset. This sits between the two. Each
 * `GET /spotify/<trackId>.wav` turns into a WAV file whose header describes
 * the track's duration, and the PCM behind it is read out of
 * [SoloistAudioPipe]'s spool.
 *
 * Three things make that safe:
 *
 *  - **The current item, not the connection, decides.** The player opens the
 *    next item's data source before the current one ends. A request for a
 *    track that is not current waits for [PlaybackService][com.music.bitchord.playback.PlaybackService]
 *    to say it has become current (through [onCurrentItem]); until then it
 *    neither starts Soloist nor touches the spool. A request that waits too
 *    long is answered 503 so the player tries again rather than hearing a
 *    track restart underneath it.
 *  - **One stream at a time.** A new request supersedes the one before it.
 *    For a different track (or a new play of the same one) Soloist is told to
 *    play; for a seek, it is told to seek and the spool is reset to the new
 *    position. The old reader wakes on the reset and goes away.
 *  - **Backpressure is the pause button.** [PcmSpool] only lets Soloist run
 *    about twenty seconds ahead of the reader. A paused player stops reading,
 *    so Soloist's writes stop too, without any pause plumbing between them.
 *
 * The URL is loopback-only and the server is bound to `127.0.0.1`; see the
 * cleartext exception in `network_security_config.xml`.
 */
class SoloistBridgeServer {

    private val lock = Object()
    private val streamLock = Any()

    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null

    /** What the player says is current; null until it says something. */
    private var currentTrackId: String? = null
    private var receivedCurrent = false
    private var currentEpoch = 0L

    /** The reader that is allowed to touch the spool, if any. */
    private var session: Attempt? = null
    private var attempts = 0L

    /**
     * The epoch and track Soloist was last told to start.
     *
     * Kept apart from [session] because the player closes the old connection
     * before it opens the new one on a seek: by then there is no session to
     * compare against, and a request at a byte offset for the track already
     * playing must still be a seek rather than a restart from the top.
     */
    @Volatile
    private var startedEpoch = -1L

    @Volatile
    private var startedTrackId: String? = null

    @Synchronized
    fun start(): Int? {
        server?.let { if (!it.isClosed) return it.localPort }
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), 0), 8)
            server = socket
            acceptThread = thread(name = "soloist-bridge", isDaemon = true) { acceptLoop(socket) }
            Log.i(TAG, "listening on $LOOPBACK:${socket.localPort}")
            socket.localPort
        } catch (t: Throwable) {
            Log.w(TAG, "could not start: $t")
            null
        }
    }

    @Synchronized
    fun stop() {
        synchronized(lock) {
            currentTrackId = null
            receivedCurrent = true
            currentEpoch++
            startedEpoch = -1L
            startedTrackId = null
            lock.notifyAll()
        }
        session?.cancel()
        session = null
        runCatching { server?.close() }
        server = null
        acceptThread = null
    }

    fun isRunning(): Boolean = server?.isClosed == false

    /**
     * The player's current item, in the vocabulary this bridge needs.
     *
     * Called on every media-item transition, so a new occurrence of the same
     * track (repeat one) is still news: [currentEpoch] moves even when the id
     * does not, and a request that arrives after it starts the track again
     * rather than seeking inside the one that ended.
     */
    fun onCurrentItem(trackId: String?) {
        synchronized(lock) {
            currentTrackId = trackId
            receivedCurrent = true
            currentEpoch++
            lock.notifyAll()
        }
        if (trackId == null) session?.cancel()
        Log.i(TAG, "current track $trackId")
    }

    /**
     * Asserts [trackId] as current without disturbing the epoch when it already
     * is.
     *
     * [onCurrentItem] is the transition signal and moves the epoch every time,
     * because a repeat of the same track is news. This is the other caller: a
     * stream that has just been resolved for the item already playing (an
     * upgrade audition, or any re-open of the current track). Bumping the epoch
     * there would make the next byte-offset request look like a restart rather
     * than the seek it is, so this only moves things when the current track
     * genuinely changes.
     */
    fun ensureCurrent(trackId: String?) {
        synchronized(lock) {
            if (receivedCurrent && currentTrackId == trackId) return
            currentTrackId = trackId
            receivedCurrent = true
            currentEpoch++
            lock.notifyAll()
        }
        if (trackId == null) session?.cancel()
    }

    fun urlFor(trackId: String): String? {
        val port = start() ?: return null
        return "http://$LOOPBACK:$port/spotify/$trackId.wav"
    }

    /** The Spotify track id a bridge URL points at, or null if [url] is not one. */
    fun trackIdIn(url: String): String? {
        val at = url.indexOf("/spotify/")
        if (at < 0) return null
        return trackIdOf(url.substring(at))
    }

    /** What the bridge promises the decoder: converted 16-bit PCM in a WAV. */
    fun streamFormat(): StreamFormat {
        val format = SoloistAudioPipe.spool.format
        return StreamFormat(
            codec = "pcm_s16le",
            kbps = format.bytesPerSecond * 8 / 1000,
            sampleRateHz = format.sampleRate,
            bitDepth = 16,
        )
    }

    // ------------------------------------------------------------- accepting

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                if (!socket.isClosed) Log.w(TAG, "accept failed: $t")
                break
            }
            thread(name = "soloist-bridge-conn", isDaemon = true) {
                try {
                    handle(client)
                } catch (t: Throwable) {
                    if (t !is java.io.IOException) Log.w(TAG, "connection failed", t)
                } finally {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = SOCKET_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val output = BufferedOutputStream(client.getOutputStream())
        val request = readRequest(input) ?: return
        if (request.method != "GET" && request.method != "HEAD") {
            respond(output, 405, "Method Not Allowed")
            return
        }
        val trackId = trackIdOf(request.path)
        if (trackId == null) {
            respond(output, 404, "Not Found")
            return
        }
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        if (!awaitCurrent(trackId, deadline)) {
            Log.i(TAG, "not current yet: $trackId")
            respond(output, 503, "Service Unavailable", mapOf("Retry-After" to "2"))
            return
        }
        val range = request.headers["range"]
        val attempt = begin(trackId, range)
        try {
            if (!awaitReady(attempt, deadline)) {
                Log.i(TAG, "engine did not become ready for $trackId")
                respond(output, 503, "Service Unavailable", mapOf("Retry-After" to "2"))
                return
            }
            serve(attempt, request, output)
        } finally {
            attempt.cancel()
            synchronized(streamLock) {
                if (session === attempt) session = null
            }
        }
    }

    /**
     * Waits until [trackId] is the item the player has made current.
     *
     * The very first request of a session can arrive before any transition has
     * been reported (a queue restored paused, for instance); with no signal at
     * all, and no reader in hand, there is nothing to interrupt, so it claims
     * the track. Once the player has said something, only its word counts.
     */
    private fun awaitCurrent(trackId: String, deadline: Long): Boolean {
        synchronized(lock) {
            while (currentTrackId != trackId) {
                if (!receivedCurrent && session == null) {
                    currentTrackId = trackId
                    currentEpoch++
                    return true
                }
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                lock.wait(minOf(left, 250L))
            }
            return true
        }
    }

    // ------------------------------------------------------------- preparation

    /**
     * Decides what this request means and gets the engine moving.
     *
     * A request for a different track (or the same track in a new epoch) starts
     * that track; a request inside the track that is already current is a seek,
     * and the spool is moved to the requested byte before any audio is served.
     */
    private fun begin(trackId: String, rangeHeader: String?): Attempt {
        synchronized(streamLock) {
            session?.cancel()
            val epoch = synchronized(lock) { currentEpoch }
            // A new epoch means the player has made this item current again —
            // a different track, or the same one repeated. Either way Soloist
            // starts it; anything else is a new request inside the track that
            // is already running, which is a seek.
            val restart = startedEpoch != epoch || startedTrackId != trackId
            val requestedStart = if (restart) 0L else pcmStartOf(rangeHeader)
            if (restart) {
                SoloistAudioPipe.beginTrack(trackId)
                // The same track in a new epoch (repeat one) must start again;
                // a different track is news to the engine anyway.
                val repeat = startedTrackId == trackId
                SoloistEngine.playTrack(trackId, force = repeat)
                startedEpoch = epoch
                startedTrackId = trackId
            } else {
                SoloistAudioPipe.seekTo(requestedStart)
                SoloistEngine.seek(msFor(requestedStart))
            }
            val attempt = Attempt(++attempts, trackId, epoch, requestedStart)
            session = attempt
            return attempt
        }
    }

    /**
     * Waits for Soloist to own the track and for the bridge's format to be
     * known, so the WAV header can state a real length.
     */
    private fun awaitReady(attempt: Attempt, deadline: Long): Boolean {
        val uri = "spotify:track:${attempt.trackId}"
        var formatWaitedUntil = 0L
        while (true) {
            if (!attempt.isActive()) return false
            val state = SoloistEngine.state.value
            if (state.uri == uri && state.durationMs > 0) {
                // A new process sends its format with the first audio. Once
                // seen it stays, but the first track must not be described
                // with the default rate if Soloist is running at another.
                if (SoloistAudioPipe.formatSerial > 0) return true
                if (formatWaitedUntil == 0L) formatWaitedUntil = System.currentTimeMillis() + FORMAT_WAIT_MS
                if (System.currentTimeMillis() >= formatWaitedUntil) return true
            }
            if (System.currentTimeMillis() >= deadline) return false
            if (!SoloistEngine.isProcessRunning() && SoloistEngine.failed.value != null) return false
            Thread.sleep(100)
        }
    }

    // ------------------------------------------------------------- serving

    private fun serve(attempt: Attempt, request: Request, output: OutputStream) {
        val format = SoloistAudioPipe.spool.format
        val durationMs = SoloistEngine.state.value.durationMs
        if (durationMs <= 0) return
        val dataBytes = durationMs * format.bytesPerSecond / 1000
        val totalBytes = WAV_HEADER_BYTES + dataBytes
        val requested = parseRange(request.headers["range"], totalBytes)
        if (requested == null && request.headers["range"] != null) {
            respond(
                output,
                416,
                "Range Not Satisfiable",
                mapOf("Content-Range" to "bytes */$totalBytes"),
            )
            return
        }
        val start = requested?.start ?: 0L
        val end = requested?.end ?: (totalBytes - 1)
        val length = end - start + 1
        val headers = linkedMapOf(
            "Content-Type" to "audio/wav",
            "Accept-Ranges" to "bytes",
            "Content-Length" to length.toString(),
            "Cache-Control" to "no-store",
        )
        if (requested != null) headers["Content-Range"] = "bytes $start-$end/$totalBytes"
        respond(output, if (requested != null) 206 else 200, if (requested != null) "Partial Content" else "OK", headers)
        if (request.method == "HEAD") return

        val header = wavHeader(format, dataBytes)
        var position = start
        var pcmPosition = if (start > WAV_HEADER_BYTES) start - WAV_HEADER_BYTES else 0L
        val pcmEnd = end - WAV_HEADER_BYTES
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var stalledSince = 0L
        while (position <= end) {
            if (!attempt.isActive()) return
            // Soloist appends the next song's PCM to this one's with no flush
            // at a natural end, so its stream has no marker for where this
            // track stopped. Its own track state does: once it is on another
            // track, the last byte written is this track's real end, and the
            // rest of the file is silence rather than the next queue song.
            sealIfLeft(attempt)
            // The header is a prefix of the response; a seek inside it is rare
            // (only when the player restarts a load from the very beginning).
            if (position < WAV_HEADER_BYTES) {
                val to = minOf(WAV_HEADER_BYTES.toLong(), end + 1)
                output.write(header, position.toInt(), (to - position).toInt())
                position = to
                continue
            }
            val want = minOf(buffer.size.toLong(), end - position + 1, pcmEnd - pcmPosition + 1)
            if (want <= 0) break
            val read = attempt.read(pcmPosition, buffer, want.toInt())
            when {
                read < 0 -> return
                read > 0 -> {
                    output.write(buffer, 0, read)
                    position += read
                    pcmPosition += read
                    stalledSince = 0L
                    output.flush()
                }
                else -> {
                    // A seek or a new track is still being set up: Soloist is
                    // discarding the old place, so silence here is expected
                    // and must not be mistaken for the end of the track.
                    if (SoloistAudioPipe.isDiscarding()) {
                        stalledSince = 0L
                        continue
                    }
                    // Sealed: the track has really ended (Soloist is on another
                    // one) and every byte of it has arrived, so everything left
                    // in the file is silence. Pad it at once; there is nothing
                    // to wait for.
                    if (attempt.sealed) {
                        position += fillSilence(output, end - position + 1)
                        stalledSince = 0L
                        continue
                    }
                    // No audio yet. If Soloist has moved on or stopped
                    // altogether, the track is shorter than its stated
                    // duration: pad the rest with silence so the player sees a
                    // complete file rather than a truncated one.
                    val now = System.currentTimeMillis()
                    if (stalledSince == 0L) stalledSince = now
                    if (trackOver(attempt.trackId) && now - stalledSince > SILENCE_GRACE_MS) {
                        position += fillSilence(output, end - position + 1)
                        stalledSince = 0L
                    } else if (now - stalledSince > STALL_LIMIT_MS) {
                        Log.w(TAG, "no audio for ${STALL_LIMIT_MS}ms; ending ${attempt.trackId}")
                        return
                    }
                }
            }
        }
        output.flush()
    }

    private fun fillSilence(output: OutputStream, bytes: Long): Long {
        val buffer = ByteArray(8 * 1024)
        var left = bytes
        while (left > 0) {
            val n = minOf(buffer.size.toLong(), left).toInt()
            output.write(buffer, 0, n)
            left -= n
        }
        return bytes
    }

    private fun trackOver(trackId: String): Boolean {
        val state = SoloistEngine.state.value
        return state.uri != "spotify:track:$trackId" || state.status == "idle"
    }

    /**
     * Notes when [attempt]'s track has really ended — Soloist is on another
     * one and the old song's last byte has been written to the spool.
     *
     * Gapless playback writes the next song straight after this one, and the
     * packet stream cannot tell where the seam is. The pipe places the seal at
     * the byte Soloist has *decoded* to when it names the next song (see
     * [SoloistAudioPipe.onSoloistTrack]), which is a little past where the
     * writer had got to at that instant. [sealed] means that last byte has now
     * arrived, so the rest of the file can be padded with silence.
     */
    private fun sealIfLeft(attempt: Attempt) {
        if (attempt.sealed) return
        SoloistAudioPipe.sealIfLeftOf(attempt.generation)
        if (!SoloistAudioPipe.spool.isComplete(attempt.generation)) return
        attempt.sealed = true
        Log.i(TAG, "sealed ${attempt.trackId} at ${SoloistAudioPipe.spool.sealedAt(attempt.generation)}")
    }

    // ------------------------------------------------------------- requests

    private data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
    )

    private data class ByteRange(val start: Long, val end: Long)

    private fun readRequest(input: InputStream): Request? {
        val line = readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size < 2) return null
        val headers = mutableMapOf<String, String>()
        while (true) {
            val raw = readLine(input) ?: return null
            if (raw.isEmpty()) break
            val colon = raw.indexOf(':')
            if (colon > 0) headers[raw.substring(0, colon).trim().lowercase(Locale.ROOT)] = raw.substring(colon + 1).trim()
        }
        return Request(parts[0].uppercase(Locale.ROOT), parts[1], headers)
    }

    private fun readLine(input: InputStream): String? {
        val text = StringBuilder()
        while (true) {
            val byte = input.read()
            if (byte < 0) return if (text.isEmpty()) null else text.toString()
            if (byte == '\n'.code) return text.toString().trimEnd('\r')
            if (text.length < MAX_LINE) text.append(byte.toChar())
        }
    }

    private fun trackIdOf(path: String): String? {
        val clean = path.substringBefore('?')
        if (!clean.startsWith("/spotify/")) return null
        val name = clean.removePrefix("/spotify/").removeSuffix(".wav")
        return name.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() } }
    }

    private fun parseRange(raw: String?, total: Long): ByteRange? {
        if (raw == null) return null
        if (!raw.startsWith("bytes=", ignoreCase = true)) return null
        val spec = raw.substring(6).substringBefore(',').trim()
        if (spec.isEmpty()) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startText = spec.substring(0, dash).trim()
        val endText = spec.substring(dash + 1).trim()
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull() ?: return null
            if (suffix <= 0) return null
            return ByteRange(maxOf(0, total - suffix), total - 1)
        }
        val start = startText.toLongOrNull() ?: return null
        if (start >= total) return null
        val end = endText.toLongOrNull()?.coerceAtMost(total - 1) ?: (total - 1)
        return if (end < start) null else ByteRange(start, end)
    }

    private fun respond(
        output: OutputStream,
        code: Int,
        reason: String,
        headers: Map<String, String> = emptyMap(),
    ) {
        val text = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Connection: close\r\n")
            headers.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
            append("\r\n")
        }
        output.write(text.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    // ------------------------------------------------------------- audio format

    private fun pcmStartOf(rangeHeader: String?): Long {
        val total = Long.MAX_VALUE
        val start = parseRange(rangeHeader, total)?.start ?: 0L
        return maxOf(0L, start - WAV_HEADER_BYTES)
    }

    private fun msFor(pcmBytes: Long): Long {
        val bytesPerSecond = SoloistAudioPipe.spool.format.bytesPerSecond
        return if (bytesPerSecond <= 0) 0 else pcmBytes * 1000 / bytesPerSecond
    }

    private fun wavHeader(format: PcmSpool.Format, dataBytes: Long): ByteArray {
        val header = ByteArray(WAV_HEADER_BYTES)
        fun writeAscii(offset: Int, value: String) {
            value.toByteArray(Charsets.US_ASCII).copyInto(header, offset)
        }
        fun writeInt(offset: Int, value: Long) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
            header[offset + 2] = ((value shr 16) and 0xFF).toByte()
            header[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun writeShort(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        val channels = format.channels
        val rate = format.sampleRate
        val blockAlign = channels * 2
        val byteRate = rate * blockAlign
        writeAscii(0, "RIFF")
        writeInt(4, 36 + dataBytes)
        writeAscii(8, "WAVE")
        writeAscii(12, "fmt ")
        writeInt(16, 16)
        writeShort(20, 1) // PCM
        writeShort(22, channels)
        writeInt(24, rate.toLong())
        writeInt(28, byteRate.toLong())
        writeShort(32, blockAlign)
        writeShort(34, 16)
        writeAscii(36, "data")
        writeInt(40, dataBytes)
        return header
    }

    // ------------------------------------------------------------- the reader

    /**
     * One request's claim on the spool. [cancel] makes it give up at its next
     * check; the spool reset that a newer request performs wakes it sooner.
     */
    private class Attempt(
        val id: Long,
        val trackId: String,
        val epoch: Long,
        val startPcm: Long,
    ) {
        /** The spool generation this request reads; a reset moves past it. */
        val generation = SoloistAudioPipe.spool.generation()

        @Volatile
        var sealed = false

        @Volatile
        private var cancelled = false

        fun cancel() {
            cancelled = true
        }

        fun isActive(): Boolean = !cancelled

        fun read(position: Long, buffer: ByteArray, length: Int): Int =
            SoloistAudioPipe.spool.read(position, buffer, 0, length, generation, READ_TIMEOUT_MS)

        companion object {
            private const val READ_TIMEOUT_MS = 2_000L
        }
    }

    private companion object {
        const val TAG = "SoloistBridge"

        /** Loopback only: nothing off this phone can open the bridge. */
        const val LOOPBACK = "127.0.0.1"

        const val WAV_HEADER_BYTES = 44
        const val READ_CHUNK_BYTES = 64 * 1024
        const val MAX_LINE = 8 * 1024
        const val SOCKET_TIMEOUT_MS = 30_000

        /** How long a request may wait to become current (and then ready). */
        const val READY_TIMEOUT_MS = 24_000L

        /** How long the first track waits for Soloist's real format packet. */
        const val FORMAT_WAIT_MS = 2_000L

        /** How long a stopped track may produce nothing before its tail is padded. */
        const val SILENCE_GRACE_MS = 1_500L

        /** How long the engine may produce nothing at all before the response ends. */
        const val STALL_LIMIT_MS = 20_000L
    }
}
