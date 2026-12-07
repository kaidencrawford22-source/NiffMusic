package com.music.bitchord.data.sync

import android.content.Context
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.stats.Backup
import com.music.bitchord.data.stats.KnownDevice
import com.music.bitchord.data.stats.ListeningStats
import com.music.bitchord.data.stats.StoredBucket

/**
 * This device's side of a sync, on the app's own stores: [ListeningStats] for
 * listening, [SettingsJournal] for stamps, and the owners of the synced
 * preference files to read them again after a change.
 */
class AndroidSyncLocal(
    private val context: Context,
    private val source: String = KnownDevice.SOURCE_SYNC,
) : SyncLocal {

    override val deviceId: String get() = DeviceIdentity.id.value
    override val deviceName: String get() = DeviceIdentity.name.value
    override val appVersion: String get() = CloudSync.appVersion

    override suspend fun ownMonthStamps(): Map<String, Long> = ListeningStats.ownStamps()

    override suspend fun ownMonth(month: String): StoredBucket? = ListeningStats.ownMonth(month)

    override fun foreignStamp(device: String, month: String): Long? = ListeningStats.stampOf(device, month)

    override suspend fun storeForeign(device: String, name: String, bucket: StoredBucket): Boolean =
        ListeningStats.storeForeign(device, name, bucket, source)

    override fun noteDevice(device: String, name: String, changedAt: Long) =
        ListeningStats.noteDevice(device, name, source, changedAt)

    override fun snapshot(files: Collection<String>): PrefSnapshot =
        files.associateWith { SettingsJournal.snapshot(context, it) }

    override fun apply(changes: PrefSnapshot) {
        var settingsChanged = false
        var songDataChanged = false
        changes.forEach { (file, values) ->
            val changed = SettingsJournal.applyRemote(context, file, values)
            if (changed && file == SyncPolicy.SETTINGS_FILE) settingsChanged = true
            if (changed && file in SyncPolicy.SONG_DATA_FILES) songDataChanged = true
        }
        // Live, no restart: the same owners an import has re-read, for the
        // files that changed. AppSettings.reload re-reads CustomizationSettings
        // and the dials, whose pins then show at once.
        if (settingsChanged) AppSettings.reload()
        if (songDataChanged) Backup.reloadSongDataOwners(context)
    }

    override fun stampAll(files: Collection<String>) = SettingsJournal.stampAll(context, files)

    override fun observeStamp(stamp: Long) = SettingsJournal.observe(stamp)
}
