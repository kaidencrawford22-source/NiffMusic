package com.music.bitchord.data.sync

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncEngineTest {

    private var time = 1_000_000L
    private val tick: () -> Long = { time += 10; time }

    private val settings = SyncPolicy.SETTINGS_FILE
    private val all = SyncOptions()

    private fun device(n: Int, name: String = "Device $n") =
        FakeDevice("0000000$n-aaaa-bbbb-cccc-00000000000$n", name, tick)

    private fun sync(store: RemoteStore, d: FakeDevice, first: FirstSync? = null) =
        runBlocking { SyncEngine(store, d).sync(all, first) }

    @Test
    fun statsTotalsAreRightAndStableInEveryOrder() {
        val orders = listOf(listOf(0, 1, 2), listOf(2, 1, 0), listOf(1, 0, 2), listOf(0, 2, 1))
        orders.forEach { order ->
            val store = FakeRemoteStore()
            val devices = listOf(device(1), device(2), device(3))
            devices[0].play("2026-10", 1_000)
            devices[0].play("2026-11", 2_000)
            devices[1].play("2026-11", 30_000)
            devices[2].play("2026-09", 400_000)
            // Two full rounds: after them every device has every month once.
            repeat(2) { order.forEach { sync(store, devices[it]) } }
            devices.forEach { assertEquals("order $order", 433_000L, it.totalMs()) }
            // And more syncs change nothing.
            repeat(2) { order.forEach { sync(store, devices[it]) } }
            devices.forEach { assertEquals(433_000L, it.totalMs()) }
        }
    }

    @Test
    fun aSecondSyncChangesNothing() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        a.play("2026-11", 5_000)
        a.set(settings, "theme_mode", "DARK")
        sync(store, a)
        sync(store, b)
        val before = HashMap(b.prefs[settings]!!)
        val second = sync(store, b)
        assertEquals(0, second.monthsDownloaded)
        assertEquals(0, second.monthsUploaded)
        assertEquals(0, second.settingsApplied)
        assertEquals(before, b.prefs[settings])
        val again = sync(store, a)
        assertEquals(0, again.monthsUploaded)
        assertEquals(0, again.settingsApplied)
    }

    @Test
    fun aMonthThatGrowsReplacesTheOldCopyAndIsNeverAdded() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        a.play("2026-11", 1_000)
        sync(store, a)
        sync(store, b)
        a.play("2026-11", 1_000)
        sync(store, a)
        sync(store, b)
        sync(store, b)
        assertEquals(2_000L, b.totalMs())
    }

    @Test
    fun lastChangeWinsPerKey() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        a.set(settings, "theme_mode", "DARK")
        a.set(settings, "crossfade_seconds", 3)
        sync(store, a)
        sync(store, b)
        assertEquals("DARK", b.get(settings, "theme_mode"))
        // B changes one key later, A another.
        b.set(settings, "theme_mode", "LIGHT")
        a.set(settings, "crossfade_seconds", 8)
        sync(store, b)
        sync(store, a)
        sync(store, b)
        listOf(a, b).forEach {
            assertEquals("LIGHT", it.get(settings, "theme_mode"))
            assertEquals(8, it.get(settings, "crossfade_seconds"))
        }
    }

    @Test
    fun aDeviceWithASlowClockCanStillWin() {
        val store = FakeRemoteStore()
        val a = device(1)
        a.set(settings, "theme_mode", "DARK") // stamped around now
        sync(store, a)
        // B's clock is a day behind, but it has seen A's stamp.
        var slow = time - 86_400_000L
        val b = FakeDevice("00000009-aaaa-bbbb-cccc-000000000009", "Slow", { slow += 1; slow })
        sync(store, b)
        b.set(settings, "theme_mode", "LIGHT")
        sync(store, b)
        sync(store, a)
        assertEquals("LIGHT", a.get(settings, "theme_mode"))
    }

    @Test
    fun removalsTravelAsTombstones() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        a.set(settings, "blocked_artists", setOf("x", "y"))
        sync(store, a)
        sync(store, b)
        assertEquals(setOf("x", "y"), b.get(settings, "blocked_artists"))
        a.remove(settings, "blocked_artists")
        sync(store, a)
        sync(store, b)
        assertNull(b.get(settings, "blocked_artists"))
        assertFalse(b.prefs[settings]!!.containsKey("blocked_artists"))
    }

    @Test
    fun deviceOnlyKeysNeverMove() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        a.set(settings, "custom_speed_dial_rows", 3)
        a.set(settings, "bluetooth_delay_ms", 120)
        a.set(settings, "performance_refresh_rate", 60)
        a.set(settings, "lastfm_session_key", "secret")
        a.setUnstamped(settings, "downloaded_tracks", "a,b")
        b.set(settings, "custom_speed_dial_rows", 4)
        sync(store, a)
        sync(store, b, FirstSync.FROM_CLOUD)
        assertEquals(4, b.get(settings, "custom_speed_dial_rows"))
        assertNull(b.get(settings, "bluetooth_delay_ms"))
        assertNull(b.get(settings, "performance_refresh_rate"))
        assertNull(b.get(settings, "lastfm_session_key"))
        assertNull(b.get(settings, "downloaded_tracks"))
        // Not even in the store.
        val manifest = SyncFiles.decodeManifest(store.files[SyncFiles.manifest(a.deviceId)]!!)
        val keys = manifest.prefs[settings]!!.keys
        assertFalse("custom_speed_dial_rows" in keys)
        assertFalse("lastfm_session_key" in keys)
    }

    @Test
    fun unstampedValuesThatDifferKeepTheLocalOne() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        a.setUnstamped(settings, "theme_mode", "DARK")
        b.setUnstamped(settings, "theme_mode", "LIGHT")
        sync(store, a)
        sync(store, b)
        sync(store, a)
        assertEquals("DARK", a.get(settings, "theme_mode"))
        assertEquals("LIGHT", b.get(settings, "theme_mode"))
    }

    @Test
    fun firstSyncUseTheCloud() {
        val store = FakeRemoteStore()
        val a = device(1)
        a.setUnstamped(settings, "theme_mode", "DARK")
        sync(store, a)
        val b = device(2)
        b.set(settings, "theme_mode", "LIGHT") // even a stamped local value
        val others = runBlocking { SyncEngine(store, b).others() }
        assertEquals(listOf("Device 1"), others.map { it.deviceName })
        sync(store, b, FirstSync.FROM_CLOUD)
        assertEquals("DARK", b.get(settings, "theme_mode"))
    }

    @Test
    fun firstSyncKeepThisDevice() {
        val store = FakeRemoteStore()
        val a = device(1)
        a.set(settings, "theme_mode", "DARK")
        sync(store, a)
        val b = device(2)
        b.setUnstamped(settings, "theme_mode", "LIGHT")
        sync(store, b, FirstSync.KEEP_LOCAL)
        assertEquals("LIGHT", b.get(settings, "theme_mode"))
        sync(store, a)
        assertEquals("LIGHT", a.get(settings, "theme_mode"))
    }

    @Test
    fun aReinstallGetsANewIdAndItsOldMonthsStayCountedOnce() {
        val store = FakeRemoteStore()
        val phone = device(1, "Phone")
        val tablet = device(2, "Tablet")
        phone.play("2026-10", 10_000)
        sync(store, phone)
        sync(store, tablet)
        // The phone is reset: a new install, a new id, nothing of its own.
        val reinstalled = device(3, "Phone")
        reinstalled.play("2026-11", 1_000)
        sync(store, reinstalled, FirstSync.FROM_CLOUD)
        sync(store, tablet)
        sync(store, reinstalled)
        assertEquals(11_000L, reinstalled.totalMs())
        assertEquals(11_000L, tablet.totalMs())
    }

    @Test
    fun dialPinsGoFromOneDeviceToTheOtherInOrder() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        val pins = """[{"id":"VLPL3"},{"id":"VLPL1"},{"id":"UCartist"}]"""
        a.set(settings, "custom_speed_dial_pins", pins)
        a.set(settings, "custom_artist_dial_pins", """[{"id":"UC1"},{"id":"UC2"}]""")
        a.set(settings, "custom_podcast_dial_pins", """[{"id":"P1"}]""")
        a.set(settings, "custom_speed_dial_rows", 4)
        b.set(settings, "custom_speed_dial_rows", 3)
        sync(store, a)
        sync(store, b, FirstSync.FROM_CLOUD)
        assertEquals(pins, b.get(settings, "custom_speed_dial_pins"))
        assertEquals("""[{"id":"UC1"},{"id":"UC2"}]""", b.get(settings, "custom_artist_dial_pins"))
        assertEquals("""[{"id":"P1"}]""", b.get(settings, "custom_podcast_dial_pins"))
        // The smaller grid stays B's, and B's next sync does not rewrite A's pins.
        assertEquals(3, b.get(settings, "custom_speed_dial_rows"))
        sync(store, b)
        sync(store, a)
        assertEquals(pins, a.get(settings, "custom_speed_dial_pins"))
        assertEquals(4, a.get(settings, "custom_speed_dial_rows"))
        assertTrue(SyncPolicy.DIAL_PINS.all { SyncPolicy.isSynced(settings, it) })
    }

    @Test
    fun songDataSyncsPerKeyButNotWhenSwitchedOff() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        a.set("song_metadata_fixes", "abc", "{fix}")
        a.set("bitchord_device_plays", "abc", "3") // a history file: never synced
        sync(store, a)
        runBlocking { SyncEngine(store, b).sync(SyncOptions(songData = false), null) }
        assertNull(b.get("song_metadata_fixes", "abc"))
        sync(store, b)
        assertEquals("{fix}", b.get("song_metadata_fixes", "abc"))
        assertNull(b.get("bitchord_device_plays", "abc"))
    }

    @Test
    fun aDeviceNeverWritesAnotherDevicesFiles() {
        val store = FakeRemoteStore()
        val a = device(1)
        val b = device(2)
        a.play("2026-01", 1)
        b.play("2026-01", 2)
        sync(store, a)
        sync(store, b)
        sync(store, a)
        val names = store.files.keys
        assertTrue(names.all { it.contains(a.deviceId) || it.contains(b.deviceId) })
        assertEquals(4, names.size)
    }
}
