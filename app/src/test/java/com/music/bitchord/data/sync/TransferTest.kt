package com.music.bitchord.data.sync

import com.music.bitchord.data.stats.DeviceSlice
import com.music.bitchord.data.stats.StoredBucket
import com.music.bitchord.data.stats.TrackEntry
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class TransferTest {

    private val sender = "11111111-aaaa-bbbb-cccc-000000000001"
    private val receiver = "22222222-aaaa-bbbb-cccc-000000000002"

    /** Two connected loopback sockets' streams: (a's input, a's output) and (b's input, b's output). */
    private fun pipes(): Pair<Pair<java.io.InputStream, java.io.OutputStream>, Pair<java.io.InputStream, java.io.OutputStream>> {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val a = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        val b = server.accept()
        server.close()
        return (a.getInputStream() to a.getOutputStream()) to (b.getInputStream() to b.getOutputStream())
    }

    @Test
    fun handshakeAgreesOnTheCodeAndSealsBothWays() {
        val (a, b) = pipes()
        var receiverLink: TransferLink? = null
        val t = thread { receiverLink = TransferLink.open(b.first, b.second, initiator = false, name = "Tablet", id = receiver) }
        val senderLink = TransferLink.open(a.first, a.second, initiator = true, name = "Phone", id = sender)
        t.join()
        val other = receiverLink!!
        assertEquals("Tablet", senderLink.peer.name)
        assertEquals("Phone", other.peer.name)
        assertEquals(senderLink.code, other.code)
        assertEquals(4, senderLink.code.length)
        assertTrue(senderLink.code.all { it.isDigit() })

        val secret = "password=hunter2".encodeToByteArray()
        senderLink.send("package", secret)
        val (type, body) = other.receive()
        assertEquals("package", type)
        assertArrayEquals(secret, body)
        other.sendMessage(TransferLink.Message(TransferLink.DONE, "ok"))
        assertEquals(TransferLink.DONE, senderLink.receiveMessage().type)
    }

    @Test
    fun theSealedBytesDoNotHoldThePlainText() {
        val (a, b) = pipes()
        // Tap what the receiver's end reads by reading it ourselves after the handshake.
        var receiverLink: TransferLink? = null
        val t = thread { receiverLink = TransferLink.open(b.first, b.second, initiator = false, name = "B", id = receiver) }
        val link = TransferLink.open(a.first, a.second, initiator = true, name = "A", id = sender)
        t.join()
        link.send("package", "SECRET-PASSWORD".encodeToByteArray())
        val raw = TransferLink.readFrame(DataInputStream(b.first), TransferLink.MAX_FRAME)
        assertTrue(!raw.decodeToString().contains("SECRET-PASSWORD"))
        assertTrue(receiverLink != null)
    }

    @Test
    fun aTamperedFrameIsRefused() {
        val (a, b) = pipes()
        var receiverLink: TransferLink? = null
        val t = thread { receiverLink = TransferLink.open(b.first, b.second, initiator = false, name = "B", id = receiver) }
        val link = TransferLink.open(a.first, a.second, initiator = true, name = "A", id = sender)
        t.join()
        // Seal a frame into a buffer, flip one bit, and feed it to the receiver as if from the wire.
        val (tapIn, tapOut) = PipedInputStream(1 shl 16).let { it to PipedOutputStream(it) }
        val captured = ByteArrayOutputStream()
        link.send("package", "hello".encodeToByteArray())
        val frame = TransferLink.readFrame(DataInputStream(b.first), TransferLink.MAX_FRAME)
        frame[frame.size - 3] = (frame[frame.size - 3].toInt() xor 1).toByte()
        TransferLink.writeFrame(DataOutputStream(captured), frame, TransferLink.MAX_FRAME)
        tapOut.write(captured.toByteArray())
        tapOut.flush()
        // A link reading from the tampered stream with the receiver's keys.
        val tampered = receiverLinkReading(receiverLink!!, tapIn)
        try {
            tampered.receive()
            fail("a tampered frame opened")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("intact"))
        }
    }

    /** The same keys, reading from [input]: reflection-free, by re-reading through the link's own stream swap. */
    private fun receiverLinkReading(link: TransferLink, input: java.io.InputStream): TransferLink {
        val field = TransferLink::class.java.getDeclaredField("input")
        field.isAccessible = true
        field.set(link, DataInputStream(input))
        return link
    }

    @Test
    fun anOversizedHelloIsRefused() {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).writeInt(TransferLink.MAX_HELLO + 1)
        try {
            TransferLink.open(ByteArrayInputStream(bytes.toByteArray()), ByteArrayOutputStream(), initiator = false, name = "B", id = receiver)
            fail()
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("large"))
        }
    }

    @Test
    fun hkdfMatchesRfc5869CaseOne() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val okm = TransferLink.hkdf(ikm, salt, info, 42)
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            okm.joinToString("") { "%02x".format(it) },
        )
    }

    // ── Whole conversations over loopback sockets ───────────────────────────

    private fun pkg(time: Long = 5_000) = TransferPackage(
        fromId = sender,
        fromName = "Phone",
        prefs = mapOf(
            SyncPolicy.SETTINGS_FILE to mapOf(
                "custom_speed_dial_pins" to SyncedValue(com.music.bitchord.data.stats.Backup.PrefValue.of("""[{"id":"VL2"},{"id":"VL1"}]"""), time),
                "theme_mode" to SyncedValue(com.music.bitchord.data.stats.Backup.PrefValue.of("DARK"), time),
            ),
        ),
        webDav = TransferPackage.WebDavSetup("https://dav.example/", "me", "pw"),
        provider = SyncProvider.WEBDAV.key,
        listening = listOf(
            DeviceSlice(sender, "Phone", listOf(bucket("2026-11", 4_000, sender))),
            DeviceSlice("33333333-aaaa-bbbb-cccc-000000000003", "Old phone", listOf(bucket("2026-01", 1_000, null))),
            // A copy of the receiver's own months, which must never overwrite its own.
            DeviceSlice(receiver, "Tablet", listOf(bucket("2026-11", 999_000, receiver))),
        ),
    )

    private fun bucket(month: String, ms: Long, device: String?) = StoredBucket(
        version = 2, month = month, device = device, updatedAt = 10L,
        tracks = listOf(TrackEntry(id = "x", ms = ms, plays = 1)), totalMs = ms, totalPlays = 1,
    )

    private fun <T> loopback(block: suspend kotlinx.coroutines.CoroutineScope.(server: ServerSocket, client: Socket) -> T): T {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
        return try {
            runBlocking { withTimeout(30_000) { this.block(server, client) } }
        } finally {
            runCatching { client.close() }
            runCatching { server.close() }
        }
    }

    @Test
    fun acceptedTransferAppliesByTheSyncRules() = loopback { server, client ->
        val tablet = FakeDevice(receiver, "Tablet") { 1L }
        tablet.play("2026-11", 7_000)
        tablet.set(SyncPolicy.SETTINGS_FILE, "custom_speed_dial_rows", 3)
        var senderCode = ""
        var receiverCode = ""
        val receiving = async(kotlinx.coroutines.Dispatchers.IO) {
            val accepted = server.accept()
            TransferSession.receive(
                accepted, "Tablet", receiver,
                ask = { _, code ->
                    receiverCode = code
                    true
                },
                apply = { applyTransfer(it, tablet); "thanks" },
            )
        }
        val sent = TransferSession.send(client, "Phone", sender, onCode = { _, code -> senderCode = code }, build = { pkg() })
        val received = receiving.await()
        assertTrue(sent is TransferSession.SendResult.Sent)
        assertEquals("thanks", (sent as TransferSession.SendResult.Sent).note)
        assertTrue(received is TransferSession.ReceiveResult.Received)
        assertEquals(senderCode, receiverCode)
        // Pins in order, theme, and the grid left alone.
        assertEquals("""[{"id":"VL2"},{"id":"VL1"}]""", tablet.get(SyncPolicy.SETTINGS_FILE, "custom_speed_dial_pins"))
        assertEquals("DARK", tablet.get(SyncPolicy.SETTINGS_FILE, "theme_mode"))
        assertEquals(3, tablet.get(SyncPolicy.SETTINGS_FILE, "custom_speed_dial_rows"))
        // Listening: its own 7 s + the phone's 4 s + the old phone's 1 s; its own copy from the phone ignored.
        assertEquals(12_000L, tablet.totalMs())
        assertEquals(7_000L, tablet.own["2026-11"]!!.totalMs)
    }

    @Test
    fun sendingTheSameSetupTwiceCountsNothingTwice() = loopback { server, client ->
        val tablet = FakeDevice(receiver, "Tablet") { 1L }
        runBlocking {
            applyTransfer(TransferPackage.decode(TransferPackage.encode(pkg())), tablet)
            applyTransfer(TransferPackage.decode(TransferPackage.encode(pkg())), tablet)
        }
        assertEquals(5_000L, tablet.totalMs())
        Unit
    }

    @Test
    fun declineAppliesNothing() = loopback { server, client ->
        val tablet = FakeDevice(receiver, "Tablet") { 1L }
        var built = false
        val receiving = async(kotlinx.coroutines.Dispatchers.IO) {
            TransferSession.receive(server.accept(), "Tablet", receiver, ask = { _, _ -> false }, apply = { applyTransfer(it, tablet); null })
        }
        val result = TransferSession.send(client, "Phone", sender, onCode = { _, _ -> }, build = { built = true; pkg() })
        assertTrue(result is TransferSession.SendResult.Declined)
        assertTrue(receiving.await() is TransferSession.ReceiveResult.Declined)
        assertTrue(!built)
        assertNull(tablet.get(SyncPolicy.SETTINGS_FILE, "theme_mode"))
    }

    @Test
    fun noAnswerInTimeEndsBothSides() = loopback { server, client ->
        val receiving = async(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                TransferSession.receive(server.accept(), "Tablet", receiver, ask = { _, _ -> null }, apply = { null })
            }
        }
        val result = TransferSession.send(client, "Phone", sender, onCode = { _, _ -> }, build = { pkg() }, answerTimeoutMs = 2_000)
        assertTrue(result is TransferSession.SendResult.Declined)
        assertEquals("timeout", (result as TransferSession.SendResult.Declined).reason)
        assertTrue(receiving.await().isFailure)
    }

    @Test
    fun aReceiverThatNeverAnswersTimesTheSenderOut() = loopback { server, client ->
        val receiving = async(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                TransferSession.receive(server.accept(), "Tablet", receiver, ask = { _, _ ->
                    delay(20_000)
                    true
                }, apply = { null })
            }
        }
        try {
            TransferSession.send(client, "Phone", sender, onCode = { _, _ -> }, build = { pkg() }, answerTimeoutMs = 500)
            fail("no timeout")
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("time"))
        }
        receiving.cancel()
    }

    @Test
    fun aPackageWithBadDataIsRefusedWhole() {
        val bad = pkg().copy(listening = listOf(DeviceSlice("../../etc", "x", emptyList())))
        try {
            TransferPackage.decode(TransferPackage.encode(bad))
            fail()
        } catch (e: TransferException) {
            assertTrue(e.message!!.contains("listening"))
        }
    }
}
