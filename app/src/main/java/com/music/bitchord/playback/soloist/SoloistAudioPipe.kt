package com.music.bitchord.playback.soloist

import android.util.Log
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Reads the packets Soloist's libpulse writes into the PCM FIFO.
 *
 * The packet stream is Square's SQPC framing: a format packet when a stream
 * begins, PCM, pause, resume, flush, a "new song" marker and how far libpulse
 * is keeping ahead. The PCM may be float (Soloist's own format) or 16-bit;
 * the spool only ever sees 16-bit interleaved little-endian, which is what
 * the WAV header on the other side promises.
 *
 * A seek cannot be served from bytes the pipe has already handed over: Soloist
 * has to be told to seek, and its audio (and everything queued behind it)
 * belongs to the old place. [seekTo] resets the spool at the chosen position
 * and [discardUntilFlush] drops packets until Soloist's own flush says the
 * new place has begun.
 */
object SoloistAudioPipe {

    val spool = PcmSpool()

    @Volatile
    var paused = false
        private set

    /** Bumped on every Soloist flush; a bridge waiting for a seek can watch it. */
    @Volatile
    var flushSerial = 0
        private set

    /** Bumped when a format packet arrives, so a bridge can wait for the real rate. */
    @Volatile
    var formatSerial = 0
        private set

    /** Bumped on libpulse's 'N' (a song after a dissolve); unused by the bridge, kept for logs. */
    @Volatile
    var newSongSerial = 0
        private set

    @Volatile
    var aheadMs = 0
        private set

    @Volatile
    private var discardUntilFlush = false

    @Volatile
    private var pendingSeekBytes = -1L

    /**
     * When to stop waiting for the flush that marks a new track or seek.
     *
     * A flush is what says the old audio is gone, and normally it arrives in
     * well under a second. A stream that never sends one — an engine that has
     * already stopped, say — must not leave the bridge serving silence for
     * ever, so the wait expires and the next packet is taken as the new place.
     */
    @Volatile
    private var discardDeadline = 0L

    @Volatile
    private var reader: Thread? = null

    @Volatile
    private var input: InputStream? = null

    /**
     * The FIFO itself, kept so its unread bytes can be counted without taking
     * them. That occupancy is part of what is decoded but not yet written to
     * the spool when a track changes; see [sealTarget].
     */
    @Volatile
    private var fifoInput: FileInputStream? = null

    /** Bytes sitting in the FIFO's kernel buffer, not yet read. */
    fun fifoAvailable(): Int = runCatching { fifoInput?.available() ?: 0 }.getOrDefault(0)

    /**
     * Which track the spool's current generation is collecting, and whether
     * Soloist has actually been seen on it.
     *
     * Soloist plays gaplessly: the next song's PCM is appended to this one's
     * with no flush at a natural end, so the packet stream has no seam in it.
     * Soloist's own track state does: it changes before the next song's first
     * sample is decoded. The pump checks it per packet and seals the spool at
     * the seam, which catches it within a packet even when the HTTP reader is
     * blocked on the player's buffer and cannot check for itself.
     * [seenGeneration] keeps a stale uri (the previous track, while a play
     * command is still landing) from being read as a departure.
     */
    private val expectedLock = Any()
    private var expectedUri: String? = null
    private var expectedGeneration = -1
    private var seenGeneration = -1

    @Synchronized
    fun open(context: android.content.Context) {
        close()
        val fifo = File(context.cacheDir, "soloist-pcm")
        if (fifo.exists()) fifo.delete()
        android.system.Os.mkfifo(fifo.path, "600".toInt(8))
        spool.reset(0)
        synchronized(expectedLock) {
            expectedUri = null
            expectedGeneration = -1
            seenGeneration = -1
        }
        reader = thread(name = "soloist-audio") {
            try {
                // Read the FIFO directly rather than through a buffer: the
                // pipe's own occupancy is what a track change has to account
                // for, and a buffer in between would hide some of it.
                val source = FileInputStream(fifo)
                fifoInput = source
                DataInputStream(source).use { stream ->
                    input = stream
                    pump(stream)
                }
            } catch (_: EOFException) {
                Log.i(TAG, "Soloist closed the stream")
            } catch (t: Throwable) {
                if (t !is java.io.IOException) Log.e(TAG, "reader failed", t)
            } finally {
                input = null
                fifoInput = null
                spool.close()
            }
        }
    }

    /**
     * Starts a new track at zero, dropping the previous track's tail until
     * Soloist's own flush says the new one has begun.
     */
    fun beginTrack(trackId: String) {
        pendingSeekBytes = -1L
        discardUntilFlush = true
        discardDeadline = android.os.SystemClock.elapsedRealtime() + DISCARD_LIMIT_MS
        val generation = spool.reset(0)
        synchronized(expectedLock) {
            expectedUri = "spotify:track:$trackId"
            expectedGeneration = generation
            seenGeneration = -1
        }
    }

    /**
     * Moves the spool to [positionBytes] and drops incoming audio until
     * Soloist flushes, which is the point its seek has actually landed.
     */
    fun seekTo(positionBytes: Long) {
        pendingSeekBytes = positionBytes
        discardUntilFlush = true
        discardDeadline = android.os.SystemClock.elapsedRealtime() + DISCARD_LIMIT_MS
        val generation = spool.reset(positionBytes)
        synchronized(expectedLock) { expectedGeneration = generation }
    }

    /**
     * Whether incoming audio is still being dropped for a new track or seek.
     *
     * The bridge uses this to tell "Soloist has not reached the new place yet"
     * apart from "this track has ended": the first must wait, the second may
     * be padded with silence so the player sees a complete file.
     */
    fun isDiscarding(): Boolean =
        discardUntilFlush && android.os.SystemClock.elapsedRealtime() < discardDeadline

    @Synchronized
    fun close() {
        runCatching { input?.close() }
        input = null
        fifoInput = null
        synchronized(expectedLock) {
            expectedUri = null
            expectedGeneration = -1
            seenGeneration = -1
        }
        reader?.let { old ->
            old.join(1_500)
            if (old.isAlive) old.interrupt()
        }
        reader = null
        spool.close()
    }

    private fun pump(stream: DataInputStream) {
        val head = ByteArray(12)
        var bytes = ByteArray(1 shl 16)
        var shorts = ByteArray(0)
        while (true) {
            stream.readFully(head)
            check(
                head[0] == 'S'.code.toByte() && head[1] == 'Q'.code.toByte() &&
                    head[2] == 'P'.code.toByte() && head[3] == 'C'.code.toByte(),
            ) { "lost framing" }
            val length = ByteBuffer.wrap(head, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int
            when (head[4].toInt().toChar()) {
                'H' -> {
                    val format = ByteArray(length).also { stream.readFully(it) }
                    val b = ByteBuffer.wrap(format).order(ByteOrder.LITTLE_ENDIAN)
                    val rate = b.int
                    val channels = b.int
                    // 2 is float, Soloist's own; 1 (or a header without it) 16-bit.
                    val isFloat = length >= 12 && b.int == 2
                    spool.setFormat(
                        PcmSpool.Format(
                            sampleRate = rate.takeIf { it in 8_000..384_000 } ?: 44_100,
                            channels = channels.takeIf { it in 1..8 } ?: 2,
                        ),
                    )
                    // A fresh stream means a fresh place: a seek that was
                    // waiting for a flush has already landed by definition.
                    discardUntilFlush = false
                    pendingSeekBytes = -1L
                    formatSerial++
                    formatEncoding = isFloat
                    Log.i(TAG, "stream: $rate Hz, $channels ch, ${if (isFloat) "float" else "16-bit"}")
                }

                'A' -> {
                    if (length > bytes.size) bytes = ByteArray(length)
                    stream.readFully(bytes, 0, length)
                    if (discardUntilFlush) {
                        if (android.os.SystemClock.elapsedRealtime() < discardDeadline) continue
                        discardUntilFlush = false
                    }
                    val generation = spool.generation()
                    sealIfLeftOf(generation)
                    val payload: ByteArray
                    val size: Int
                    if (formatEncoding) {
                        val count = length / 4
                        if (shorts.size < count * 2) shorts = ByteArray(count * 2)
                        val floats = ByteBuffer.wrap(bytes, 0, count * 4)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer()
                        for (i in 0 until count) {
                            val sample = (floats.get(i) * 32767f).coerceIn(-32768f, 32767f).toInt()
                            shorts[i * 2] = (sample and 0xFF).toByte()
                            shorts[i * 2 + 1] = ((sample shr 8) and 0xFF).toByte()
                        }
                        payload = shorts
                        size = count * 2
                    } else {
                        payload = bytes
                        size = length
                    }
                    spool.write(payload, size, generation)
                }

                'P' -> {
                    paused = true
                    Log.i(TAG, "pause")
                }

                'R' -> {
                    paused = false
                    Log.i(TAG, "resume")
                }

                'F' -> {
                    // What was queued belonged to the old place. A seek's
                    // reset already happened, so the next packet is the new one.
                    discardUntilFlush = false
                    pendingSeekBytes = -1L
                    flushSerial++
                    Log.i(TAG, "flush")
                }

                'N' -> {
                    newSongSerial++
                    Log.i(TAG, "new song after dissolve")
                }

                'L' -> {
                    val told = ByteArray(length).also { stream.readFully(it) }
                    if (length >= 4) aheadMs = ByteBuffer.wrap(told).order(ByteOrder.LITTLE_ENDIAN).int
                }

                else -> skipFully(stream, length)
            }
        }
    }

    /** Consumes [length] bytes even when the FIFO hands them over in pieces. */
    private fun skipFully(stream: InputStream, length: Int) {
        var left = length
        while (left > 0) {
            val skipped = stream.skip(left.toLong())
            if (skipped > 0) {
                left -= skipped.toInt()
            } else {
                // A pipe cannot skip what it does not have; read one byte to
                // wait for more rather than spinning.
                if (stream.read() < 0) throw EOFException()
                left--
            }
        }
    }

    /**
     * Seals the spool if Soloist has left the track [generation] serves.
     *
     * The pump is the thread that turns packets into spooled audio, so a
     * departure is caught here within a packet of it even when the HTTP
     * reader is blocked. This is the fallback for a change the WebSocket
     * event missed; [onSoloistTrack] is the precise one, because it runs at
     * the instant Soloist names the next song — see [sealTarget].
     */
    fun sealIfLeftOf(generation: Int) {
        val current = SoloistEngine.state.value.uri ?: return
        synchronized(expectedLock) {
            if (!departed(generation, current)) return
            seal(generation, current)
        }
    }

    /**
     * Called from the engine's WebSocket thread the moment Soloist names a
     * track, which is when it starts *decoding* it. This is the seam: the old
     * song's last samples are still in the pulse ring and the FIFO, so the
     * event is early by exactly what [sealTarget] adds back.
     */
    fun onSoloistTrack(uri: String) {
        synchronized(expectedLock) {
            if (expectedGeneration != spool.generation()) return
            if (!departed(expectedGeneration, uri)) return
            seal(expectedGeneration, uri)
        }
    }

    /**
     * Whether [current] means Soloist has moved off the track [generation]
     * serves. A different uri *before* the expected one has ever been seen is
     * just the previous track's state while a play command lands, not a
     * departure. Called with [expectedLock] held.
     */
    private fun departed(generation: Int, current: String): Boolean {
        val want = expectedUri ?: return false
        if (expectedGeneration != generation) return false
        if (current == want) {
            seenGeneration = generation
            return false
        }
        return seenGeneration == generation
    }

    /**
     * Seals [generation] at the byte Soloist has *decoded* to, which is this
     * song's real end, not the byte the writer has reached. Called with
     * [expectedLock] held.
     */
    private fun seal(generation: Int, current: String) {
        if (spool.isSealed(generation)) return
        val target = sealTarget()
        val at = spool.sealAt(generation, target)
        if (at >= 0) {
            Log.i(
                TAG,
                "sealed $generation at $at (ring ${aheadMs}ms, fifo ${fifoAvailable()}B, " +
                    "wrote ${spool.totalPos()}); Soloist is on $current",
            )
        }
    }

    /**
     * The absolute byte position Soloist has decoded to: what the writer has
     * put into the spool, plus the old song still in the FIFO, plus the pulse
     * ring. At the instant of a track change all three hold the *old* song —
     * Soloist announces the new one before any of its audio is written — so
     * their sum is where this song really ends. A small margin biases the seal
     * a hair late, which is inaudible, rather than a hair early, which would
     * cut the last note.
     */
    private fun sealTarget(): Long {
        val format = spool.format
        val ringMs = aheadMs.coerceIn(0, MAX_AHEAD_MS).toLong()
        val fifoRaw = fifoAvailable().toLong()
        // The FIFO carries Soloist's own samples (32-bit float when lossless),
        // the spool carries 16-bit; turn one into the other by frame.
        val fifoPcm = if (formatEncoding) (fifoRaw / 4) * 2 else fifoRaw
        return spool.totalPos() + format.bytesForMs(ringMs) + fifoPcm +
            format.bytesForMs(SEAL_MARGIN_MS)
    }

    /** Whether the current stream's samples are float; set by the last 'H'. */
    @Volatile
    private var formatEncoding = false

    private const val TAG = "SoloistAudioPipe"

    /** How long a new track or seek waits for Soloist's flush before taking packets anyway. */
    private const val DISCARD_LIMIT_MS = 3_000L

    /** A stale or wild `L` reading must not move a seal by seconds. */
    private const val MAX_AHEAD_MS = 5_000

    /** Bias a seal late by this much: silence at the end beats a clipped note. */
    private const val SEAL_MARGIN_MS = 30L
}
