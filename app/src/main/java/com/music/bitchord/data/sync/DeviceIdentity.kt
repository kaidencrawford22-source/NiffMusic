package com.music.bitchord.data.sync

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * Who this install is: a random id made on first launch, and a name the user
 * can change.
 *
 * Kept in its own preference file, and that file never travels: it is left out
 * of [com.music.bitchord.data.stats.Backup] and out of Android's own backup and
 * device transfer (see res/xml/backup_rules.xml and data_extraction_rules.xml).
 * A restored or cloned install must make a NEW id, or two devices would both
 * write the same slice of listening and the same files in the sync store.
 */
object DeviceIdentity {

    private var prefs: SharedPreferences? = null

    private val _id = MutableStateFlow("")
    /** This install's id; empty until [init]. */
    val id: StateFlow<String> = _id.asStateFlow()

    private val _name = MutableStateFlow("")
    /** What this device is called on other devices' lists. */
    val name: StateFlow<String> = _name.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        val stored = p.getString(KEY_ID, null)?.takeIf { isValidId(it) }
        val id = stored ?: UUID.randomUUID().toString().also {
            // commit, not apply: everything written from here on is filed under it.
            p.edit().putString(KEY_ID, it).commit()
        }
        _id.value = id
        _name.value = p.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() } ?: defaultName()
    }

    fun setName(value: String) {
        val clean = value.trim().take(MAX_NAME).ifBlank { defaultName() }
        _name.value = clean
        prefs?.edit()?.putString(KEY_NAME, clean)?.apply()
    }

    /** The first eight characters of the id: enough to tell files apart, short enough for a file name. */
    fun shortId(id: String = _id.value): String = id.replace("-", "").take(8)

    private fun defaultName(): String =
        listOfNotNull(Build.MODEL?.trim()?.takeIf { it.isNotEmpty() }).firstOrNull() ?: "Android device"

    /**
     * Ids are folder and file names here and on the sync store, and they arrive
     * from files and other devices, so only a plain shape is accepted: nothing
     * that could climb out of a folder.
     */
    fun isValidId(id: String?): Boolean = id != null && ID_PATTERN.matches(id)

    private val ID_PATTERN = Regex("[A-Za-z0-9-]{8,64}")

    const val PREFS = "dial_device_identity"
    private const val KEY_ID = "device_id"
    private const val KEY_NAME = "device_name"
    const val MAX_NAME = 40
}
