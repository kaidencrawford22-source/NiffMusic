package com.music.bitchord.data.sync

import com.music.bitchord.data.stats.DeviceSlice
import kotlinx.serialization.Serializable
import java.time.YearMonth

/**
 * What "Transfer setup" sends: the synced settings and song data with their
 * stamps (never device-only keys), the playlist covers, the sync provider's
 * set-up, and every slice of listening the sender holds. Not sign-ins.
 */
@Serializable
data class TransferPackage(
    val format: Int = FORMAT,
    val fromId: String,
    val fromName: String = "",
    val appVersion: String = "",
    val prefs: PrefSnapshot = emptyMap(),
    val playlistCovers: Map<String, String>? = null,
    /** [SyncProvider.key], or null to leave the receiver's provider as it is. */
    val provider: String? = null,
    val providerAccount: String = "",
    val webDav: WebDavSetup? = null,
    /** The sender's own listening first, then the other devices' it holds. */
    val listening: List<DeviceSlice> = emptyList(),
) {
    @Serializable
    data class WebDavSetup(val address: String, val user: String, val password: String)

    companion object {
        const val FORMAT = 1

        fun encode(pkg: TransferPackage): ByteArray =
            SyncFiles.gzip(SyncFiles.json.encodeToString(serializer(), pkg).encodeToByteArray())

        /**
         * Reads and checks a package whole before anything is written (the
         * same rule as an import: never half applied). Throws on anything
         * that is not right.
         */
        fun decode(bytes: ByteArray): TransferPackage {
            val pkg = runCatching {
                SyncFiles.json.decodeFromString(serializer(), SyncFiles.gunzip(bytes, TransferLink.MAX_FRAME * 4).decodeToString())
            }.getOrElse { throw TransferException("The setup did not arrive in one piece") }
            if (pkg.format > FORMAT) throw TransferException("The other device has a newer version of NiffMusic")
            if (!DeviceIdentity.isValidId(pkg.fromId)) throw TransferException("Bad sender")
            pkg.listening.forEach { slice ->
                if (!DeviceIdentity.isValidId(slice.id)) throw TransferException("Bad listening data")
                slice.buckets.forEach { bucket ->
                    if (runCatching { YearMonth.parse(bucket.month) }.isFailure) throw TransferException("Bad listening data")
                }
            }
            if (pkg.prefs.keys.any { it !in SyncPolicy.FILES }) throw TransferException("Bad settings data")
            return pkg
        }
    }
}

/** What applying a package did. */
data class TransferApplied(val settingsChanged: Int, val monthsStored: Int)

/**
 * Applies a checked package to [local] by Cloud Sync's rules, as "Use the
 * settings from the cloud" does: the sender's synced values win, device-only
 * keys are never touched, and listening is stored as each device's own slice
 * (never added to a copy that is here, never this device's own).
 */
suspend fun applyTransfer(pkg: TransferPackage, local: SyncLocal): TransferApplied {
    val files = SyncPolicy.FILES
    val manifest = DeviceManifest(deviceId = pkg.fromId, deviceName = pkg.fromName, prefs = pkg.prefs)
    local.observeStamp(pkg.prefs.values.maxOfOrNull { keys -> keys.values.maxOfOrNull { it.at } ?: 0L } ?: 0L)
    val before = local.snapshot(files)
    val changes = SyncEngine.merge(before, listOf(manifest), files, fromCloud = true)
    if (changes.isNotEmpty()) local.apply(changes)
    var stored = 0
    pkg.listening.forEach { slice ->
        if (slice.id == local.deviceId) return@forEach
        slice.buckets.forEach { bucket -> if (local.storeForeign(slice.id, slice.name, bucket)) stored++ }
        local.noteDevice(slice.id, slice.name, slice.buckets.maxOfOrNull { it.updatedAt } ?: 0L)
    }
    val changed = changes.entries.sumOf { (file, keys) ->
        keys.count { (key, value) -> !SyncEngine.sameValue(before[file]?.get(key)?.value, value.value) }
    }
    return TransferApplied(changed, stored)
}
