package com.music.bitchord.playback.soloist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The seal is how a gapless engine's continuous stream is cut into tracks:
 * once Soloist is on another song, the bytes after that point must not be
 * served as this track's tail. These pin down the spool's half of it.
 */
class PcmSpoolTest {

    private fun bytes(size: Int, seed: Int = 0): ByteArray =
        ByteArray(size) { ((it + seed) and 0xFF).toByte() }

    @Test
    fun sealedSpoolReadsToTheSealThenEndsAtOnce() {
        val spool = PcmSpool()
        val generation = spool.generation()
        val audio = bytes(4_000)
        assertTrue(spool.write(audio, audio.size, generation))

        val sealAt = spool.seal(generation)
        assertEquals(audio.size.toLong(), sealAt)
        assertTrue(spool.isSealed())
        assertTrue(spool.isSealed(generation))
        assertEquals(sealAt, spool.sealedAt(generation))

        val out = ByteArray(audio.size)
        var read = 0
        while (read < audio.size) {
            val n = spool.read(read.toLong(), out, read, audio.size - read, generation)
            if (n <= 0) break
            read += n
        }
        assertEquals(audio.size, read)
        assertTrue(out.contentEquals(audio))

        // Caught up and sealed is the end of the file, not a read timeout.
        val started = System.nanoTime()
        assertEquals(0, spool.read(sealAt, ByteArray(16), 0, 16, generation, timeoutMs = 5_000))
        val waitedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("read after the seal waited ${waitedMs}ms", waitedMs < 2_000)
    }

    @Test
    fun sealingAgainKeepsTheFirstPlace() {
        val spool = PcmSpool()
        val generation = spool.generation()
        assertTrue(spool.write(bytes(100), 100, generation))

        val first = spool.seal(generation)
        assertEquals(100L, first)
        assertEquals(first, spool.seal(generation))
        assertEquals(first, spool.sealedAt(generation))
    }

    @Test
    fun resetClearsTheSealAndTakesAudioAgain() {
        val spool = PcmSpool()
        val generation = spool.generation()
        spool.write(bytes(64), 64, generation)
        spool.seal(generation)

        val next = spool.reset(0)
        assertFalse(spool.isSealed())
        assertFalse(spool.isSealed(generation))
        assertEquals(-1L, spool.sealedAt(generation))

        val audio = bytes(32, seed = 7)
        assertTrue(spool.write(audio, audio.size, next))
        val out = ByteArray(audio.size)
        assertEquals(audio.size, spool.read(0, out, 0, out.size, next))
        assertTrue(out.contentEquals(audio))
    }

    @Test
    fun sealAheadKeepsTheTailStillArrivingThenEnds() {
        // A track change is announced before the old song's last bytes have
        // come through the FIFO: the seal is placed past what was written, and
        // the tail must still be taken up to it.
        val spool = PcmSpool()
        val generation = spool.generation()
        val head = bytes(1_000)
        assertTrue(spool.write(head, head.size, generation))

        val target = 2_500L
        assertEquals(target, spool.sealAt(generation, target))
        assertTrue(spool.isSealed(generation))
        assertFalse("the tail has not arrived yet", spool.isComplete(generation))

        // More than fits up to the seal: only the part before it is kept.
        val tail = bytes(2_000, seed = 5)
        assertTrue(spool.write(tail, tail.size, generation))
        assertEquals(target, spool.totalPos())
        assertTrue(spool.isComplete(generation))

        val out = ByteArray(target.toInt())
        var read = 0
        while (read < out.size) {
            val n = spool.read(read.toLong(), out, read, out.size - read, generation)
            if (n <= 0) break
            read += n
        }
        assertEquals(target.toInt(), read)
        assertTrue(out.copyOfRange(0, head.size).contentEquals(head))
        assertTrue(out.copyOfRange(head.size, out.size).contentEquals(tail.copyOf(target.toInt() - head.size)))
        assertEquals(0, spool.read(target, ByteArray(16), 0, 16, generation, timeoutMs = 100))
    }

    @Test
    fun sealBehindTheWriterTrimsWhatHasAlreadyGonePastIt() {
        val spool = PcmSpool()
        val generation = spool.generation()
        assertTrue(spool.write(bytes(4_000), 4_000, generation))

        assertEquals(2_000L, spool.sealAt(generation, 2_000))
        assertEquals(2_000L, spool.totalPos())
        assertTrue(spool.isComplete(generation))
        assertEquals(0, spool.read(2_000, ByteArray(16), 0, 16, generation, timeoutMs = 100))
    }

    @Test
    fun writeAfterSealHoldsUntilTheNextTrackResetsIt() {
        val spool = PcmSpool()
        val generation = spool.generation()
        spool.write(bytes(64), 64, generation)
        spool.seal(generation)

        val returned = AtomicReference<Boolean?>(null)
        val writer = thread(name = "sealed-writer") {
            returned.set(spool.write(bytes(64, seed = 1), 64, generation))
        }
        Thread.sleep(150)
        assertNull("a write after the seal completed", returned.get())

        val next = spool.reset(0)
        writer.join(5_000)
        assertFalse("the writer stayed blocked after a reset", writer.isAlive)
        assertEquals(false, returned.get())
        assertFalse(spool.isSealed(next))
    }
}
