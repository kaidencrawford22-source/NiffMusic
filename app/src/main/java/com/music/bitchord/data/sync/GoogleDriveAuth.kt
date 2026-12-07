package com.music.bitchord.data.sync

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.GoogleAuthUtil
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.music.bitchord.data.TrackLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Google sign-in for Cloud Sync, through Google Play services' authorization
 * client and only the drive.appdata scope. No server and no refresh token on
 * the device: [authorize] is asked again before each sync and answers silently
 * once access was given. When it wants the user (a first sign-in, revoked
 * access) it returns a [PendingIntent] that only the set-up window can show;
 * the window hands what came back to [fromActivityResult].
 *
 * Sign-in only works once there is a Google Cloud Android OAuth client for
 * this package and signing certificate (Google finds it by those two; no
 * client id is in the app). Every step is logged under [TAG] through
 * TrackLog, so it is in Copy Log, without tokens, codes or addresses.
 */
object GoogleDriveAuth {

    const val TAG = "CloudSyncGoogle"

    sealed interface Outcome {
        data class Token(val token: String) : Outcome
        data class NeedsUser(val intent: PendingIntent) : Outcome
    }

    /**
     * A stand-in for Google, set only by the debug settings command
     * (`drive_fake`), so the window's steps can be checked on a test device
     * without a Google account. Null in every normal run.
     */
    enum class DebugFake { PENDING, CANCELLED, BLOCKED, DEVELOPER, API_OFF, SCOPE, NETWORK, SUCCESS }

    @Volatile
    var debugFake: DebugFake? = null

    const val FAKE_TOKEN = "debug-fake-token"

    fun available(context: Context): Boolean = runCatching {
        GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
    }.getOrDefault(false)

    private fun request(): AuthorizationRequest = AuthorizationRequest.builder()
        .setRequestedScopes(listOf(Scope(GoogleDriveRemoteStore.SCOPE)))
        .build()

    fun log(line: String) = TrackLog.i(TAG, line)

    /**
     * Asks for a token. [interactive] is true from the set-up window (which can
     * show Google's screen) and false before a sync (which must not).
     */
    suspend fun authorize(context: Context, interactive: Boolean = false): Outcome {
        log("authorize called (${if (interactive) "from the window" else "silent, before a sync"})")
        debugFake?.let { return fake(it, context) }
        if (!available(context)) {
            val e = RemoteStoreException(RemoteStoreException.Kind.NO_PLAY_SERVICES, "Google Play services are not on this device")
            logFailure(e)
            throw e
        }
        val result = try {
            Identity.getAuthorizationClient(context).authorize(request()).await()
        } catch (e: Exception) {
            throw map(e, context.packageName, "authorize")
        }
        return outcome(result, "authorize")
    }

    /**
     * What Google's screen handed back to the window. The result of the
     * consent is read from the intent even when the result code is not OK:
     * Google puts its status there (blocked, cancelled, developer error).
     */
    fun fromActivityResult(context: Context, resultCode: Int, data: Intent?): Outcome {
        log("consent screen returned: result ${resultName(resultCode)}, data ${if (data != null) "present" else "none"}")
        val token = try {
            GoogleSignInErrors.consentToken(resultCode, context.packageName, data?.let { intent -> { read(context, intent) } })
        } catch (e: RemoteStoreException) {
            logFailure(e)
            throw e
        }
        log("state: consent granted, token received")
        return Outcome.Token(token)
    }

    private fun read(context: Context, data: Intent): GoogleSignInErrors.Consent {
        val result = try {
            Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(data)
        } catch (e: Exception) {
            val code = (e as? ApiException)?.statusCode
            log("reading the consent result failed: ${e.javaClass.simpleName}, status ${code ?: "none"}, ${GoogleSignInErrors.safe(e.message)}")
            return GoogleSignInErrors.Consent.Failed(code, e.message)
        }
        val granted = runCatching { result.grantedScopes }.getOrNull().orEmpty()
        log(
            "consent result: hasResolution ${if (result.hasResolution()) "yes" else "no"}, " +
                "token ${if (result.accessToken != null) "yes" else "no"}, " +
                "drive.appdata granted ${if (GoogleDriveRemoteStore.SCOPE in granted) "yes" else "no"}",
        )
        val token = result.accessToken
        return when {
            result.hasResolution() -> GoogleSignInErrors.Consent.AskedAgain
            token == null -> GoogleSignInErrors.Consent.Failed(null, "no token")
            granted.isNotEmpty() && GoogleDriveRemoteStore.SCOPE !in granted -> GoogleSignInErrors.Consent.ScopeMissing
            else -> GoogleSignInErrors.Consent.Granted(token)
        }
    }

    private fun outcome(result: AuthorizationResult, step: String): Outcome {
        val granted = runCatching { result.grantedScopes }.getOrNull().orEmpty()
        log(
            "$step: hasResolution ${if (result.hasResolution()) "yes" else "no"}, " +
                "token ${if (result.accessToken != null) "yes" else "no"}, " +
                "drive.appdata granted ${if (GoogleDriveRemoteStore.SCOPE in granted) "yes" else "no"}",
        )
        if (result.hasResolution()) {
            val intent = result.pendingIntent
            if (intent == null) {
                val e = RemoteStoreException(RemoteStoreException.Kind.NEEDS_SIGN_IN, "Google wants you to sign in again")
                logFailure(e)
                throw e
            }
            return Outcome.NeedsUser(intent)
        }
        val token = result.accessToken
        if (token == null) {
            val e = RemoteStoreException(RemoteStoreException.Kind.NEEDS_SIGN_IN, "Google gave no access")
            logFailure(e)
            throw e
        }
        if (granted.isNotEmpty() && GoogleDriveRemoteStore.SCOPE !in granted) {
            throw GoogleSignInErrors.scopeNotGranted().also(::logFailure)
        }
        return Outcome.Token(token)
    }

    fun map(e: Throwable, packageName: String, step: String): RemoteStoreException {
        if (e is RemoteStoreException) return e
        val code = (e as? ApiException)?.statusCode
        log("$step failed: ${e.javaClass.simpleName}, status ${code ?: "none"}, ${GoogleSignInErrors.safe(e.message)}")
        val mapped = if (code != null) {
            GoogleSignInErrors.fromStatus(code, e.message, packageName)
        } else {
            RemoteStoreException(
                RemoteStoreException.Kind.SIGN_IN_FAILED,
                GoogleSignInErrors.safe(e.message).ifBlank { e.javaClass.simpleName },
            )
        }
        logFailure(mapped)
        return RemoteStoreException(mapped.kind, mapped.message.orEmpty(), e, mapped.code)
    }

    fun logFailure(e: RemoteStoreException) =
        log("state: ${e.kind}${e.code?.let { " (code $it)" }.orEmpty()}: ${GoogleSignInErrors.safe(e.message)}")

    private fun resultName(code: Int) = when (code) {
        GoogleSignInErrors.RESULT_OK -> "OK"
        0 -> "CANCELED"
        else -> code.toString()
    }

    /** The token source a sync uses: silent, so a needed sign-in becomes "needs sign-in again". */
    class Tokens(private val context: Context) : DriveTokenSource {
        override suspend fun token(): String = when (val outcome = authorize(context)) {
            is Outcome.Token -> outcome.token
            is Outcome.NeedsUser -> {
                val e = RemoteStoreException(RemoteStoreException.Kind.NEEDS_SIGN_IN, "Google wants you to sign in again")
                logFailure(e)
                throw e
            }
        }

        override suspend fun invalidate(token: String) {
            log("Drive refused the token; asking Google for a fresh one")
            if (token == FAKE_TOKEN) return
            withContext(Dispatchers.IO) { runCatching { GoogleAuthUtil.clearToken(context, token) } }
        }
    }

    /** What [debugFake] answers, through the same mapping and log as Google's real answers. */
    private suspend fun fake(fake: DebugFake, context: Context): Outcome {
        log("debug fake: $fake")
        delay(if (fake == DebugFake.PENDING) 6_000 else 1_400)
        val failure = when (fake) {
            DebugFake.PENDING, DebugFake.CANCELLED -> GoogleSignInErrors.consentClosed(0)
            DebugFake.BLOCKED -> GoogleSignInErrors.fromStatus(GoogleSignInErrors.SIGN_IN_FAILED, null, context.packageName)
            DebugFake.DEVELOPER -> GoogleSignInErrors.fromStatus(GoogleSignInErrors.DEVELOPER_ERROR, "10: ", context.packageName)
            DebugFake.NETWORK -> GoogleSignInErrors.fromStatus(GoogleSignInErrors.NETWORK_ERROR, null, context.packageName)
            DebugFake.API_OFF, DebugFake.SCOPE, DebugFake.SUCCESS -> null
        }
        if (failure != null) {
            logFailure(failure)
            throw failure
        }
        return Outcome.Token(FAKE_TOKEN)
    }

    /** Drive's answer to the fake token, for [DebugFake.API_OFF] and [DebugFake.SCOPE]. */
    internal fun fakeDriveFailure(): RemoteStoreException? = when (debugFake) {
        DebugFake.API_OFF -> GoogleSignInErrors.driveError(
            403,
            """{"error":{"code":403,"errors":[{"reason":"accessNotConfigured"}],"status":"PERMISSION_DENIED","details":[{"reason":"SERVICE_DISABLED"}]}}""",
        )
        DebugFake.SCOPE -> GoogleSignInErrors.driveError(
            403,
            """{"error":{"code":403,"errors":[{"reason":"insufficientPermissions"}],"status":"PERMISSION_DENIED"}}""",
        )
        else -> null
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { continuation.resume(it) }
        addOnFailureListener { continuation.resumeWithException(it) }
        addOnCanceledListener { continuation.cancel() }
    }
}
