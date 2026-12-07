package com.music.bitchord.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.data.stats.Backup
import java.util.concurrent.ConcurrentHashMap

/**
 * When each synced preference was last changed on this device.
 *
 * Fed by an [SharedPreferences.OnSharedPreferenceChangeListener] on every file
 * in [SyncPolicy.FILES], so a setting needs nothing of its own to sync: a
 * change anywhere in the app is stamped here. Values written BY a sync are not
 * stamped as local changes; they keep the stamp they came with (see
 * [applyRemote]).
 *
 * Its own file, never exported, left out of Android's backup: stamps belong to
 * this install.
 */
object SettingsJournal {

    private var prefs: SharedPreferences? = null
    private val clock = StampClock()

    /** Strong references: SharedPreferences only keeps its listeners weakly. */
    private val listeners = HashMap<String, SharedPreferences.OnSharedPreferenceChangeListener>()

    /** Keys a sync is writing right now, so their change events are not taken as local changes. */
    private val applying = ConcurrentHashMap.newKeySet<String>()

    /** The keys each file had at the last event, to find what a clear() removed. */
    private val knownKeys = ConcurrentHashMap<String, Set<String>>()

    /** Called on every local change to a synced key, for the automatic sync's "something changed". */
    @Volatile
    var onLocalChange: (() -> Unit)? = null

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        clock.observe(p.getLong(KEY_HIGHEST, 0L))
        SyncPolicy.FILES.forEach { file ->
            val target = app.getSharedPreferences(file, Context.MODE_PRIVATE)
            knownKeys[file] = target.all.keys.toSet()
            val listener = SharedPreferences.OnSharedPreferenceChangeListener { shared, key ->
                onChanged(file, shared, key)
            }
            listeners[file] = listener
            target.registerOnSharedPreferenceChangeListener(listener)
        }
    }

    private fun onChanged(file: String, shared: SharedPreferences, key: String?) {
        val changed = if (key == null) {
            // clear(): every key that went away is a removal. Only here is the
            // whole file read; an ordinary change keeps the key set up to date
            // by itself, since the settings file is large and changes often.
            val now = shared.all.keys.toSet()
            val before = knownKeys.put(file, now).orEmpty()
            before - now
        } else {
            val before = knownKeys[file].orEmpty()
            knownKeys[file] = if (shared.contains(key)) before + key else before - key
            setOf(key)
        }
        var any = false
        changed.forEach { k ->
            if (applying.remove(id(file, k))) return@forEach
            if (!SyncPolicy.isSynced(file, k)) return@forEach
            stamp(file, k, clock.next())
            any = true
        }
        if (any) onLocalChange?.invoke()
    }

    /** When [key] of [file] last changed, or 0 when never since journalling began. */
    fun stampOf(file: String, key: String): Long = prefs?.getLong(id(file, key), 0L) ?: 0L

    /** Every key of [file] with a stamp, removed keys included. */
    fun stampedKeys(file: String): Map<String, Long> {
        val prefix = file + SEPARATOR
        return prefs?.all.orEmpty().mapNotNull { (k, v) ->
            if (k.startsWith(prefix) && v is Long) k.removePrefix(prefix) to v else null
        }.toMap()
    }

    private fun stamp(file: String, key: String, at: Long) {
        prefs?.edit()?.putLong(id(file, key), at)?.putLong(KEY_HIGHEST, clock.highest)?.apply()
    }

    /** Stamps every synced key [files] hold, or have a stamp for, as changed now. */
    fun stampAll(context: Context, files: Collection<String>) {
        val edit = prefs?.edit() ?: return
        files.forEach { file ->
            val keys = context.getSharedPreferences(file, Context.MODE_PRIVATE).all.keys + stampedKeys(file).keys
            keys.filter { SyncPolicy.isSynced(file, it) }.forEach { edit.putLong(id(file, it), clock.next()) }
        }
        edit.putLong(KEY_HIGHEST, clock.highest).apply()
    }

    fun observe(stamp: Long) {
        clock.observe(stamp)
        prefs?.edit()?.putLong(KEY_HIGHEST, clock.highest)?.apply()
    }

    /** The synced keys of [file] with values and stamps, removed keys as tombstones. */
    fun snapshot(context: Context, file: String): Map<String, SyncedValue> {
        val values = context.getSharedPreferences(file, Context.MODE_PRIVATE).all
        val stamps = stampedKeys(file)
        val skipped = Backup.SKIPPED_KEYS[file].orEmpty()
        return (values.keys + stamps.keys).filter { SyncPolicy.isSynced(file, it) && it !in skipped }
            .associateWith { key ->
                SyncedValue(value = values[key]?.let { Backup.PrefValue.of(it) }, at = stamps[key] ?: 0L)
            }
    }

    /**
     * Writes values that came from another device into [file], with their own
     * stamps. Returns whether any value actually changed.
     */
    fun applyRemote(context: Context, file: String, changes: Map<String, SyncedValue>): Boolean {
        val target = context.getSharedPreferences(file, Context.MODE_PRIVATE)
        val current = target.all
        val edit = target.edit()
        var changedValues = false
        changes.forEach { (key, synced) ->
            if (!SyncPolicy.isSynced(file, key)) return@forEach
            val decoded = synced.value?.decoded()
            val differs = if (synced.value == null) key in current else current[key] != decoded
            if (differs) {
                // Only keys that will really change fire an event to swallow.
                applying += id(file, key)
                changedValues = true
                if (synced.value == null || decoded == null) {
                    edit.remove(key)
                } else {
                    when (decoded) {
                        is Boolean -> edit.putBoolean(key, decoded)
                        is Int -> edit.putInt(key, decoded)
                        is Long -> edit.putLong(key, decoded)
                        is Float -> edit.putFloat(key, decoded)
                        is String -> edit.putString(key, decoded)
                        is Set<*> -> edit.putStringSet(key, decoded.filterIsInstance<String>().toSet())
                        else -> applying -= id(file, key)
                    }
                }
            }
        }
        // Stamps first, so a reader of the journal never sees the new value with the old stamp.
        val journal = prefs?.edit()
        changes.forEach { (key, synced) ->
            if (SyncPolicy.isSynced(file, key)) journal?.putLong(id(file, key), synced.at)
            clock.observe(synced.at)
        }
        journal?.putLong(KEY_HIGHEST, clock.highest)?.commit()
        edit.commit()
        return changedValues
    }

    private fun id(file: String, key: String) = file + SEPARATOR + key

    const val PREFS = "dial_sync_journal"
    /** File names have no slash, so `file/` is a safe prefix whatever the key holds (and XML can store it). */
    private const val SEPARATOR = "/"
    private const val KEY_HIGHEST = "#highest"
}

/**
 * Hands out change stamps: the current time, but always above any stamp seen
 * anywhere, so a device whose clock runs slow can still make a later change
 * win. Pure, for the tests.
 */
class StampClock(private val now: () -> Long = System::currentTimeMillis) {
    @Volatile
    var highest: Long = 0L
        private set

    @Synchronized
    fun next(): Long {
        val stamp = maxOf(now(), highest + 1)
        highest = stamp
        return stamp
    }

    @Synchronized
    fun observe(stamp: Long) {
        if (stamp > highest) highest = stamp
    }
}
