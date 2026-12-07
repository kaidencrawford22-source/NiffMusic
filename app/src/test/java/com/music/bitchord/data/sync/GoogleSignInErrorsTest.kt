package com.music.bitchord.data.sync

import com.music.bitchord.data.sync.GoogleSignInErrors.Consent
import com.music.bitchord.data.sync.RemoteStoreException.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Every way Google's sign-in and Drive can answer, and what the window is told. */
class GoogleSignInErrorsTest {

    private val pkg = "com.steeben.dial.benchmark"
    private val canceled = 0

    private fun kindOf(block: () -> Unit): RemoteStoreException {
        try {
            block()
        } catch (e: RemoteStoreException) {
            return e
        }
        fail("no exception")
        error("unreachable")
    }

    // ── Status codes from Play services ─────────────────────────────────────

    @Test
    fun developerErrorNamesThePackage() {
        val e = GoogleSignInErrors.fromStatus(10, "10: ", pkg)
        assertEquals(Kind.NOT_CONFIGURED, e.kind)
        assertEquals(10, e.code)
        assertTrue(e.message!!.contains(pkg))
    }

    @Test
    fun cancelledIsItsOwnKindAndNotSignInAgain() {
        assertEquals(Kind.CANCELLED, GoogleSignInErrors.fromStatus(16, "16: Cancelled by user.", pkg).kind)
        assertEquals(Kind.CANCELLED, GoogleSignInErrors.fromStatus(12501, null, pkg).kind)
    }

    @Test
    fun blockedAccountsAreAccessBlocked() {
        assertEquals(Kind.ACCESS_BLOCKED, GoogleSignInErrors.fromStatus(12500, null, pkg).kind)
        assertEquals(Kind.ACCESS_BLOCKED, GoogleSignInErrors.fromStatus(8, "access_denied", pkg).kind)
        assertEquals(
            Kind.ACCESS_BLOCKED,
            GoogleSignInErrors.fromStatus(13, "Dial has not completed the Google verification process", pkg).kind,
        )
    }

    @Test
    fun networkAndSignInRequired() {
        val network = GoogleSignInErrors.fromStatus(7, null, pkg)
        assertEquals(Kind.NETWORK, network.kind)
        assertEquals(GoogleSignInErrors.NETWORK_ERROR, network.code)
        assertEquals(Kind.NEEDS_SIGN_IN, GoogleSignInErrors.fromStatus(4, null, pkg).kind)
    }

    @Test
    fun anythingElseKeepsItsStatusCode() {
        val e = GoogleSignInErrors.fromStatus(8, "8: internal", pkg)
        assertEquals(Kind.SIGN_IN_FAILED, e.kind)
        assertEquals(8, e.code)
    }

    // ── The consent screen's result ─────────────────────────────────────────

    @Test
    fun theConsentResultIsUsed() {
        assertEquals("tok", GoogleSignInErrors.consentToken(-1, pkg) { Consent.Granted("tok") })
    }

    @Test
    fun theIntentDecidesEvenWhenTheResultCodeIsNotOk() {
        // Google's blocked and developer-error answers come back as a cancel with a status in the intent.
        assertEquals(Kind.ACCESS_BLOCKED, kindOf { GoogleSignInErrors.consentToken(canceled, pkg) { Consent.Failed(12500, null) } }.kind)
        assertEquals(Kind.NOT_CONFIGURED, kindOf { GoogleSignInErrors.consentToken(canceled, pkg) { Consent.Failed(10, null) } }.kind)
    }

    @Test
    fun backWithNothingIsACancel() {
        assertEquals(Kind.CANCELLED, kindOf { GoogleSignInErrors.consentToken(canceled, pkg, null) }.kind)
        assertEquals(Kind.CANCELLED, kindOf { GoogleSignInErrors.consentToken(canceled, pkg) { Consent.Failed(null, "x") } }.kind)
        assertEquals(Kind.CANCELLED, kindOf { GoogleSignInErrors.consentToken(-1, pkg) { Consent.AskedAgain } }.kind)
    }

    @Test
    fun anUntickedDriveBoxIsSaid() {
        assertEquals(Kind.SCOPE_NOT_GRANTED, kindOf { GoogleSignInErrors.consentToken(-1, pkg) { Consent.ScopeMissing } }.kind)
    }

    @Test
    fun okWithAFailureAndNoCodeIsGeneric() {
        assertEquals(Kind.SIGN_IN_FAILED, kindOf { GoogleSignInErrors.consentToken(-1, pkg) { Consent.Failed(null, "odd") } }.kind)
    }

    // ── Drive's refusals ────────────────────────────────────────────────────

    @Test
    fun driveApiOff() {
        val body = """{"error":{"code":403,"message":"Google Drive API has not been used in project 123 before or it is disabled.",
            "errors":[{"domain":"usageLimits","reason":"accessNotConfigured"}],"status":"PERMISSION_DENIED",
            "details":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"SERVICE_DISABLED"}]}}"""
        assertEquals(Kind.API_DISABLED, GoogleSignInErrors.driveError(403, body)!!.kind)
    }

    @Test
    fun driveScopeMissing() {
        val body = """{"error":{"code":403,"message":"Request had insufficient authentication scopes.",
            "errors":[{"reason":"insufficientPermissions"}],"status":"PERMISSION_DENIED",
            "details":[{"reason":"ACCESS_TOKEN_SCOPE_INSUFFICIENT"}]}}"""
        assertEquals(Kind.SCOPE_NOT_GRANTED, GoogleSignInErrors.driveError(403, body)!!.kind)
    }

    @Test
    fun driveFullOtherAndUnhandled() {
        assertEquals(
            Kind.NO_SPACE,
            GoogleSignInErrors.driveError(403, """{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}""")!!.kind,
        )
        val rate = GoogleSignInErrors.driveError(403, """{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}""")!!
        assertEquals(Kind.OTHER, rate.kind)
        assertTrue(rate.message!!.contains("userRateLimitExceeded"))
        assertEquals(Kind.NEEDS_SIGN_IN, GoogleSignInErrors.driveError(401, "")!!.kind)
        assertNull(GoogleSignInErrors.driveError(500, "x"))
        assertEquals(Kind.OTHER, GoogleSignInErrors.driveError(403, "not json")!!.kind)
    }

    // ── What may be logged or shown ─────────────────────────────────────────

    @Test
    fun safeDropsAddressesTokensAndCodes() {
        val out = GoogleSignInErrors.safe("for someone.x@gmail.com token ya29.a0AfH6SMBx-y_z code 4/0AX4XfWh-abcdefgh")
        assertFalse(out.contains("gmail"))
        assertFalse(out.contains("ya29"))
        assertFalse(out.contains("4/0AX4"))
        assertTrue(out.length <= 200)
    }
}
