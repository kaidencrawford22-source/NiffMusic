package com.music.bitchord.data.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * One transfer over a connected socket, either end. Plain sockets and no
 * Android, so the whole conversation (handshake, offer, answer, package,
 * result) runs in the tests over loopback.
 *
 * The receiver applies nothing before its user accepts, and nothing at all
 * unless the whole package reads and checks; see [TransferPackage.decode].
 */
object TransferSession {

    sealed interface SendResult {
        data class Sent(val peer: String, val note: String?) : SendResult
        data class Declined(val peer: String, val reason: String?) : SendResult
    }

    sealed interface ReceiveResult {
        data class Received(val peer: String, val note: String?) : ReceiveResult
        data class Declined(val peer: String) : ReceiveResult
    }

    /**
     * Sends this device's setup over [socket]. [onCode] shows the code while
     * the other side decides; [build] makes the package once it accepted.
     */
    suspend fun send(
        socket: Socket,
        name: String,
        id: String,
        onCode: (peer: String, code: String) -> Unit,
        build: suspend () -> TransferPackage,
        answerTimeoutMs: Int = ANSWER_TIMEOUT_MS,
    ): SendResult {
        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        val link = io { TransferLink.open(socket.getInputStream(), socket.getOutputStream(), initiator = true, name = name, id = id) }
        io { link.sendMessage(TransferLink.Message(TransferLink.OFFER, name)) }
        onCode(link.peer.name, link.code)
        // The other side has a person to ask; a little longer than they are given.
        socket.soTimeout = answerTimeoutMs + ANSWER_GRACE_MS
        val answer = try {
            io { link.receiveMessage() }
        } catch (e: SocketTimeoutException) {
            throw TransferException("No answer in time", e)
        }
        if (answer.type != TransferLink.ACCEPT) return SendResult.Declined(link.peer.name, answer.text)
        val bytes = TransferPackage.encode(build())
        socket.soTimeout = DATA_TIMEOUT_MS
        io { link.send(TransferLink.PACKAGE, bytes) }
        val done = io { link.receiveMessage() }
        if (done.type != TransferLink.DONE) throw TransferException(done.text ?: "The other device could not apply the setup")
        return SendResult.Sent(link.peer.name, done.text)
    }

    /**
     * Receives over [socket]: [ask] shows the offer with the code and returns
     * the user's answer (null for no answer in time); [apply] applies a
     * checked package and returns a note for the sender.
     */
    suspend fun receive(
        socket: Socket,
        name: String,
        id: String,
        ask: suspend (peer: String, code: String) -> Boolean?,
        apply: suspend (TransferPackage) -> String?,
    ): ReceiveResult {
        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        val link = io { TransferLink.open(socket.getInputStream(), socket.getOutputStream(), initiator = false, name = name, id = id) }
        val offer = io { link.receiveMessage() }
        if (offer.type != TransferLink.OFFER) throw TransferException("Unexpected message")
        val accepted = ask(link.peer.name, link.code)
        if (accepted != true) {
            runCatching {
                io { link.sendMessage(TransferLink.Message(TransferLink.DECLINE, if (accepted == null) "timeout" else null)) }
            }
            if (accepted == null) throw TransferException("No answer in time")
            return ReceiveResult.Declined(link.peer.name)
        }
        io { link.sendMessage(TransferLink.Message(TransferLink.ACCEPT)) }
        socket.soTimeout = DATA_TIMEOUT_MS
        val (type, body) = io { link.receive() }
        if (type != TransferLink.PACKAGE) throw TransferException("Unexpected message")
        val pkg = try {
            TransferPackage.decode(body)
        } catch (e: TransferException) {
            runCatching { io { link.sendMessage(TransferLink.Message(TransferLink.FAILED, e.message)) } }
            throw e
        }
        val note = try {
            apply(pkg)
        } catch (e: Exception) {
            runCatching { io { link.sendMessage(TransferLink.Message(TransferLink.FAILED, e.message)) } }
            throw e
        }
        io { link.sendMessage(TransferLink.Message(TransferLink.DONE, note)) }
        return ReceiveResult.Received(link.peer.name, note)
    }

    private suspend fun <T> io(block: () -> T): T = runInterruptible(Dispatchers.IO) { block() }

    const val ANSWER_TIMEOUT_MS = 60_000
    private const val ANSWER_GRACE_MS = 5_000
    private const val HANDSHAKE_TIMEOUT_MS = 10_000
    private const val DATA_TIMEOUT_MS = 60_000
}
