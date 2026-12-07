package com.music.bitchord.data.sync

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.music.bitchord.BuildConfig
import com.music.bitchord.data.stats.AutoBackup
import com.music.bitchord.data.stats.Backup
import com.music.bitchord.data.stats.ListeningStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Where Cloud Sync and the automatic backups go. */
enum class SyncProvider(val key: String, val remote: Boolean) {
    OFF("off", false),
    GOOGLE_DRIVE("google_drive", true),
    WEBDAV("webdav", true),
    FOLDER("folder", false),
    ;

    companion object {
        fun of(key: String?): SyncProvider? = entries.firstOrNull { it.key == key }
    }
}

/** What the Cloud Sync page shows about the last or running sync. */
sealed interface SyncStatus {
    data object Idle : SyncStatus
    data class Running(val step: SyncStep, val fraction: Float) : SyncStatus
    data class Done(val at: Long, val result: SyncResult?) : SyncStatus
    data class Failed(val at: Long, val message: String, val kind: RemoteStoreException.Kind) : SyncStatus
}

/**
 * Cloud Sync: the chosen provider, the switches, and running syncs and
 * backups against it. One sync or backup at a time; every failure ends in a
 * visible [SyncStatus.Failed] on the settings page, never a crash and never a
 * retry loop.
 *
 * Its own preference file (`dial_sync`) and an encrypted one for passwords
 * ([SyncSecrets]); neither is exported, and both are left out of Android's
 * backup.
 */
object CloudSync {

    private var prefs: SharedPreferences? = null
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var running: Job? = null

    private val _provider = MutableStateFlow(SyncProvider.OFF)
    val provider: StateFlow<SyncProvider> = _provider.asStateFlow()

    /** Who or where: the Google account's address, the WebDAV server's host, the folder's name. */
    private val _account = MutableStateFlow("")
    val account: StateFlow<String> = _account.asStateFlow()

    private val _options = MutableStateFlow(SyncOptions())
    val options: StateFlow<SyncOptions> = _options.asStateFlow()

    private val _wifiOnly = MutableStateFlow(false)
    val wifiOnly: StateFlow<Boolean> = _wifiOnly.asStateFlow()

    private val _status = MutableStateFlow<SyncStatus>(SyncStatus.Idle)
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    private val _lastSyncAt = MutableStateFlow(0L)
    val lastSyncAt: StateFlow<Long> = _lastSyncAt.asStateFlow()

    /** Set when the provider wants the user to sign in again; automatic syncs wait for it. */
    private val _needsSignIn = MutableStateFlow(false)
    val needsSignIn: StateFlow<Boolean> = _needsSignIn.asStateFlow()

    /** Bumped when this device's listening or device list may have changed by a sync. */
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** Something outside a sync (a set-up transfer) changed listening or devices: pages showing them read again. */
    internal fun touched() {
        _revision.value++
    }

    @Volatile
    private var localChanged = false

    val ready: Boolean get() = prefs != null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        DeviceIdentity.init(app)
        SettingsJournal.init(app)
        SettingsJournal.onLocalChange = { localChanged = true }
        migrateFolder(p)
        switchOnWhatToSync(p)
        _provider.value = SyncProvider.of(p.getString(KEY_PROVIDER, null)) ?: SyncProvider.OFF
        _account.value = p.getString(KEY_ACCOUNT, "").orEmpty()
        // Song fixes, pins and playlists go with the Settings switch: one
        // switch for both, so the second follows the first.
        val settingsOn = p.getBoolean(KEY_SYNC_SETTINGS, true)
        _options.value = SyncOptions(
            settings = settingsOn,
            stats = p.getBoolean(KEY_SYNC_STATS, true),
            songData = settingsOn,
        )
        _wifiOnly.value = p.getBoolean(KEY_WIFI_ONLY, true)
        _lastSyncAt.value = p.getLong(KEY_LAST_SYNC, 0L)
        _needsSignIn.value = p.getBoolean(KEY_NEEDS_SIGN_IN, false)
        val error = p.getString(KEY_LAST_ERROR, null)
        _status.value = when {
            error != null -> SyncStatus.Failed(
                p.getLong(KEY_LAST_ERROR_AT, 0L),
                error,
                runCatching { RemoteStoreException.Kind.valueOf(p.getString(KEY_LAST_ERROR_KIND, "")!!) }
                    .getOrDefault(RemoteStoreException.Kind.OTHER),
            )
            _lastSyncAt.value > 0 -> SyncStatus.Done(_lastSyncAt.value, null)
            else -> SyncStatus.Idle
        }
        // A few seconds after launch, and when the app goes to the background.
        scope.launch {
            delay(START_DELAY_MS)
            autoSync(onlyIfChanged = false)
        }
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                override fun onStop(owner: LifecycleOwner) {
                    scope.launch { autoSync(onlyIfChanged = true) }
                }
            })
        }
    }

    /**
     * Users who had picked a folder for automatic backups before Cloud Sync
     * existed keep it: their provider becomes "Folder on this device" with that
     * folder. Their sync switches start off, so the folder keeps holding only
     * backups until they set sync up themselves.
     */
    private fun migrateFolder(p: SharedPreferences) {
        if (p.contains(KEY_PROVIDER)) return
        val folder = AutoBackup.folder.value
        val edit = p.edit()
        if (folder.isNotEmpty()) {
            // What to Sync stays on, as everywhere (see [switchOnWhatToSync]).
            edit.putString(KEY_PROVIDER, SyncProvider.FOLDER.key)
                .putString(KEY_ACCOUNT, folderLabel(folder))
        } else {
            edit.putString(KEY_PROVIDER, SyncProvider.OFF.key)
        }
        edit.apply()
    }

    /**
     * What to Sync is all on by default: Settings (with song fixes, pins and
     * playlists), Listening Stats and Sync on Wi-Fi Only. Once, for installs
     * that the backup folder's move left with them off; after that they are
     * the listener's.
     */
    private fun switchOnWhatToSync(p: SharedPreferences) {
        if (p.getBoolean(KEY_WHAT_TO_SYNC_ON, false)) return
        p.edit()
            .putBoolean(KEY_SYNC_SETTINGS, true)
            .putBoolean(KEY_SYNC_STATS, true)
            .putBoolean(KEY_SYNC_SONG_DATA, true)
            .putBoolean(KEY_WIFI_ONLY, true)
            .putBoolean(KEY_WHAT_TO_SYNC_ON, true)
            .apply()
    }

    fun folderLabel(uri: String): String =
        android.net.Uri.decode(uri).substringAfterLast(':').substringAfterLast('/').ifBlank { "Folder" }

    // ── Choices ─────────────────────────────────────────────────────────────

    /**
     * Makes [value] the provider. Nothing about the old provider's data is
     * asked or touched: it stays where it was. Choosing [SyncProvider.OFF] is
     * how sync is switched off.
     */
    fun setProvider(value: SyncProvider, account: String = "") {
        val p = prefs ?: return
        running?.cancel()
        _provider.value = value
        _account.value = account
        _needsSignIn.value = false
        _status.value = SyncStatus.Idle
        val edit = p.edit()
            .putString(KEY_PROVIDER, value.key)
            .putString(KEY_ACCOUNT, account)
            .putBoolean(KEY_NEEDS_SIGN_IN, false)
            .remove(KEY_LAST_ERROR)
            .remove(KEY_LAST_ERROR_AT)
            .remove(KEY_LAST_ERROR_KIND)
        if (value != SyncProvider.OFF && !_options.value.any) {
            // Set up on purpose: start with everything on.
            _options.value = SyncOptions()
            edit.putBoolean(KEY_SYNC_SETTINGS, true).putBoolean(KEY_SYNC_STATS, true).putBoolean(KEY_SYNC_SONG_DATA, true)
        }
        edit.apply()
        AutoBackup.reschedule(app)
    }

    fun setOptions(value: SyncOptions) {
        _options.value = value
        prefs?.edit()
            ?.putBoolean(KEY_SYNC_SETTINGS, value.settings)
            ?.putBoolean(KEY_SYNC_STATS, value.stats)
            ?.putBoolean(KEY_SYNC_SONG_DATA, value.songData)
            ?.apply()
        AutoBackup.reschedule(app)
    }

    fun setWifiOnly(value: Boolean) {
        _wifiOnly.value = value
        prefs?.edit()?.putBoolean(KEY_WIFI_ONLY, value)?.apply()
        AutoBackup.reschedule(app)
    }

    /** Whether the periodic check has a sync to run. */
    val autoSyncActive: Boolean
        get() = _provider.value != SyncProvider.OFF && _options.value.any

    /** Whether the first sync with the current provider has been done on this device. */
    val firstSyncDone: Boolean
        get() = prefs?.getBoolean(firstSyncKey(), false) == true

    private fun firstSyncKey() = KEY_FIRST_SYNC + _provider.value.key + "|" + _account.value

    // ── Running ─────────────────────────────────────────────────────────────

    /** The store for the current provider, or null when it is off or not set up. */
    fun storeFor(context: Context): RemoteStore? = when (_provider.value) {
        SyncProvider.OFF -> null
        SyncProvider.FOLDER -> AutoBackup.folder.value.takeIf { it.isNotEmpty() }
            ?.let { FolderRemoteStore(context, android.net.Uri.parse(it)) }
        SyncProvider.WEBDAV -> SyncSecrets.webDav(context)?.let {
            WebDavRemoteStore(it.address, it.user, it.password, com.music.bitchord.data.Http.client)
        }
        SyncProvider.GOOGLE_DRIVE -> GoogleDriveRemoteStore(
            GoogleDriveAuth.Tokens(context.applicationContext),
            com.music.bitchord.data.Http.client,
        )
    }

    /**
     * Finishes the Google Drive set-up with the [token] the sign-in gave: reads
     * the account's address where the scope allows it (else just "Google
     * Drive"), checks the folder can be listed, and makes Drive the provider.
     */
    suspend fun connectGoogleDrive(token: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            GoogleDriveAuth.log("checking Dial's Drive folder with the new access")
            if (token == GoogleDriveAuth.FAKE_TOKEN && GoogleDriveAuth.debugFake != null) {
                // The debug stand-in: Drive's answer without Drive, and the provider left as it was.
                delay(900)
                GoogleDriveAuth.fakeDriveFailure()?.let { throw it }
                GoogleDriveAuth.log("debug fake: connected (provider not changed)")
                return@runCatching ""
            }
            val fixed = object : DriveTokenSource {
                override suspend fun token() = token
            }
            val store = GoogleDriveRemoteStore(fixed, com.music.bitchord.data.Http.client)
            store.list()
            val account = store.about()?.user?.let { it.emailAddress ?: it.displayName }.orEmpty()
            setProvider(SyncProvider.GOOGLE_DRIVE, account)
            GoogleDriveAuth.log("state: connected to Google Drive")
            account
        }.onFailure { e ->
            if (e is RemoteStoreException) GoogleDriveAuth.logFailure(e) else GoogleDriveAuth.log("connect failed: ${e.javaClass.simpleName}")
        }
    }

    /** Deletes every file Dial keeps in Google Drive (after the user confirmed). */
    suspend fun deleteDriveData(): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            GoogleDriveRemoteStore(GoogleDriveAuth.Tokens(app), com.music.bitchord.data.Http.client).deleteEverything()
        }
    }

    /**
     * Tests [address] with [user] and [password], makes the `Dial` folder, and
     * on success keeps them (encrypted) and makes WebDAV the provider.
     */
    suspend fun connectWebDav(address: String, user: String, password: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val store = WebDavRemoteStore(address, user, password, com.music.bitchord.data.Http.client)
                store.connect()
                SyncSecrets.setWebDav(app, SyncSecrets.WebDav(store.base.toString(), user, password))
                setProvider(SyncProvider.WEBDAV, "${user.ifBlank { "" }}${if (user.isNotBlank()) "@" else ""}${store.base.host}")
            }
        }

    /** The WebDAV server and user, without the password, to fill the form again. */
    fun webDavServer(): Pair<String, String>? = SyncSecrets.webDav(app)?.let { it.address to it.user }

    /** Makes the folder the user picked the provider. */
    fun connectFolder(context: Context, tree: android.net.Uri) {
        AutoBackup.setFolder(context, tree)
        setProvider(SyncProvider.FOLDER, folderLabel(tree.toString()))
    }

    /** The other devices in the store, for the first sync's question. */
    suspend fun inspect(): Result<List<DeviceManifest>> = withContext(Dispatchers.IO) {
        runCatching {
            val store = storeFor(app) ?: error("Choose a sync provider first")
            SyncEngine(store, AndroidSyncLocal(app)).others()
        }.onFailure { fail(it) }
    }

    /** Starts a sync now; [firstSync] answers the first sync's question. Cancel with [cancel]. */
    fun start(firstSync: FirstSync? = null): Job {
        running?.takeIf { it.isActive }?.let { return it }
        // At once, so a window waiting on the status never reads the last sync's result as this one's.
        _status.value = SyncStatus.Running(SyncStep.LISTING, 0f)
        return scope.launch { runSync(firstSync) }.also { running = it }
    }

    /** As [start], waiting for the result. */
    suspend fun syncNow(firstSync: FirstSync? = null): Result<SyncResult> = runSync(firstSync)

    fun cancel() {
        running?.cancel()
    }

    private suspend fun runSync(firstSync: FirstSync?): Result<SyncResult> = mutex.withLock {
        val store = storeFor(app) ?: return@withLock Result.failure<SyncResult>(
            RemoteStoreException(RemoteStoreException.Kind.NOT_FOUND, "Choose a sync provider first"),
        ).also { result -> result.exceptionOrNull()?.let(::fail) }
        _status.value = SyncStatus.Running(SyncStep.LISTING, 0f)
        val result = try {
            val engine = SyncEngine(store, AndroidSyncLocal(app)) { step, fraction ->
                _status.value = SyncStatus.Running(step, fraction)
            }
            Result.success(engine.sync(_options.value, firstSync))
        } catch (e: CancellationException) {
            _status.value = previousStatus()
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        result.onSuccess { done ->
            val now = System.currentTimeMillis()
            localChanged = false
            _lastSyncAt.value = now
            _needsSignIn.value = false
            _status.value = SyncStatus.Done(now, done)
            _revision.value++
            prefs?.edit()
                ?.putLong(KEY_LAST_SYNC, now)
                ?.putBoolean(firstSyncKey(), true)
                ?.putBoolean(KEY_NEEDS_SIGN_IN, false)
                ?.putInt(KEY_STATS_HASH, ListeningStats.ownStamps().hashCode())
                ?.remove(KEY_LAST_ERROR)?.remove(KEY_LAST_ERROR_AT)?.remove(KEY_LAST_ERROR_KIND)
                ?.apply()
        }.onFailure { fail(it) }
        result
    }

    private fun previousStatus(): SyncStatus =
        if (_lastSyncAt.value > 0) SyncStatus.Done(_lastSyncAt.value, null) else SyncStatus.Idle

    private fun fail(error: Throwable) {
        if (error is CancellationException) return
        val kind = (error as? RemoteStoreException)?.kind ?: when (error) {
            is java.net.UnknownHostException, is java.net.SocketTimeoutException, is java.net.ConnectException ->
                RemoteStoreException.Kind.NETWORK
            is javax.net.ssl.SSLException -> RemoteStoreException.Kind.CERTIFICATE
            else -> RemoteStoreException.Kind.OTHER
        }
        val message = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        val now = System.currentTimeMillis()
        _status.value = SyncStatus.Failed(now, message, kind)
        // Only access that was given and is gone asks for a new sign-in; a Drive API that is off does not.
        if (kind == RemoteStoreException.Kind.NEEDS_SIGN_IN || kind == RemoteStoreException.Kind.SCOPE_NOT_GRANTED) {
            _needsSignIn.value = true
        }
        prefs?.edit()
            ?.putString(KEY_LAST_ERROR, message)
            ?.putLong(KEY_LAST_ERROR_AT, now)
            ?.putString(KEY_LAST_ERROR_KIND, kind.name)
            ?.putBoolean(KEY_NEEDS_SIGN_IN, _needsSignIn.value)
            ?.apply()
    }

    /**
     * The automatic sync: at start and when the app goes to the background, and
     * from the periodic check. Not more than once per 15 minutes, never before
     * the first sync was done by hand, never while the provider wants a new
     * sign-in, and on Wi-Fi only when asked.
     */
    suspend fun autoSync(onlyIfChanged: Boolean) {
        if (prefs == null || !autoSyncActive || _needsSignIn.value || !firstSyncDone) return
        if (mutex.isLocked) return
        val now = System.currentTimeMillis()
        if (now - _lastSyncAt.value < MIN_AUTO_INTERVAL_MS) return
        if (_wifiOnly.value && isMetered()) return
        if (onlyIfChanged && !localChanged &&
            ListeningStats.ownStamps().hashCode() == prefs?.getInt(KEY_STATS_HASH, 0)
        ) {
            return
        }
        runSync(null)
    }

    private fun isMetered(): Boolean {
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return true
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    // ── Backups ─────────────────────────────────────────────────────────────

    /** Writes a backup to the provider and prunes this device's old ones; returns its name. */
    suspend fun backUp(keep: Int): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val store = storeFor(app) ?: error("Choose a sync provider first")
            val (text, _) = Backup.encode(app)
            val name = SyncBackups.name(Instant.now(), DeviceIdentity.id.value)
            store.write(name, SyncBackups.pack(text))
            runCatching {
                SyncBackups.toPrune(
                    store.list(),
                    DeviceIdentity.shortId(),
                    keep,
                    oldNamesAreOwn = _provider.value == SyncProvider.FOLDER,
                ).forEach { store.delete(it) }
            }
            name
        }.onFailure { if (it is RemoteStoreException) fail(it) }
    }

    /** A backup in the provider, with the name of the device that made it where known. */
    data class BackupRow(val entry: SyncBackups.Entry, val deviceName: String?, val isThisDevice: Boolean)

    suspend fun listBackups(): Result<List<BackupRow>> = withContext(Dispatchers.IO) {
        runCatching {
            val store = storeFor(app) ?: error("Choose a sync provider first")
            val known = ListeningStats.knownDevices().associateBy { DeviceIdentity.shortId(it.id) }
            val own = DeviceIdentity.shortId()
            SyncBackups.entries(store.list()).map { entry ->
                val device = entry.device?.let { known[it] }
                BackupRow(entry, device?.name, entry.device == own || (entry.device == null && _provider.value == SyncProvider.FOLDER))
            }
        }
    }

    /** Restores the backup called [name] through the same path as Import data. */
    suspend fun restore(name: String): Result<Backup.Summary> = withContext(Dispatchers.IO) {
        runCatching {
            val store = storeFor(app) ?: error("Choose a sync provider first")
            val text = SyncBackups.unpack(store.read(name))
            Backup.importText(app, text).also { _revision.value++ }
        }
    }

    const val PREFS = "dial_sync"
    private const val KEY_PROVIDER = "provider"
    private const val KEY_ACCOUNT = "account"
    private const val KEY_SYNC_SETTINGS = "sync_settings"
    private const val KEY_SYNC_STATS = "sync_stats"
    private const val KEY_SYNC_SONG_DATA = "sync_song_data"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_WHAT_TO_SYNC_ON = "what_to_sync_on_v2"
    private const val KEY_LAST_SYNC = "last_sync_at"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_LAST_ERROR_AT = "last_error_at"
    private const val KEY_LAST_ERROR_KIND = "last_error_kind"
    private const val KEY_NEEDS_SIGN_IN = "needs_sign_in"
    private const val KEY_FIRST_SYNC = "first_sync_done|"
    private const val KEY_STATS_HASH = "stats_hash"
    private const val START_DELAY_MS = 8_000L
    private val MIN_AUTO_INTERVAL_MS = TimeUnit.MINUTES.toMillis(15)

    internal val appVersion: String get() = BuildConfig.VERSION_NAME
}
