package dev.flow.dictation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AuthFlowTest {

    // startup decision
    @Test fun noSessionShowsSignIn() =
        assertEquals(StartupDecision.ShowSignIn, AuthFlow.startupDecision(false, null))

    @Test fun refreshedSessionOpensApp() =
        assertEquals(StartupDecision.OpenApp, AuthFlow.startupDecision(true, RefreshResult.Refreshed))

    @Test fun rejectedRefreshShowsSignIn() =
        assertEquals(StartupDecision.ShowSignIn, AuthFlow.startupDecision(true, RefreshResult.Rejected))

    @Test fun networkErrorKeepsSession() =
        assertEquals(StartupDecision.OpenApp, AuthFlow.startupDecision(true, RefreshResult.NetworkError))

    // error mapping
    private fun api(status: Int, code: String?) = AuthApiException(status, code, "x")

    @Test fun mapsBackendCodes() {
        assertEquals("This email is not approved yet.", AuthFlow.friendlyError(api(403, "NOT_WHITELISTED"), false))
        assertEquals("Sign-ins are paused by the administrator.", AuthFlow.friendlyError(api(503, "REGISTRATION_DISABLED"), false))
        assertEquals("Too many attempts. Try again in a minute.", AuthFlow.friendlyError(api(429, "RATE_LIMITED"), true))
        assertEquals("Too many attempts. Try again in a minute.", AuthFlow.friendlyError(api(429, null), true))
    }

    @Test fun mapsInvalidCodeAndOffline() {
        assertTrue(AuthFlow.friendlyError(api(401, "OTP_INVALID"), true).contains("invalid or has expired"))
        assertTrue(AuthFlow.friendlyError(api(401, null), true).contains("invalid or has expired"))
        assertTrue(AuthFlow.friendlyError(IOException("Could not reach gateway."), false).contains("offline"))
    }

    @Test fun neverLeaksRawJsonOrTokens() {
        val text = AuthFlow.friendlyError(AuthApiException(500, null, """{"token":"secret"}"""), true)
        assertFalse(text.contains("secret") || text.contains("{"))
    }

    // inputs and cooldown
    @Test fun validatesEmail() {
        assertTrue(AuthFlow.isValidEmail(" a@b.com "))
        assertFalse(AuthFlow.isValidEmail("a@b"))
        assertFalse(AuthFlow.isValidEmail("nope"))
        assertFalse(AuthFlow.isValidEmail("a b@c.com"))
    }

    @Test fun keepsSixDigitsFromPaste() {
        assertEquals("123456", AuthFlow.digitsOnly("Your code is 123 456 7"))
    }

    @Test fun cooldownCountsDown() {
        assertEquals(60, AuthFlow.cooldownRemaining(60_000, 0))
        assertEquals(1, AuthFlow.cooldownRemaining(60_000, 59_500))
        assertEquals(0, AuthFlow.cooldownRemaining(60_000, 60_000))
    }

    // protocol
    @Test fun verifyBodyIncludesReferralOnlyWhenSet() {
        val with = SimpleJson.parseObject(GatewayProtocol.buildOtpVerifyBody("a@b.com", "123456", " REF1 "))!!
        assertEquals("REF1", with["referralCode"])
        val without = SimpleJson.parseObject(GatewayProtocol.buildOtpVerifyBody("a@b.com", "123456", "  "))!!
        assertNull(without["referralCode"])
        assertNull(SimpleJson.parseObject(GatewayProtocol.buildOtpVerifyBody("a@b.com", "123456"))!!["referralCode"])
    }

    @Test fun parsesErrorCode() {
        assertEquals("NOT_WHITELISTED", GatewayProtocol.parseErrorCode("""{"error":"x","code":"NOT_WHITELISTED"}"""))
        assertNull(GatewayProtocol.parseErrorCode("not json"))
        assertNull(GatewayProtocol.parseErrorCode(null))
    }
}
