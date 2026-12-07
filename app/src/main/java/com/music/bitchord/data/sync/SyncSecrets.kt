package com.music.bitchord.data.sync

import android.content.Context
import android.content.SharedPreferences
import com.music.bitchord.auth.EncryptedPrefs

/**
 * The WebDAV server, user and password for Cloud Sync, in the app's encrypted
 * preferences (see [EncryptedPrefs], the same way the sign-ins are kept).
 * Never exported; left out of Android's backup.
 */
object SyncSecrets {

    data class WebDav(val address: String, val user: String, val password: String)

    private fun prefs(context: Context): SharedPreferences =
        EncryptedPrefs.open(context, PREFS, PLAIN_PREFS)

    fun webDav(context: Context): WebDav? {
        val p = prefs(context)
        val address = p.getString(KEY_ADDRESS, null)?.takeIf { it.isNotBlank() } ?: return null
        return WebDav(address, p.getString(KEY_USER, "").orEmpty(), p.getString(KEY_PASSWORD, "").orEmpty())
    }

    fun setWebDav(context: Context, value: WebDav?) {
        val edit = prefs(context).edit()
        if (value == null) {
            edit.remove(KEY_ADDRESS).remove(KEY_USER).remove(KEY_PASSWORD)
        } else {
            edit.putString(KEY_ADDRESS, value.address).putString(KEY_USER, value.user).putString(KEY_PASSWORD, value.password)
        }
        edit.commit()
    }

    const val PREFS = "dial_sync_secrets"
    const val PLAIN_PREFS = "dial_sync_secrets_plain"
    private const val KEY_ADDRESS = "webdav_address"
    private const val KEY_USER = "webdav_user"
    private const val KEY_PASSWORD = "webdav_password"
}
