package com.music.bitchord.data.sync

import com.music.bitchord.data.stats.Backup
import com.music.bitchord.data.stats.StoredBucket
import com.music.bitchord.data.stats.TrackEntry
import com.music.bitchord.data.stats.effectiveMs

/** A store in memory, the shape every provider has to behave like. */
class FakeRemoteStore : RemoteStore {
    val files = LinkedHashMap<String, ByteArray>()
    var writes = 0
        private set

    override suspend fun list(): List<RemoteFile> = files.map { (name, bytes) -> RemoteFile(name, bytes.size.toLong(), 0L) }

    override suspend fun read(name: String): ByteArray =
        files[name] ?: throw RemoteStoreException(RemoteStoreException.Kind.NOT_FOUND, "$name is missing")

    override suspend fun write(name: String, bytes: ByteArray) {
        writes++
        files[name] = bytes.copyOf()
    }

    override suspend fun delete(name: String) {
        files.remove(name)
    }
}

/**
 * One simulated device: its preference files, its journal of stamps (fed the
 * way the real journal is: every local change stamped, every applied value
 * keeping its remote stamp), and its listening slices.
 */
class FakeDevice(
    override val deviceId: String,
    override val deviceName: String,
    private val now: () -> Long,
) : SyncLocal {
    override val appVersion = "test"

    val prefs = HashMap<String, HashMap<String, Any?>>()
    val stamps = HashMap<String, HashMap<String, Long>>()
    private val clock = StampClock(now)
    val own = HashMap<String, StoredBucket>()
    val foreign = HashMap<String, HashMap<String, StoredBucket>>()
    val names = HashMap<String, String>()
    var applyCalls = 0

    fun set(file: String, key: String, value: Any?) {
        prefs.getOrPut(file) { HashMap() }[key] = value
        if (SyncPolicy.isSynced(file, key)) stamps.getOrPut(file) { HashMap() }[key] = clock.next()
    }

    /** A value that was there before journalling began: no stamp. */
    fun setUnstamped(file: String, key: String, value: Any?) {
        prefs.getOrPut(file) { HashMap() }[key] = value
    }

    fun remove(file: String, key: String) {
        prefs[file]?.remove(key)
        if (SyncPolicy.isSynced(file, key)) stamps.getOrPut(file) { HashMap() }[key] = clock.next()
    }

    fun get(file: String, key: String): Any? = prefs[file]?.get(key)

    fun play(month: String, ms: Long) {
        val old = own[month]
        own[month] = StoredBucket(
            version = 2,
            month = month,
            device = deviceId,
            updatedAt = now(),
            tracks = (old?.tracks.orEmpty()) + TrackEntry(id = "t${old?.tracks?.size ?: 0}", ms = ms, plays = 1),
            totalMs = (old?.totalMs ?: 0L) + ms,
            totalPlays = (old?.totalPlays ?: 0) + 1,
        )
    }

    fun totalMs(): Long = own.values.sumOf { it.effectiveMs() } + foreign.values.sumOf { it.values.sumOf { b -> b.effectiveMs() } }

    override suspend fun ownMonthStamps(): Map<String, Long> = own.mapValues { it.value.updatedAt }
    override suspend fun ownMonth(month: String): StoredBucket? = own[month]
    override fun foreignStamp(device: String, month: String): Long? = foreign[device]?.get(month)?.updatedAt

    override suspend fun storeForeign(device: String, name: String, bucket: StoredBucket): Boolean {
        if (device == deviceId) return false
        val have = foreignStamp(device, bucket.month)
        if (have != null && have >= bucket.updatedAt) return false
        foreign.getOrPut(device) { HashMap() }[bucket.month] = bucket
        return true
    }

    override fun noteDevice(device: String, name: String, changedAt: Long) {
        names[device] = name
    }

    override fun snapshot(files: Collection<String>): PrefSnapshot = files.associateWith { file ->
        val values = prefs[file].orEmpty()
        val s = stamps[file].orEmpty()
        (values.keys + s.keys).filter { SyncPolicy.isSynced(file, it) }.associateWith { key ->
            SyncedValue(values[key]?.let { Backup.PrefValue.of(it) }, s[key] ?: 0L)
        }
    }

    override fun apply(changes: PrefSnapshot) {
        applyCalls++
        changes.forEach { (file, values) ->
            values.forEach { (key, synced) ->
                if (!SyncPolicy.isSynced(file, key)) return@forEach
                val target = prefs.getOrPut(file) { HashMap() }
                if (synced.value == null) target.remove(key) else target[key] = synced.value.decoded()
                stamps.getOrPut(file) { HashMap() }[key] = synced.at
                clock.observe(synced.at)
            }
        }
    }

    override fun stampAll(files: Collection<String>) {
        files.forEach { file ->
            (prefs[file].orEmpty().keys + stamps[file].orEmpty().keys).filter { SyncPolicy.isSynced(file, it) }
                .forEach { stamps.getOrPut(file) { HashMap() }[it] = clock.next() }
        }
    }

    override fun observeStamp(stamp: Long) = clock.observe(stamp)
}
