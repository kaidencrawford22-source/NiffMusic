package com.music.bitchord.data.sync

import com.music.bitchord.data.stats.Backup
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Automatic and manual backups in the sync provider:
 * `backup-<yyyy-MM-dd-HHmm>-<first 8 of the device id>.json.gz`, each a whole
 * [Backup] file (the same content as Export data).
 *
 * Each device prunes only its own backups, so one device's "keep 5" never
 * deletes another device's. In a folder, the older names
 * (`Dial-auto-backup-*.json`, `bitchord-auto-backup-*.json`) count as this
 * device's and are the first to go.
 */
object SyncBackups {

    /** One backup in the store. */
    data class Entry(
        val name: String,
        /** yyyy-MM-dd-HHmm, so entries sort by it. */
        val stamp: String,
        /** First 8 characters of the writer's id; null for the older names. */
        val device: String?,
        val size: Long,
        val modifiedAt: Long,
    ) {
        /** When it was made, as the name says it, or the file's own time. */
        val madeAt: Long
            get() = runCatching {
                java.time.LocalDateTime.parse(stamp, FORMAT).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }.getOrDefault(modifiedAt)
    }

    private val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmm")

    fun name(now: Instant, deviceId: String): String =
        "${SyncFiles.BACKUP_PREFIX}${FORMAT.format(now.atZone(ZoneId.systemDefault()))}-${DeviceIdentity.shortId(deviceId)}${SyncFiles.GZ_JSON}"

    private val NEW_NAME = Regex("""backup-(\d{4}-\d{2}-\d{2}-\d{4})-([A-Za-z0-9]{1,16})\.json\.gz""")

    /** The backup [file] is, or null when it is not one. */
    fun parse(file: RemoteFile): Entry? {
        NEW_NAME.matchEntire(file.name)?.let { match ->
            return Entry(file.name, match.groupValues[1], match.groupValues[2], file.size, file.modifiedAt)
        }
        return Backup.autoStamp(file.name)?.let { Entry(file.name, it, null, file.size, file.modifiedAt) }
    }

    /** Every backup in [files], newest first. */
    fun entries(files: List<RemoteFile>): List<Entry> =
        files.mapNotNull { parse(it) }.sortedWith(compareByDescending<Entry> { it.stamp }.thenByDescending { it.modifiedAt })

    /**
     * The backups of this device to delete so that [keep] are left: its own
     * (by [ownShort]) and, when [oldNamesAreOwn], the older names too.
     */
    fun toPrune(files: List<RemoteFile>, ownShort: String, keep: Int, oldNamesAreOwn: Boolean): List<String> =
        entries(files)
            .filter { it.device == ownShort || (oldNamesAreOwn && it.device == null) }
            .drop(keep.coerceAtLeast(1))
            .map { it.name }

    /** Bytes for the store: the backup's JSON, gzipped. */
    fun pack(json: String): ByteArray = SyncFiles.gzip(json.encodeToByteArray())

    /** A backup's JSON from the store, gzipped or not (the older names are plain). */
    fun unpack(bytes: ByteArray): String =
        (if (SyncFiles.isGzip(bytes)) SyncFiles.gunzip(bytes) else bytes).decodeToString()
}
