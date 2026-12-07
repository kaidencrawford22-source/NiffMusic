package com.music.bitchord.data.sync

import com.music.bitchord.data.stats.StoredBucket

/**
 * This device's side of a sync: its listening and its synced preferences.
 * [AndroidSyncLocal] in the app, a fake in the tests.
 */
interface SyncLocal {
    val deviceId: String
    val deviceName: String
    val appVersion: String

    /** This device's own months, each with when it last changed. */
    suspend fun ownMonthStamps(): Map<String, Long>
    suspend fun ownMonth(month: String): StoredBucket?

    /** When the copy of [device]'s [month] held here last changed, or null without one. */
    fun foreignStamp(device: String, month: String): Long?

    /** Stores another device's month if it is newer than the copy here. */
    suspend fun storeForeign(device: String, name: String, bucket: StoredBucket): Boolean

    fun noteDevice(device: String, name: String, changedAt: Long)

    /** The synced keys of [files], with values and stamps, removed keys included. */
    fun snapshot(files: Collection<String>): PrefSnapshot

    /**
     * Writes [changes] with their own stamps (never stamped as a local change)
     * and has every owner of those values read them again, live.
     */
    fun apply(changes: PrefSnapshot)

    /** Stamps every synced key of [files] as changed now: "Keep this device's settings". */
    fun stampAll(files: Collection<String>)

    /** Makes every later local stamp higher than [stamp], so a slow clock can still win. */
    fun observeStamp(stamp: Long)
}

/** The "What to sync" switches. */
data class SyncOptions(
    val settings: Boolean = true,
    val stats: Boolean = true,
    val songData: Boolean = true,
) {
    val files: List<String>
        get() = (if (settings) listOf(SyncPolicy.SETTINGS_FILE) else emptyList()) +
            (if (songData) SyncPolicy.SONG_DATA_FILES else emptyList())

    val any: Boolean get() = settings || stats || songData
}

/** The answer to the first sync's question, when other devices are already in the store. */
enum class FirstSync {
    /** Apply every synced key from the newest values in the store. */
    FROM_CLOUD,

    /** Stamp this device's synced keys now, so they win on the other devices. */
    KEEP_LOCAL,
}

/** What a sync did, for the result line. */
data class SyncResult(
    val otherDevices: List<String>,
    val monthsDownloaded: Int,
    val monthsUploaded: Int,
    val settingsApplied: Int,
    /** Months of listening held here after the sync, over every device. */
    val devicesWithListening: Int,
)

/** Where a running sync is, for its progress line. */
enum class SyncStep { LISTING, READING_DEVICES, SETTINGS, DOWNLOADING, UPLOADING, FINISHING }

/**
 * One sync against one store.
 *
 * Each device writes only `device-<own id>` and `stats-<own id>-*` and reads
 * the rest, so the order devices sync in never matters:
 * - Listening: another device's month is downloaded when the store has a newer
 *   copy than this device; it replaces the copy here and is never added to it.
 *   This device's own months are never written from the store.
 * - Settings and song data: last change wins, per key, by stamp. Equal stamps
 *   keep this device's value. Device-only keys are never applied.
 * Syncing twice in a row changes nothing the second time.
 */
class SyncEngine(
    private val store: RemoteStore,
    private val local: SyncLocal,
    private val progress: (SyncStep, Float) -> Unit = { _, _ -> },
) {

    /** The other devices already in the store; read for the first sync's question. */
    suspend fun others(): List<DeviceManifest> {
        val files = store.list()
        return readOthers(files)
    }

    private suspend fun readOthers(files: List<RemoteFile>): List<DeviceManifest> =
        files.mapNotNull { file -> SyncFiles.manifestDevice(file.name)?.takeIf { it != local.deviceId } }
            .mapNotNull { device ->
                runCatching { SyncFiles.decodeManifest(store.read(SyncFiles.manifest(device))) }
                    .getOrNull()
                    ?.takeIf { it.deviceId == device }
            }

    suspend fun sync(options: SyncOptions, firstSync: FirstSync? = null): SyncResult {
        progress(SyncStep.LISTING, 0f)
        val files = store.list()
        val names = files.mapTo(HashSet()) { it.name }
        progress(SyncStep.READING_DEVICES, 0.1f)
        val others = readOthers(files)
        val own = if (SyncFiles.manifest(local.deviceId) in names) {
            runCatching { SyncFiles.decodeManifest(store.read(SyncFiles.manifest(local.deviceId))) }.getOrNull()
        } else {
            null
        }

        // Settings and song data, last change wins.
        progress(SyncStep.SETTINGS, 0.2f)
        val prefFiles = options.files
        val highest = others.maxOfOrNull { manifest ->
            manifest.prefs.values.maxOfOrNull { keys -> keys.values.maxOfOrNull { it.at } ?: 0L } ?: 0L
        } ?: 0L
        local.observeStamp(highest)
        if (firstSync == FirstSync.KEEP_LOCAL) local.stampAll(prefFiles)
        var applied = 0
        if (prefFiles.isNotEmpty()) {
            val before = local.snapshot(prefFiles)
            val changes = merge(
                local = before,
                remotes = others,
                files = prefFiles,
                fromCloud = firstSync == FirstSync.FROM_CLOUD,
            )
            // Counted by value: a newer stamp on the same value is not a change anyone sees.
            applied = changes.entries.sumOf { (file, keys) ->
                keys.count { (key, value) -> !sameValue(before[file]?.get(key)?.value, value.value) }
            }
            if (changes.isNotEmpty()) local.apply(changes)
        }

        // Other devices' listening.
        var downloaded = 0
        if (options.stats) {
            val wanted = others.flatMap { manifest ->
                manifest.months.filter { (month, stamp) ->
                    val have = local.foreignStamp(manifest.deviceId, month)
                    (have == null || have < stamp) &&
                        SyncFiles.stats(manifest.deviceId, month) in names
                }.map { manifest to it.key }
            }
            wanted.forEachIndexed { index, (manifest, month) ->
                progress(SyncStep.DOWNLOADING, 0.3f + 0.4f * index / wanted.size.coerceAtLeast(1))
                val bucket = runCatching {
                    SyncFiles.decodeBucket(store.read(SyncFiles.stats(manifest.deviceId, month)))
                }.getOrNull()
                if (bucket != null && bucket.month == month &&
                    local.storeForeign(manifest.deviceId, manifest.deviceName, bucket)
                ) {
                    downloaded++
                }
            }
        }
        others.forEach { local.noteDevice(it.deviceId, it.deviceName, it.updatedAt) }

        // This device's own files: months first, the manifest last.
        var uploaded = 0
        val months = if (options.stats) local.ownMonthStamps() else emptyMap()
        val toUpload = months.filter { (month, stamp) ->
            own?.months?.get(month) != stamp || SyncFiles.stats(local.deviceId, month) !in names
        }
        toUpload.keys.forEachIndexed { index, month ->
            progress(SyncStep.UPLOADING, 0.7f + 0.25f * index / toUpload.size.coerceAtLeast(1))
            val bucket = local.ownMonth(month) ?: return@forEachIndexed
            store.write(SyncFiles.stats(local.deviceId, month), SyncFiles.encodeBucket(bucket))
            uploaded++
        }
        progress(SyncStep.FINISHING, 0.95f)
        val manifest = DeviceManifest(
            deviceId = local.deviceId,
            deviceName = local.deviceName,
            appVersion = local.appVersion,
            updatedAt = System.currentTimeMillis(),
            months = months,
            prefs = local.snapshot(prefFiles),
        )
        store.write(SyncFiles.manifest(local.deviceId), SyncFiles.encodeManifest(manifest))
        return SyncResult(
            otherDevices = others.map { it.deviceName.ifBlank { it.deviceId.take(8) } },
            monthsDownloaded = downloaded,
            monthsUploaded = uploaded,
            settingsApplied = applied,
            devicesWithListening = (others.filter { it.months.isNotEmpty() }.size + if (months.isNotEmpty()) 1 else 0),
        )
    }

    companion object {

        /**
         * What has to change here for every key of [files] to hold the newest
         * value any device has. With [fromCloud], the newest value in the store
         * wins over this device's whatever its stamp (the first sync's "Use the
         * settings from the cloud").
         */
        fun merge(
            local: PrefSnapshot,
            remotes: List<DeviceManifest>,
            files: Collection<String>,
            fromCloud: Boolean,
        ): PrefSnapshot {
            val out = LinkedHashMap<String, Map<String, SyncedValue>>()
            files.forEach { file ->
                val mine = local[file].orEmpty()
                val changes = LinkedHashMap<String, SyncedValue>()
                // Newest remote copy of each key: highest stamp, then highest
                // device id, so every device picks the same one.
                val best = HashMap<String, Pair<SyncedValue, String>>()
                remotes.forEach { manifest ->
                    manifest.prefs[file]?.forEach { (key, value) ->
                        if (!SyncPolicy.isSynced(file, key)) return@forEach
                        val current = best[key]
                        if (current == null || value.at > current.first.at ||
                            (value.at == current.first.at && manifest.deviceId > current.second)
                        ) {
                            best[key] = value to manifest.deviceId
                        }
                    }
                }
                best.forEach { (key, pair) ->
                    val remote = pair.first
                    val here = mine[key]
                    val hereAt = here?.at ?: 0L
                    val take = if (fromCloud) {
                        !sameValue(here?.value, remote.value) || hereAt != remote.at
                    } else {
                        remote.at > hereAt && (!sameValue(here?.value, remote.value) || here == null || hereAt != remote.at)
                    }
                    if (take) changes[key] = remote
                }
                if (changes.isNotEmpty()) out[file] = changes
            }
            return out
        }

        /** Whether two stored values are the same value (a set in any order is the same set). */
        fun sameValue(
            a: com.music.bitchord.data.stats.Backup.PrefValue?,
            b: com.music.bitchord.data.stats.Backup.PrefValue?,
        ): Boolean {
            if (a == null || b == null) return a == b
            return a.type == b.type && a.decoded() == b.decoded()
        }
    }
}
