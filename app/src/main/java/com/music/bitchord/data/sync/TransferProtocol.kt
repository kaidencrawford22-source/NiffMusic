package com.music.bitchord.data.sync

import kotlinx.serialization.Serializable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The link of "Transfer setup to another device": private on the local
 * network because it can carry a WebDAV password.
 *
 * Each side makes a fresh P-256 key pair (the platform's JCA), they swap
 * public keys in a plain hello, and both derive the same two AES-256-GCM keys
 * (one per direction) with HKDF-SHA256. Everything after the hello is sealed.
 * The 4-digit code both screens show is derived from both public keys, so a
 * device in the middle, which would have swapped in its own keys, makes the
 * two screens show different codes.
 *
 * Frames are length-prefixed with hard size limits; a frame that fails to
 * open (tampered, replayed, out of order) ends the link.
 */
class TransferLink private constructor(
    private val input: DataInputStream,
    private val output: DataOutputStream,
    private val sendKey: ByteArray,
    private val receiveKey: ByteArray,
    /** The other side's hello. */
    val peer: Hello,
    /** The code to compare on both screens. */
    val code: String,
) {
    private var sent = 0L
    private var received = 0L

    @Serializable
    data class Hello(
        val protocol: Int = PROTOCOL,
        val name: String,
        val id: String,
        /** X.509-encoded P-256 public key, base64. */
        val key: String,
    )

    /** The sealed messages after the hello. */
    @Serializable
    data class Message(
        val type: String,
        val text: String? = null,
    )

    fun send(type: String, body: ByteArray = ByteArray(0)) {
        val nonce = nonce(sent++)
        val cipher = Cipher.getInstance(AES)
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(sendKey, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(type.encodeToByteArray())
        val sealed = cipher.doFinal(body)
        val typeBytes = type.encodeToByteArray()
        writeFrame(output, ByteBuffer.allocate(1 + typeBytes.size + sealed.size).put(typeBytes.size.toByte()).put(typeBytes).put(sealed).array(), MAX_FRAME)
    }

    /** The next sealed message: its type and body. Throws [TransferException] when it does not open. */
    fun receive(): Pair<String, ByteArray> {
        val frame = readFrame(input, MAX_FRAME)
        if (frame.isEmpty()) throw TransferException("Empty frame")
        val typeLength = frame[0].toInt() and 0xff
        if (typeLength == 0 || 1 + typeLength > frame.size) throw TransferException("Bad frame")
        val type = frame.copyOfRange(1, 1 + typeLength).decodeToString()
        val sealed = frame.copyOfRange(1 + typeLength, frame.size)
        val cipher = Cipher.getInstance(AES)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(receiveKey, "AES"), GCMParameterSpec(128, nonce(received++)))
        cipher.updateAAD(type.encodeToByteArray())
        val body = try {
            cipher.doFinal(sealed)
        } catch (e: Exception) {
            throw TransferException("The data did not arrive intact", e)
        }
        return type to body
    }

    fun sendMessage(message: Message) =
        send(message.type, SyncFiles.json.encodeToString(Message.serializer(), message).encodeToByteArray())

    fun receiveMessage(): Message {
        val (type, body) = receive()
        val message = runCatching { SyncFiles.json.decodeFromString(Message.serializer(), body.decodeToString()) }
            .getOrElse { throw TransferException("Bad message") }
        if (message.type != type) throw TransferException("Bad message")
        return message
    }

    companion object {
        const val PROTOCOL = 1
        const val MAX_HELLO = 4 * 1024
        const val MAX_FRAME = 96 * 1024 * 1024
        private const val AES = "AES/GCM/NoPadding"
        private val INFO = "NiffMusic setup transfer v1".encodeToByteArray()

        const val OFFER = "offer"
        const val ACCEPT = "accept"
        const val DECLINE = "decline"
        const val PACKAGE = "package"
        const val DONE = "done"
        const val FAILED = "failed"

        /**
         * Swaps hellos over [input]/[output] and derives the keys. [initiator]
         * is the side that connected; the two sides must disagree on it.
         */
        fun open(
            input: InputStream,
            output: OutputStream,
            initiator: Boolean,
            name: String,
            id: String,
        ): TransferLink {
            val data = DataInputStream(input)
            val out = DataOutputStream(output)
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val mine = pair.public.encoded
            val hello = Hello(name = name.take(DeviceIdentity.MAX_NAME), id = id, key = base64(mine))
            writeFrame(out, SyncFiles.json.encodeToString(Hello.serializer(), hello).encodeToByteArray(), MAX_HELLO)
            val theirs = runCatching {
                SyncFiles.json.decodeFromString(Hello.serializer(), readFrame(data, MAX_HELLO).decodeToString())
            }.getOrElse { if (it is IOException) throw it else throw TransferException("That is not NiffMusic on the other end") }
            if (theirs.protocol != PROTOCOL) throw TransferException("The other device has a different version of NiffMusic")
            if (!DeviceIdentity.isValidId(theirs.id)) throw TransferException("Bad hello")
            val theirKey = runCatching { unbase64(theirs.key) }.getOrElse { throw TransferException("Bad hello") }
            val theirPublic: PublicKey = runCatching {
                KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(theirKey))
            }.getOrElse { throw TransferException("Bad key") }
            val secret = KeyAgreement.getInstance("ECDH").run {
                init(pair.private)
                doPhase(theirPublic, true)
                generateSecret()
            }
            val (first, second) = if (initiator) mine to theirKey else theirKey to mine
            val salt = MessageDigest.getInstance("SHA-256").digest(first + second)
            val okm = hkdf(secret, salt, INFO, 64)
            val toReceiver = okm.copyOfRange(0, 32)
            val toInitiator = okm.copyOfRange(32, 64)
            return TransferLink(
                input = data,
                output = out,
                sendKey = if (initiator) toReceiver else toInitiator,
                receiveKey = if (initiator) toInitiator else toReceiver,
                peer = theirs,
                code = code(first, second),
            )
        }

        /** Four digits from both public keys, initiator's first. */
        fun code(initiatorKey: ByteArray, receiverKey: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest("NiffMusic code".encodeToByteArray() + initiatorKey + receiverKey)
            val number = ByteBuffer.wrap(digest, 0, 4).int.toLong() and 0xffffffffL
            return "%04d".format(java.util.Locale.ROOT, number % 10_000)
        }

        /** HKDF-SHA256 (RFC 5869). */
        fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(salt, "HmacSHA256"))
            val prk = mac.doFinal(ikm)
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            val out = java.io.ByteArrayOutputStream()
            var block = ByteArray(0)
            var counter = 1
            while (out.size() < length) {
                mac.update(block)
                mac.update(info)
                mac.update(counter.toByte())
                block = mac.doFinal()
                out.write(block)
                counter++
            }
            return out.toByteArray().copyOf(length)
        }

        private fun nonce(counter: Long): ByteArray = ByteBuffer.allocate(12).putInt(0).putLong(counter).array()

        fun writeFrame(out: DataOutputStream, bytes: ByteArray, limit: Int) {
            if (bytes.size > limit) throw TransferException("Too much to send")
            out.writeInt(bytes.size)
            out.write(bytes)
            out.flush()
        }

        fun readFrame(input: DataInputStream, limit: Int): ByteArray {
            val length = input.readInt()
            if (length < 0 || length > limit) throw TransferException("Frame too large")
            val bytes = ByteArray(length)
            input.readFully(bytes)
            return bytes
        }

        private fun base64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)
        private fun unbase64(text: String): ByteArray = java.util.Base64.getDecoder().decode(text)
    }
}

class TransferException(message: String, cause: Throwable? = null) : IOException(message, cause)
