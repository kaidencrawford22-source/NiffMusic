package com.music.bitchord.data.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What Google's answers mean, without any Google code: the status codes of
 * Play services' sign-in, the result of the consent screen, and Drive's
 * refusals. Each becomes a [RemoteStoreException] of its own kind, so the
 * window can say what really happened (and "sign in again" only when access
 * that was given is gone). Kept apart from [GoogleDriveAuth] so the tests can
 * run it.
 */
object GoogleSignInErrors {

    // CommonStatusCodes and GoogleSignInStatusCodes, as numbers.
    const val SIGN_IN_REQUIRED = 4
    const val NETWORK_ERROR = 7
    const val DEVELOPER_ERROR = 10
    const val CANCELED = 16
    const val SIGN_IN_FAILED = 12500
    const val SIGN_IN_CANCELLED = 12501

    /** Activity.RESULT_OK, without Android. */
    const val RESULT_OK = -1

    /** A status code from Play services (an ApiException) as what it means. */
    fun fromStatus(code: Int, message: String?, packageName: String): RemoteStoreException {
        val said = safe(message)
        return when {
            code == DEVELOPER_ERROR -> RemoteStoreException(
                RemoteStoreException.Kind.NOT_CONFIGURED,
                "Google does not know $packageName with this signing key (status 10)",
                code = code,
            )
            code == CANCELED || code == SIGN_IN_CANCELLED -> RemoteStoreException(
                RemoteStoreException.Kind.CANCELLED,
                "Google sign-in was cancelled (status $code)",
                code = code,
            )
            code == SIGN_IN_FAILED || blocked(said) -> RemoteStoreException(
                RemoteStoreException.Kind.ACCESS_BLOCKED,
                "Google refused sign-in for this account (status $code)",
                code = code,
            )
            code == NETWORK_ERROR -> RemoteStoreException(
                RemoteStoreException.Kind.NETWORK,
                "Google could not be reached",
                code = code,
            )
            code == SIGN_IN_REQUIRED -> RemoteStoreException(
                RemoteStoreException.Kind.NEEDS_SIGN_IN,
                "Google wants you to sign in again",
                code = code,
            )
            else -> RemoteStoreException(
                RemoteStoreException.Kind.SIGN_IN_FAILED,
                said.ifBlank { "status $code" },
                code = code,
            )
        }
    }

    /**
     * The consent screen came back without a result Google could read: the
     * user went back, or closed Google's "access blocked" page (which also
     * comes back as a cancel).
     */
    fun consentClosed(resultCode: Int): RemoteStoreException = RemoteStoreException(
        RemoteStoreException.Kind.CANCELLED,
        "Google sign-in was closed (result $resultCode)",
        code = CANCELED,
    )

    /** What reading Google's answer from the consent screen's intent gave. */
    sealed interface Consent {
        data class Granted(val token: String) : Consent
        /** A token, but NiffMusic's Drive folder was not among the granted scopes. */
        data object ScopeMissing : Consent
        /** Google wants the user again right after the user answered: not given. */
        data object AskedAgain : Consent
        /** Google's answer was a failure; [code] is its status code where it had one. */
        data class Failed(val code: Int?, val message: String?) : Consent
    }

    /**
     * The token the consent screen gave, or the failure it means. [read] reads
     * Google's answer from the returned intent (null when nothing came back).
     * It is read whatever the result code: Google puts its own status in the
     * intent of a refused or blocked consent, and that is what decides.
     */
    fun consentToken(resultCode: Int, packageName: String, read: (() -> Consent)?): String {
        if (read == null) throw consentClosed(resultCode)
        return when (val consent = read()) {
            is Consent.Granted -> consent.token
            Consent.ScopeMissing -> throw scopeNotGranted()
            Consent.AskedAgain -> throw consentClosed(resultCode)
            is Consent.Failed -> when {
                consent.code != null -> throw fromStatus(consent.code, consent.message, packageName)
                // A plain "back" with no status of its own is a cancel.
                resultCode != RESULT_OK -> throw consentClosed(resultCode)
                else -> throw RemoteStoreException(
                    RemoteStoreException.Kind.SIGN_IN_FAILED,
                    safe(consent.message).ifBlank { "no answer from Google" },
                )
            }
        }
    }

    /** A token came back, but not for NiffMusic's Drive folder: the box was unticked. */
    fun scopeNotGranted(): RemoteStoreException = RemoteStoreException(
        RemoteStoreException.Kind.SCOPE_NOT_GRANTED,
        "Google gave no access to NiffMusic's Drive folder",
    )

    private fun blocked(message: String): Boolean {
        val m = message.lowercase()
        return "access_denied" in m || "access blocked" in m || "blocked" in m ||
            "test user" in m || "not completed the google verification" in m
    }

    /**
     * A refusal from Drive's REST API. 403 has several meanings that need
     * different fixes, so Google's own reason decides; null for a code this
     * does not handle (the store keeps its own wording for those).
     */
    fun driveError(code: Int, body: String): RemoteStoreException? {
        val reasons = reasons(body)
        fun has(vararg names: String) = names.any { name -> reasons.any { it.equals(name, ignoreCase = true) } }
        return when {
            code == 401 -> RemoteStoreException(
                RemoteStoreException.Kind.NEEDS_SIGN_IN,
                "Google Drive no longer accepts NiffMusic's access",
                code = code,
            )
            code != 403 -> null
            has("storageQuotaExceeded") || body.contains("storageQuotaExceeded") ->
                RemoteStoreException(RemoteStoreException.Kind.NO_SPACE, "Your Google Drive is full", code = code)
            has("accessNotConfigured", "SERVICE_DISABLED") || body.contains("has not been used in project") ->
                RemoteStoreException(
                    RemoteStoreException.Kind.API_DISABLED,
                    "The Google Drive API is off in the Google Cloud project",
                    code = code,
                )
            has("insufficientPermissions", "ACCESS_TOKEN_SCOPE_INSUFFICIENT", "insufficientScopes") ||
                body.contains("insufficient authentication scopes", ignoreCase = true) ->
                RemoteStoreException(
                    RemoteStoreException.Kind.SCOPE_NOT_GRANTED,
                    "Google gave no access to NiffMusic's Drive folder",
                    code = code,
                )
            else -> RemoteStoreException(
                RemoteStoreException.Kind.OTHER,
                "Google Drive refused (403${reasons.firstOrNull()?.let { " $it" }.orEmpty()})",
                code = code,
            )
        }
    }

    /** Google's reasons in an error body: errors[].reason, details[].reason and status. */
    fun reasons(body: String): List<String> {
        val error = runCatching { Json.parseToJsonElement(body) }.getOrNull()
            ?.let { (it as? JsonObject)?.get("error") as? JsonObject } ?: return emptyList()
        val out = mutableListOf<String>()
        fun reasonsIn(key: String) = (error[key] as? JsonArray).orEmpty().forEach { entry ->
            ((entry as? JsonObject)?.get("reason") as? JsonPrimitive)?.content?.let(out::add)
        }
        reasonsIn("errors")
        reasonsIn("details")
        (error["status"] as? JsonPrimitive)?.content?.let(out::add)
        return out.distinct()
    }

    /** A message fit for the log and the window: no e-mail addresses, tokens or auth codes, and short. */
    fun safe(message: String?): String = message.orEmpty()
        .replace(Regex("[\\w.+-]+@[\\w-]+(\\.[\\w-]+)+"), "<email>")
        .replace(Regex("ya29\\.[\\w.-]+"), "<token>")
        .replace(Regex("\\b4/[\\w-]{8,}"), "<code>")
        .replace(Regex("[A-Za-z0-9_-]{40,}"), "<secret>")
        .trim()
        .take(200)
}
