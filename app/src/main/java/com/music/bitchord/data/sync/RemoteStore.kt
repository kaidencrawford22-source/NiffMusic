package com.music.bitchord.data.sync

import java.io.IOException

/**
 * Where Cloud Sync keeps its files: a flat namespace, no sub-folders.
 *
 * Every device writes only its own files (see [SyncFiles]) and reads everybody
 * else's, so no file ever has two writers and nothing needs a lock.
 */
interface RemoteStore {
    suspend fun list(): List<RemoteFile>
    suspend fun read(name: String): ByteArray

    /** Creates or replaces [name]; atomic where the provider can do it. */
    suspend fun write(name: String, bytes: ByteArray)
    suspend fun delete(name: String)
}

data class RemoteFile(val name: String, val size: Long = 0L, val modifiedAt: Long = 0L)

/**
 * A provider failure with what kind of failure it was, so the settings page
 * can say something better than an exception's message.
 */
class RemoteStoreException(
    val kind: Kind,
    message: String,
    cause: Throwable? = null,
    /** Google's status code or the HTTP code, where there was one. */
    val code: Int? = null,
) : IOException(message, cause) {
    enum class Kind {
        /** The provider wants the user to sign in again (401, revoked access, expired consent). */
        NEEDS_SIGN_IN,
        /** The address does not lead to a store (404, not a WebDAV server). */
        NOT_FOUND,
        /** The provider is full (507, Drive's storage quota). */
        NO_SPACE,
        /** No connection, a timeout, a host that does not resolve. */
        NETWORK,
        /** The server's certificate is not trusted. */
        CERTIFICATE,
        /** Google does not know this package and signing key (DEVELOPER_ERROR, status 10). */
        NOT_CONFIGURED,
        /** The user closed Google's consent screen (or its "access blocked" page). */
        CANCELLED,
        /** Google refused this account: the app is in Testing and the account is not a test user, or not verified. */
        ACCESS_BLOCKED,
        /** No Google Play services on this device, or too old. */
        NO_PLAY_SERVICES,
        /** The Google Drive API is turned off in the Google Cloud project. */
        API_DISABLED,
        /** Google gave a token, but without Dial's Drive folder (the box was unticked). */
        SCOPE_NOT_GRANTED,
        /** Any other Google sign-in failure; [code] holds the status code. */
        SIGN_IN_FAILED,
        OTHER,
    }
}
