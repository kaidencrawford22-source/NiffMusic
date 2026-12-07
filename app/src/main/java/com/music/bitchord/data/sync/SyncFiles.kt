package com.music.bitchord.data.sync

import com.music.bitchord.data.stats.Backup
import com.music.bitchord.data.stats.StoredBucket
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * One preference as a device last knew it, and when it was last changed.
 * A null [value] is a removed key (a tombstone). [at] 0 means nobody has
 * changed it since journalling began.
 */
@Serializable
data class SyncedValue(
    val value: Backup.PrefValue? = null,
    val at: Long = 0L,
)

/** Synced preference files by name, each key to its [SyncedValue]. */
typealias PrefSnapshot = Map<String, Map<String, SyncedValue>>

/**
 * `device-<id>.json.gz`: what one device has put in the store. Written last,
 * after its month files, so a reader never sees a month listed that is not
 * there yet.
 */
@Serializable
data class DeviceManifest(
    val format: Int = FORMAT,
    val deviceId: String,
    val deviceName: String = "",
    val appVersion: String = "",
    val updatedAt: Long = 0L,
    /** This device's months in the store, each with when it last changed. */
    val months: Map<String, Long> = emptyMap(),
    /** Its synced settings and song data, by preference file; absent files are not synced by it. */
    val prefs: PrefSnapshot = emptyMap(),
) {
    companion object {
        const val FORMAT = 1
    }
}

/** The store's file names, and reading them back. */
object SyncFiles {

    const val MANIFEST_PREFIX = "device-"
    const val STATS_PREFIX = "stats-"
    const val BACKUP_PREFIX = "backup-"
    const val GZ_JSON = ".json.gz"

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun manifest(device: String) = "$MANIFEST_PREFIX$device$GZ_JSON"

    fun stats(device: String, month: String) = "$STATS_PREFIX$device-$month$GZ_JSON"

    /** The device a manifest file belongs to, or null when [name] is not one. */
    fun manifestDevice(name: String): String? =
        name.takeIf { it.startsWith(MANIFEST_PREFIX) && it.endsWith(GZ_JSON) }
            ?.removePrefix(MANIFEST_PREFIX)?.removeSuffix(GZ_JSON)
            ?.takeIf { DeviceIdentity.isValidId(it) }

    fun gzip(bytes: ByteArray): ByteArray =
        ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

    fun gunzip(bytes: ByteArray, limit: Int = MAX_FILE): ByteArray =
        GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
                require(out.size() <= limit) { "File too large" }
            }
            out.toByteArray()
        }

    /** Whether [bytes] start like a gzip stream. */
    fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

    fun encodeManifest(manifest: DeviceManifest): ByteArray =
        gzip(json.encodeToString(DeviceManifest.serializer(), manifest).encodeToByteArray())

    fun decodeManifest(bytes: ByteArray): DeviceManifest =
        json.decodeFromString(DeviceManifest.serializer(), gunzip(bytes).decodeToString())

    fun encodeBucket(bucket: StoredBucket): ByteArray =
        gzip(json.encodeToString(StoredBucket.serializer(), bucket).encodeToByteArray())

    fun decodeBucket(bytes: ByteArray): StoredBucket =
        json.decodeFromString(StoredBucket.serializer(), gunzip(bytes).decodeToString())

    /** Unpacked size above which a file from the store is refused. */
    const val MAX_FILE = 64 * 1024 * 1024
}
