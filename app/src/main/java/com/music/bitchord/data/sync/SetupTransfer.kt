package com.music.bitchord.data.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.music.bitchord.data.CustomCovers
import com.music.bitchord.data.stats.DeviceSlice
import com.music.bitchord.data.stats.KnownDevice
import com.music.bitchord.data.stats.ListeningStats
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "Transfer setup to another device" on the same network.
 *
 * While, and only while, its window is open ([open] .. [close]) this device
 * is visible on the local network as `_niffsetup._tcp` (TXT: its name, short
 * id and protocol version), listens on a free port, and looks for others.
 * Nothing listens when the window is closed. One transfer at a time.
 */
object SetupTransfer {

    /** A Dial nearby with its transfer window open. */
    data class Peer(val name: String, val id: String, val host: String, val port: Int)

    sealed interface State {
        data object Idle : State
        /** This side asked [peer]; both screens show [code]. */
        data class Waiting(val peer: String, val code: String) : State
        /** [peer] wants to send; both screens show [code]; [answer] with Accept or Decline. */
        data class Incoming(val peer: String, val code: String) : State
        data class Working(val peer: String, val sending: Boolean) : State
        data class Sent(val peer: String) : State
        data class Received(val peer: String, val driveNeedsSignIn: Boolean) : State
        data class Declined(val peer: String) : State
        data class Failed(val message: String) : State
    }

    private val _peers = MutableStateFlow<List<Peer>>(emptyList())
    val peers: StateFlow<List<Peer>> = _peers.asStateFlow()

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    /** "192.168.1.20:41234", for typing on the other device when discovery finds nothing. */
    private val _address = MutableStateFlow<String?>(null)
    val address: StateFlow<String?> = _address.asStateFlow()

    private var scope: CoroutineScope? = null
    private var server: ServerSocket? = null
    private var nsd: NsdManager? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var active: Socket? = null
    private var answer: CompletableDeferred<Boolean>? = null
    private val busy = AtomicBoolean(false)
    private var transferJob: Job? = null

    @Synchronized
    fun open(context: Context) {
        if (scope != null) return
        val app = context.applicationContext
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        _state.value = State.Idle
        _peers.value = emptyList()
        DeviceIdentity.init(app)
        val socket = runCatching { ServerSocket(0) }.getOrNull()
        server = socket
        if (socket == null) {
            _state.value = State.Failed("Could not open a port")
            return
        }
        _address.value = localAddress(app)?.let { "$it:${socket.localPort}" }
        s.launch { acceptLoop(app, socket) }
        val manager = app.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        nsd = manager
        register(manager, socket.localPort)
        discover(manager)
    }

    @Synchronized
    fun close() {
        val manager = nsd
        registration?.let { runCatching { manager?.unregisterService(it) } }
        discovery?.let { runCatching { manager?.stopServiceDiscovery(it) } }
        registration = null
        discovery = null
        nsd = null
        answer?.complete(false)
        runCatching { active?.close() }
        runCatching { server?.close() }
        server = null
        active = null
        scope?.cancel()
        scope = null
        busy.set(false)
        _peers.value = emptyList()
        _address.value = null
        _state.value = State.Idle
    }

    /** The user's answer to an [State.Incoming] offer. */
    fun answer(accept: Boolean) {
        answer?.complete(accept)
    }

    /** Back to the list after a result. */
    fun reset() {
        if (!busy.get()) _state.value = State.Idle
    }

    /** Cancels a transfer under way, on both sides (the other side sees the link drop). */
    fun cancel() {
        answer?.complete(false)
        runCatching { active?.close() }
        transferJob?.cancel()
        busy.set(false)
        _state.value = State.Idle
    }

    // ── Sending ─────────────────────────────────────────────────────────────

    fun sendTo(context: Context, peer: Peer) = sendTo(context, peer.host, peer.port, peer.name)

    fun sendTo(context: Context, host: String, port: Int, name: String = host) {
        val s = scope ?: return
        if (!busy.compareAndSet(false, true)) return
        val app = context.applicationContext
        transferJob = s.launch {
            val socket = Socket()
            active = socket
            try {
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                val result = TransferSession.send(
                    socket = socket,
                    name = DeviceIdentity.name.value,
                    id = DeviceIdentity.id.value,
                    onCode = { peer, code -> _state.value = State.Waiting(peer, code) },
                    build = {
                        _state.value = State.Working((_state.value as? State.Waiting)?.peer ?: name, sending = true)
                        buildPackage(app)
                    },
                )
                _state.value = when (result) {
                    is TransferSession.SendResult.Sent -> State.Sent(result.peer)
                    is TransferSession.SendResult.Declined -> if (result.reason == "timeout") {
                        State.Failed(TIMED_OUT)
                    } else {
                        State.Declined(result.peer)
                    }
                }
            } catch (e: Exception) {
                if (_state.value !is State.Idle) _state.value = State.Failed(e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { socket.close() }
                active = null
                busy.set(false)
            }
        }
    }

    private suspend fun buildPackage(context: Context): TransferPackage {
        val own = DeviceSlice(DeviceIdentity.id.value, DeviceIdentity.name.value, ListeningStats.exportAll())
        val provider = CloudSync.provider.value
        return TransferPackage(
            fromId = DeviceIdentity.id.value,
            fromName = DeviceIdentity.name.value,
            appVersion = CloudSync.appVersion,
            prefs = SyncPolicy.FILES.associateWith { SettingsJournal.snapshot(context, it) },
            playlistCovers = runCatching { CustomCovers.exportImages() }.getOrNull(),
            // A folder is a grant on this device and does not travel.
            provider = provider.takeIf { it == SyncProvider.WEBDAV || it == SyncProvider.GOOGLE_DRIVE }?.key,
            providerAccount = CloudSync.account.value,
            webDav = SyncSecrets.webDav(context)?.takeIf { provider == SyncProvider.WEBDAV }
                ?.let { TransferPackage.WebDavSetup(it.address, it.user, it.password) },
            listening = listOf(own) + ListeningStats.exportOthers(),
        )
    }

    // ── Receiving ───────────────────────────────────────────────────────────

    private suspend fun acceptLoop(context: Context, socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: break
            if (!busy.compareAndSet(false, true)) {
                // One transfer at a time.
                runCatching { client.close() }
                continue
            }
            active = client
            try {
                val result = TransferSession.receive(
                    socket = client,
                    name = DeviceIdentity.name.value,
                    id = DeviceIdentity.id.value,
                    ask = { peer, code ->
                        val decision = CompletableDeferred<Boolean>()
                        answer = decision
                        _state.value = State.Incoming(peer, code)
                        withTimeoutOrNull(TransferSession.ANSWER_TIMEOUT_MS.toLong()) { decision.await() }.also {
                            answer = null
                            if (it == true) _state.value = State.Working(peer, sending = false)
                        }
                    },
                    apply = { pkg -> apply(context, pkg) },
                )
                _state.value = when (result) {
                    is TransferSession.ReceiveResult.Received -> State.Received(
                        result.peer,
                        driveNeedsSignIn = CloudSync.provider.value == SyncProvider.GOOGLE_DRIVE,
                    )
                    is TransferSession.ReceiveResult.Declined -> State.Idle
                }
            } catch (e: Exception) {
                _state.value = State.Failed(e.message ?: e.javaClass.simpleName)
            } finally {
                runCatching { client.close() }
                active = null
                busy.set(false)
            }
        }
    }

    /** Applies a checked package as "Use the settings from the cloud" would, then the covers and the provider. */
    private suspend fun apply(context: Context, pkg: TransferPackage): String? {
        applyTransfer(pkg, AndroidSyncLocal(context, KnownDevice.SOURCE_TRANSFER))
        pkg.playlistCovers?.let { runCatching { CustomCovers.restoreImages(context, it) } }
        when (SyncProvider.of(pkg.provider)) {
            SyncProvider.WEBDAV -> pkg.webDav?.let {
                SyncSecrets.setWebDav(context, SyncSecrets.WebDav(it.address, it.user, it.password))
                CloudSync.setProvider(SyncProvider.WEBDAV, pkg.providerAccount)
            }
            // Only the choice: Google wants this device's own sign-in.
            SyncProvider.GOOGLE_DRIVE -> CloudSync.setProvider(SyncProvider.GOOGLE_DRIVE, "")
            else -> Unit
        }
        CloudSync.touched()
        return null
    }

    // ── Discovery ───────────────────────────────────────────────────────────

    private fun register(manager: NsdManager, port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = "NiffMusic-${DeviceIdentity.shortId()}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("name", DeviceIdentity.name.value.take(DeviceIdentity.MAX_NAME))
            setAttribute("id", DeviceIdentity.id.value)
            setAttribute("v", TransferLink.PROTOCOL.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    private val resolving = AtomicBoolean(false)
    private val pending = ArrayDeque<NsdServiceInfo>()

    private fun discover(manager: NsdManager) {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceName == "NiffMusic-${DeviceIdentity.shortId()}") return
                synchronized(pending) { pending.addLast(info) }
                resolveNext(manager)
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                _peers.value = _peers.value.filterNot { it.name == info.serviceName || info.serviceName.endsWith(DeviceIdentity.shortId(it.id)) }
            }
        }
        discovery = listener
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
    }

    /** One resolve at a time: NsdManager refuses a second while one runs. */
    @Suppress("DEPRECATION")
    private fun resolveNext(manager: NsdManager) {
        if (!resolving.compareAndSet(false, true)) return
        val next = synchronized(pending) { pending.removeFirstOrNull() }
        if (next == null) {
            resolving.set(false)
            return
        }
        runCatching {
            manager.resolveService(
                next,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        resolving.set(false)
                        resolveNext(manager)
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val id = info.attributes["id"]?.decodeToString().orEmpty()
                        val name = info.attributes["name"]?.decodeToString()?.takeIf { it.isNotBlank() } ?: info.serviceName
                        val host = info.host?.hostAddress
                        if (host != null && id != DeviceIdentity.id.value && DeviceIdentity.isValidId(id)) {
                            val peer = Peer(name, id, host, info.port)
                            _peers.value = (_peers.value.filterNot { it.id == id } + peer).sortedBy { it.name }
                        }
                        resolving.set(false)
                        resolveNext(manager)
                    }
                },
            )
        }.onFailure {
            resolving.set(false)
        }
    }

    private fun localAddress(context: Context): String? = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        manager.getLinkProperties(manager.activeNetwork)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()

    const val SERVICE_TYPE = "_niffsetup._tcp"
    const val TIMED_OUT = "timeout"
    private const val CONNECT_TIMEOUT_MS = 8_000
}
