package com.music.bitchord.playback.soloist

import java.util.ArrayDeque

/**
 * The bridge's buffer between Soloist's FIFO and the HTTP reader.
 *
 * Soloist writes at whatever pace its own decoder gets data; ExoPlayer reads
 * at the rate it plays. The spool sits between them with absolute byte
 * positions, so a Range request can ask for a place in the track and a seek
 * can throw the old audio away without either side having to know about the
 * other. Writes block once [AHEAD_SECONDS] are ahead of the reader: that is
 * the backpressure that keeps Soloist from racing through a whole track, and
 * pausing (the reader stops) naturally stops Soloist behind it.
 *
 * Audio is always 16-bit interleaved PCM by the time it reaches here;
 * [SoloistAudioPipe] converts Soloist's float packets.
 */
class PcmSpool {

    data class Format(val sampleRate: Int = 44_100, val channels: Int = 2) {
        val bytesPerSecond: Int get() = sampleRate * channels * 2
        val bytesPerFrame: Int get() = channels * 2
        fun msForBytes(bytes: Long): Long =
            if (bytesPerSecond <= 0) 0 else bytes * 1000 / bytesPerSecond
        fun bytesForMs(ms: Long): Long =
            if (bytesPerSecond <= 0) 0 else ms * bytesPerSecond / 1000
    }

    private val lock = Object()
    private val chunks = ArrayDeque<ByteArray>()

    /** Absolute position of the first byte in [chunks]. */
    private var basePos = 0L

    /** Absolute position one past the last byte written. */
    private var totalPos = 0L

    /** Absolute position one past the last byte written, for a caller timing a seal. */
    fun totalPos(): Long = synchronized(lock) { totalPos }

    /** Where the current reader has got to; writes stop [AHEAD_SECONDS] past it. */
    private var readerPos = 0L

    /** Bumped on every reset, so a stalled write from an older stream gives up. */
    private var generation = 0

    private var closed = false

    /**
     * The generation whose track has ended, or -1.
     *
     * Soloist plays gaplessly: at a natural end it writes the next song's PCM
     * straight after this one's, with no flush and no new stream, so the packet
     * stream alone cannot say where the track ended. The bridge knows from
     * Soloist's own track state, and seals the spool there. A sealed spool
     * holds back writes (backpressure, so Soloist cannot run through its own
     * queue) and ends a read at its last byte, so the bridge pads the rest of
     * the file with silence instead of serving the next song into this one.
     */
    private var sealedGeneration = -1

    /** The last byte written when [sealedGeneration] was sealed. */
    private var sealedPos = -1L

    @Volatile
    var format: Format = Format()
        private set

    /** How much audio is allowed to sit ahead of the reader. */
    private val aheadBytes: Int
        get() = format.bytesPerSecond * AHEAD_SECONDS

    fun setFormat(format: Format) {
        synchronized(lock) {
            this.format = format
            lock.notifyAll()
        }
    }

    /** The generation a writer should pass back to [write]; changes on every reset. */
    fun generation(): Int = synchronized(lock) { generation }

    /**
     * Throws away everything and starts again at [position]. Returns the new
     * generation; a write from the old one returns false.
     */
    fun reset(position: Long = 0L): Int = synchronized(lock) {
        generation++
        sealedGeneration = -1
        sealedPos = -1L
        chunks.clear()
        basePos = position
        totalPos = position
        readerPos = position
        closed = false
        lock.notifyAll()
        generation
    }

    /**
     * Marks the end of the track [generation] serves, at the last byte written
     * so far. Idempotent: sealing a generation twice keeps the first place.
     *
     * Returns the byte position of the seal, or -1 when [generation] is no
     * longer the current one (a reset has already moved on, so there is
     * nothing here to seal).
     */
    fun seal(generation: Int): Long = sealAt(generation, totalPos())

    /**
     * Marks the end of the track [generation] serves at absolute byte
     * [position], which need not have been written yet.
     *
     * This is the seam that [seal]'s "wherever the writer has got to" cannot
     * express: Soloist announces a new song when it *decodes* it, well before
     * the last of the old one has come through the FIFO, so the true end is a
     * little past the writer's position at the announcement. Writes up to
     * [position] are kept and the rest held back; anything already written past
     * it (a late announcement) is trimmed away. Idempotent: the first seal of a
     * generation wins.
     *
     * Returns the sealed position, or -1 when [generation] is no longer the
     * current one.
     */
    fun sealAt(generation: Int, position: Long): Long = synchronized(lock) {
        if (generation != this.generation) return -1L
        if (sealedGeneration == generation) return sealedPos
        val at = maxOf(position, basePos)
        if (at < totalPos) trimTo(at)
        sealedGeneration = generation
        sealedPos = at
        lock.notifyAll()
        at
    }

    /** Whether the current generation has been sealed. */
    fun isSealed(): Boolean = synchronized(lock) { sealedGeneration == generation }

    /** Whether [generation] is the current, sealed generation. */
    fun isSealed(generation: Int): Boolean =
        synchronized(lock) { generation == this.generation && sealedGeneration == generation }

    /**
     * Whether every byte up to the seal of [generation] has been written, so a
     * reader that reaches the end can be padded with silence. Not the same as
     * [isSealed]: at the moment of the announcement the seal sits ahead of the
     * writer, and the old song's tail is still arriving.
     */
    fun isComplete(generation: Int): Boolean = synchronized(lock) {
        generation == this.generation && sealedGeneration == generation && totalPos >= sealedPos
    }

    /** Where the sealed generation ends, or -1 when [generation] is not sealed. */
    fun sealedAt(generation: Int): Long = synchronized(lock) {
        if (generation == this.generation && sealedGeneration == generation) sealedPos else -1L
    }

    /** Drops everything past absolute [position]. Called with [lock] held. */
    private fun trimTo(position: Long) {
        while (totalPos > position && chunks.isNotEmpty()) {
            val last = chunks.peekLast()
            val start = totalPos - last.size
            chunks.removeLast()
            if (start >= position) {
                totalPos = start
            } else {
                val keep = (position - start).toInt()
                if (keep > 0) chunks.addLast(last.copyOf(keep))
                totalPos = position
            }
        }
        if (totalPos > position) totalPos = position
    }

    /**
     * Appends [length] bytes of [bytes] belonging to [generation]. Returns
     * false when a reset happened while waiting, which means the packet is
     * from a stream nobody wants any more.
     */
    fun write(bytes: ByteArray, length: Int, generation: Int): Boolean {
        if (length <= 0) return true
        val copy = bytes.copyOf(length)
        synchronized(lock) {
            while (true) {
                if (closed || generation != this.generation) return false
                if (sealedGeneration == generation) {
                    // This generation's track has ended. Bytes up to the seal
                    // still belong to it (Soloist announced the next song
                    // before this one's tail had come through the FIFO), so
                    // take them; past the seal the packet is the next song's,
                    // held (backpressure, so it cannot race through its own
                    // queue) until a reset or a close lets this writer go.
                    val room = (sealedPos - totalPos).coerceAtMost(length.toLong()).toInt()
                    if (room <= 0) {
                        lock.wait(200)
                        continue
                    }
                    chunks.addLast(if (room == length) copy else copy.copyOf(room))
                    totalPos += room
                    lock.notifyAll()
                    return true
                }
                if (totalPos - readerPos <= aheadBytes) break
                lock.wait(200)
            }
            chunks.addLast(copy)
            totalPos += length
            lock.notifyAll()
            return true
        }
    }

    /**
     * Reads up to [length] bytes at absolute [position], waiting [timeoutMs]
     * for them when they are not there yet.
     *
     * Returns the number of bytes copied, 0 when the wait expired, or -1 when
     * the spool was reset/closed or [position] is older than what is kept.
     */
    fun read(position: Long, dst: ByteArray, off: Int, length: Int, generation: Int, timeoutMs: Long = 2_000): Int {
        synchronized(lock) {
            val until = System.currentTimeMillis() + timeoutMs
            while (true) {
                if (closed || generation != this.generation) return -1
                if (position < basePos) return -1
                if (position < totalPos) {
                    var skip = position - basePos
                    var written = 0
                    for (chunk in chunks) {
                        if (skip >= chunk.size) {
                            skip -= chunk.size
                            continue
                        }
                        val take = minOf(length - written, chunk.size - skip.toInt())
                        System.arraycopy(chunk, skip.toInt(), dst, off + written, take)
                        written += take
                        skip = 0
                        if (written == length) break
                    }
                    readerPos = maxOf(readerPos, position + written)
                    prune()
                    lock.notifyAll()
                    return written
                }
                // Sealed and all of it written: no more audio will ever arrive
                // for this generation, so answer at once (as the true end of
                // the file) rather than making every reader wait out the
                // timeout. A seal that is still ahead of the writer is the
                // old song's tail in flight, so keep waiting for it.
                if (sealedGeneration == generation && totalPos >= sealedPos) return 0
                val left = until - System.currentTimeMillis()
                if (left <= 0) return 0
                lock.wait(minOf(left, 250))
            }
        }
    }

    /** Releases chunks the reader has passed. Called with [lock] held. */
    private fun prune() {
        while (chunks.isNotEmpty()) {
            val first = chunks.first()
            if (basePos + first.size <= readerPos) {
                basePos += first.size
                chunks.removeFirst()
            } else {
                break
            }
        }
    }

    /** Ends the stream: a reader blocked in [read] wakes with -1. */
    fun close() {
        synchronized(lock) {
            closed = true
            chunks.clear()
            lock.notifyAll()
        }
    }

    private companion object {
        /** Enough to absorb a seek's round trip without letting Soloist run away. */
        const val AHEAD_SECONDS = 20
    }
}
