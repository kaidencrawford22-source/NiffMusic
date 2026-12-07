package com.music.bitchord.data.sync

import com.music.bitchord.data.stats.Backup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

class SyncPolicyTest {

    private val root: File by lazy {
        val here = File(".").canonicalFile
        if (File(here, "app/src/main").exists()) here else here.parentFile
    }

    private val sources = listOf(
        "app/src/main/java/com/music/bitchord/data/settings/AppSettings.kt",
        "app/src/main/java/com/music/bitchord/data/settings/CustomizationSettings.kt",
        "shared/src/jvmSharedMain/kotlin/com/music/bitchord/data/settings/DialSettings.kt",
    )

    private val keyConstant = Regex("""const val KEY_[A-Z0-9_]+\s*=\s*"([^"]+)"""")

    /**
     * Every KEY_ constant of the settings owners is placed on purpose: synced
     * or device-only. A new setting fails here until it is put in one list.
     */
    @Test
    fun everySettingsKeyIsClassified() {
        val keys = sources.flatMap { path ->
            val file = File(root, path)
            assertTrue("$path should exist", file.exists())
            keyConstant.findAll(file.readText()).map { it.groupValues[1] }.toList()
        }.toSet()
        assertTrue(keys.size > 150)
        val unclassified = keys - SyncPolicy.SYNCED - SyncPolicy.DEVICE_ONLY
        assertEquals("Classify these keys in SyncPolicy: $unclassified", emptySet<String>(), unclassified)
        val both = SyncPolicy.SYNCED intersect SyncPolicy.DEVICE_ONLY
        assertEquals("Keys in both lists: $both", emptySet<String>(), both)
    }

    @Test
    fun pinsSyncAndTheGridDoesNot() {
        SyncPolicy.DIAL_PINS.forEach { assertTrue(it, SyncPolicy.isSynced(SyncPolicy.SETTINGS_FILE, it)) }
        assertFalse(SyncPolicy.isSynced(SyncPolicy.SETTINGS_FILE, "custom_speed_dial_rows"))
        assertFalse(SyncPolicy.isSynced(SyncPolicy.SETTINGS_FILE, "custom_tablet_layout"))
        assertFalse(SyncPolicy.isSynced("bitchord_device_plays", "x"))
        assertTrue(SyncPolicy.isSynced("bitchord_local_playlists", "x"))
    }

    @Test
    fun backupNamesAndPruning() {
        val own = "abcdef12-0000-0000-0000-000000000000"
        val name = SyncBackups.name(Instant.parse("2026-12-04T10:00:00Z"), own)
        assertTrue(name, name.startsWith("backup-2026-12-04-") && name.endsWith("-abcdef12.json.gz"))
        val files = listOf(
            RemoteFile("backup-2026-12-01-0900-abcdef12.json.gz"),
            RemoteFile("backup-2026-12-02-0900-abcdef12.json.gz"),
            RemoteFile("backup-2026-12-03-0900-abcdef12.json.gz"),
            RemoteFile("backup-2026-12-03-0900-99999999.json.gz"),
            RemoteFile("Dial-auto-backup-2026-11-01-0900.json".replace("Dial", "niffmusic")),
            RemoteFile("device-$own.json.gz"),
            RemoteFile("notes.txt"),
        )
        assertEquals(5, SyncBackups.entries(files).size)
        // Another device's backup is never pruned by this one.
        assertEquals(
            listOf("backup-2026-12-01-0900-abcdef12.json.gz"),
            SyncBackups.toPrune(files, "abcdef12", keep = 2, oldNamesAreOwn = false),
        )
        assertEquals(
            listOf("backup-2026-12-01-0900-abcdef12.json.gz", "niffmusic-auto-backup-2026-11-01-0900.json"),
            SyncBackups.toPrune(files, "abcdef12", keep = 2, oldNamesAreOwn = true),
        )
        val text = """{"app":"bitchord"}"""
        assertEquals(text, SyncBackups.unpack(SyncBackups.pack(text)))
        assertEquals(text, SyncBackups.unpack(text.encodeToByteArray()))
    }

    @Test
    fun prefValueSetsCompareByContent() {
        assertTrue(
            SyncEngine.sameValue(
                Backup.PrefValue.of(linkedSetOf("a", "b")),
                Backup.PrefValue.of(linkedSetOf("b", "a")),
            ),
        )
    }
}
