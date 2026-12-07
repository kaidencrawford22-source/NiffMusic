package com.music.bitchord.data.stats

import com.music.bitchord.data.sync.DeviceIdentity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.time.YearMonth

/**
 * Listening months on disk, one folder per device:
 * `listening/<deviceId>/YYYY-MM.json`.
 *
 * This device writes only inside its own folder. The other folders hold copies
 * of other devices' months and are written only by sync, by a set-up transfer
 * and by an import, and always whole: a month of another device is replaced by
 * a newer copy of the same month, never added to. That is what makes the
 * totals safe to sync: every number on the Replay page is the sum over devices
 * of months that each have exactly one writer.
 *
 * Plain files and no Android, so the rules can be tested on the JVM.
 */
class DeviceSlices(val root: File) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun folder(device: String): File {
        require(DeviceIdentity.isValidId(device)) { "Not a device id" }
        return File(root, device)
    }

    /**
     * Moves the months of the old flat layout (`listening/YYYY-MM.json`, one
     * device's worth) into [ownId]'s folder.
     *
     * Safe to run on every start and safe to be killed half way: each file is
     * one rename, a month already in place is never overwritten, and a file
     * left behind by a killed run is simply moved on the next one.
     */
    fun migrateFlat(ownId: String) {
        val flat = root.listFiles()?.filter { it.isFile } ?: return
        if (flat.isEmpty()) return
        val target = folder(ownId).apply { mkdirs() }
        flat.forEach { file ->
            when {
                file.name.endsWith(".json.tmp") -> file.delete()
                monthOf(file.name) != null -> {
                    val destination = File(target, file.name)
                    if (destination.exists()) {
                        // Only possible if a newer month was already written in
                        // place; the flat copy is the older of the two.
                        file.delete()
                    } else if (!file.renameTo(destination)) {
                        runCatching { file.copyTo(destination, overwrite = false) }
                            .onSuccess { file.delete() }
                    }
                }
            }
        }
    }

    /** Every device with a folder here. */
    fun devices(): List<String> =
        root.listFiles()?.filter { it.isDirectory && DeviceIdentity.isValidId(it.name) }?.map { it.name }.orEmpty()

    /** [device]'s months, oldest first. */
    fun months(device: String): List<YearMonth> {
        if (!DeviceIdentity.isValidId(device)) return emptyList()
        return File(root, device).listFiles()?.mapNotNull { monthOf(it.name) }?.sorted().orEmpty()
    }

    /** Every month any device has, oldest first. */
    fun allMonths(): List<YearMonth> = devices().flatMap { months(it) }.distinct().sorted()

    fun read(device: String, month: String): StoredBucket? {
        if (!DeviceIdentity.isValidId(device)) return null
        val file = File(File(root, device), "$month.json")
        if (!file.exists()) return null
        return runCatching { json.decodeFromString(StoredBucket.serializer(), file.readText()) }.getOrNull()
    }

    /** Every device's copy of [month]. */
    fun readAll(month: String): List<StoredBucket> = devices().mapNotNull { read(it, month) }

    /** When [device]'s copy of [month] last changed, or null when there is none. */
    fun stampOf(device: String, month: String): Long? = read(device, month)?.updatedAt

    /** Writes [bucket] as [device]'s copy of its month, aside and renamed. */
    fun write(device: String, bucket: StoredBucket) {
        val key = YearMonth.parse(bucket.month).toString()
        val dir = folder(device).apply { mkdirs() }
        val file = File(dir, "$key.json")
        val temporary = File(dir, "$key.json.tmp")
        temporary.writeText(json.encodeToString(StoredBucket.serializer(), bucket))
        if (!temporary.renameTo(file)) {
            if (!(file.delete() && temporary.renameTo(file))) {
                temporary.delete()
                error("Could not write $key")
            }
        }
    }

    /** Replaces everything held for [device] with [buckets]. */
    fun replace(device: String, buckets: List<StoredBucket>) {
        val dir = folder(device)
        dir.listFiles()?.forEach { it.delete() }
        dir.mkdirs()
        buckets.forEach { bucket ->
            if (runCatching { YearMonth.parse(bucket.month) }.isSuccess) write(device, bucket)
        }
    }

    /**
     * Stores [bucket] as [device]'s month unless a copy at least as new is
     * already here. Returns whether it was stored.
     */
    fun storeIfNewer(device: String, bucket: StoredBucket): Boolean {
        if (runCatching { YearMonth.parse(bucket.month) }.isFailure) return false
        val have = stampOf(device, bucket.month)
        if (have != null && have >= bucket.updatedAt) return false
        write(device, bucket)
        return true
    }

    /** Keeps [device]'s newest [keep] months. */
    fun prune(device: String, keep: Int) {
        val existing = months(device)
        if (existing.size <= keep) return
        existing.take(existing.size - keep).forEach { File(folder(device), "$it.json").delete() }
    }

    /** Forgets [device] and its months. */
    fun forget(device: String) {
        folder(device).deleteRecursively()
        writeIndex(readIndex() - device)
    }

    // ── Index of known devices ─────────────────────────────────────────────

    fun readIndex(): Map<String, KnownDevice> {
        val file = File(root, INDEX)
        if (!file.exists()) return emptyMap()
        return runCatching { json.decodeFromString(DeviceIndex.serializer(), file.readText()).devices }
            .getOrDefault(emptyMap())
    }

    fun writeIndex(devices: Map<String, KnownDevice>) {
        root.mkdirs()
        val file = File(root, INDEX)
        val temporary = File(root, "$INDEX.tmp")
        temporary.writeText(json.encodeToString(DeviceIndex.serializer(), DeviceIndex(devices)))
        if (!temporary.renameTo(file)) {
            file.delete()
            temporary.renameTo(file)
        }
    }

    /** Records that [device] is called [name] and its data came from [source]. */
    fun note(device: String, name: String?, source: String, changedAt: Long) {
        if (!DeviceIdentity.isValidId(device)) return
        val index = readIndex()
        val old = index[device]
        val updated = KnownDevice(
            name = name?.takeIf { it.isNotBlank() } ?: old?.name.orEmpty(),
            lastChanged = maxOf(old?.lastChanged ?: 0L, changedAt),
            source = source,
        )
        if (updated != old) writeIndex(index + (device to updated))
    }

    /** Milliseconds and plays held for [device], over every month. */
    fun totalsOf(device: String): Pair<Long, Int> {
        var ms = 0L
        var plays = 0
        months(device).forEach { month ->
            read(device, month.toString())?.let {
                ms += it.effectiveMs()
                plays += it.effectivePlays()
            }
        }
        return ms to plays
    }

    companion object {
        const val INDEX = "devices.json"

        /** The month a file named [name] holds, or null when it is not a month. */
        fun monthOf(name: String): YearMonth? =
            name.removeSuffix(".json").takeIf { it != name }?.let { runCatching { YearMonth.parse(it) }.getOrNull() }
    }
}

/** What is known about a device whose listening is held here. */
@Serializable
data class KnownDevice(
    val name: String = "",
    /** When its data here last changed. */
    val lastChanged: Long = 0L,
    /** Where it came from: [SOURCE_SELF], [SOURCE_SYNC], [SOURCE_TRANSFER] or [SOURCE_IMPORT]. */
    val source: String = SOURCE_SYNC,
) {
    companion object {
        const val SOURCE_SELF = "self"
        const val SOURCE_SYNC = "sync"
        const val SOURCE_TRANSFER = "transfer"
        const val SOURCE_IMPORT = "import"
    }
}

@Serializable
private data class DeviceIndex(val devices: Map<String, KnownDevice> = emptyMap())

/** One device's listening, as a backup or a transfer carries it. */
@Serializable
data class DeviceSlice(
    val id: String,
    val name: String = "",
    val buckets: List<StoredBucket> = emptyList(),
)

/**
 * A month's listening time: its running total, or for a file written before
 * there was one, the sum of its tracks. The total is never lowered by the
 * per-month trim, so it is the larger of the two whenever both are there.
 */
fun StoredBucket.effectiveMs(): Long = maxOf(totalMs, tracks.sumOf { it.ms })

/** As [effectiveMs], for plays. */
fun StoredBucket.effectivePlays(): Int = maxOf(totalPlays, tracks.sumOf { it.plays })
