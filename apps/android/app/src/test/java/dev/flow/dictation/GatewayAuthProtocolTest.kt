package dev.flow.dictation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class GatewayAuthProtocolTest {

    @Test fun buildsOtpLoginAndVerifyBodies() {
        val login = SimpleJson.parseObject(GatewayProtocol.buildOtpLoginBody("  a@b.com "))!!
        assertEquals("a@b.com", login["email"])
        val verify = SimpleJson.parseObject(GatewayProtocol.buildOtpVerifyBody("a@b.com", " 123456 "))!!
        assertEquals("a@b.com", verify["email"])
        assertEquals("123456", verify["otp"])
        assertEquals("dictation", verify["client"])
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidEmail() {
        GatewayProtocol.buildOtpLoginBody("not-an-email")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptyOtp() {
        GatewayProtocol.buildOtpVerifyBody("a@b.com", "  ")
    }

    @Test fun parsesOtpVerifyResponse() {
        val parsed = GatewayProtocol.parseOtpVerifyResponse(
            """{"token":"jwt-abc","user":{"email":"a@b.com","role":"user","plan":"free"}}"""
        )
        assertEquals("jwt-abc", parsed.token)
        assertEquals("a@b.com", parsed.user.email)
        assertEquals("free", parsed.user.plan)
    }

    @Test(expected = IOException::class)
    fun verifyResponseWithoutTokenFails() {
        GatewayProtocol.parseOtpVerifyResponse("""{"user":{"email":"a@b.com"}}""")
    }

    @Test fun buildsInstallationSessionBodyForAndroidDictation() {
        val body = SimpleJson.parseObject(GatewayProtocol.buildInstallationSessionBody("0.1.24"))!!
        assertEquals("dictation", body["product"])
        assertEquals("android", body["platform"])
        assertEquals("0.1.24", body["version"])
    }

    @Test fun parsesInstallationSessionAndRefreshResponse() {
        val raw = """{
            "installation_id":"inst-12345678",
            "product":"dictation",
            "access_token":"access-1",
            "access_expires_in":900,
            "refresh_token":"refresh-1",
            "refresh_expires_at":"2027-01-01T00:00:00.000Z",
            "user":{"email":"a@b.com","role":"user","plan":"free"}
        }"""
        val session = GatewayProtocol.parseInstallationSessionResponse(raw)
        assertEquals("inst-12345678", session.installationId)
        assertEquals("access-1", session.accessToken)
        assertEquals("refresh-1", session.refreshToken)
        assertEquals(900L, session.accessExpiresIn)
        assertEquals("a@b.com", session.user?.email)
    }

    @Test fun sessionWithoutUserIsAccepted() {
        val session = GatewayProtocol.parseInstallationSessionResponse(
            """{"installation_id":"inst-12345678","access_token":"a","refresh_token":"r"}"""
        )
        assertNull(session.user)
        assertEquals(900L, session.accessExpiresIn)
    }

    @Test(expected = IOException::class)
    fun sessionWithoutRefreshTokenFails() {
        GatewayProtocol.parseInstallationSessionResponse("""{"installation_id":"inst-12345678","access_token":"a"}""")
    }

    @Test fun buildsRefreshAndLogoutBodies() {
        val refresh = SimpleJson.parseObject(GatewayProtocol.buildInstallationRefreshBody("r-token", "inst-12345678"))!!
        assertEquals("r-token", refresh["refresh_token"])
        assertEquals("inst-12345678", refresh["installation_id"])

        val logout = SimpleJson.parseObject(GatewayProtocol.buildInstallationLogoutBody("r-token", "inst-12345678"))!!
        assertEquals("r-token", logout["refresh_token"])
        assertEquals("inst-12345678", logout["installation_id"])

        val logoutNoId = SimpleJson.parseObject(GatewayProtocol.buildInstallationLogoutBody("r-token"))!!
        assertTrue(!logoutNoId.containsKey("installation_id"))
        assertTrue(GatewayProtocol.parseLogoutResponse("""{"logged_out":true}""").loggedOut)
    }

    @Test fun parsesErrorMessage() {
        assertEquals("Refresh token replayed", GatewayProtocol.parseErrorMessage("""{"error":"Refresh token replayed","code":"UNAUTHORIZED"}"""))
        assertNull(GatewayProtocol.parseErrorMessage("not json"))
        assertNull(GatewayProtocol.parseErrorMessage(null))
    }

    @Test fun parsesUsageSummary() {
        val counts = GatewayProtocol.parseUsageSummaryResponse("""{"request_count":2,"attempt_count":6}""")
        assertEquals(2L, counts.requestCount)
        assertEquals(6L, counts.totalEvents)
        assertEquals(null, counts.requestOutcomes)
        val outcomes = GatewayProtocol.parseUsageSummaryResponse("""{"request_count":6,"request_outcomes":{"succeeded":2,"failed":1,"cancelled":2,"unresolved":1}}""")
        assertEquals(66, outcomes.requestOutcomes?.successPercent)
        assertEquals(null, RequestOutcomes(0, 0, 2, 1).successPercent)
        val usage = GatewayProtocol.parseUsageSummaryResponse(
            """{"from":"2026-12-01T00:00:00Z","to":"2026-12-02T00:00:00Z",
                "observed":{"event_count":3,"counters":{"input_tokens":100,"output_tokens":40,"total_tokens":140}},
                "estimated":{"event_count":1,"counters":{"input_tokens":10,"output_tokens":5}},
                "missing":{"event_count":2}}"""
        )
        assertEquals(6L, usage.totalEvents)
        assertEquals(140L, usage.observed.totalTokens)
        assertEquals(15L, usage.estimated.totalTokens)
        assertEquals(2L, usage.missingEventCount)
    }

    @Test fun usageUrlEncodesWindow() {
        val url = GatewayProtocol.usageSummaryUrl("https://api.aimagic.app", "2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z")
        assertEquals("https://api.aimagic.app/v1/ai/usage?from=2026-12-01T00%3A00%3A00Z&to=2026-12-02T00%3A00%3A00Z", url)
    }

    @Test fun refreshCredentialsReturnsNullWithoutRefreshToken() {
        val creds = GatewayCredentials("https://gw.example", "access-token-1", "inst-12345678")
        val result = kotlinx.coroutines.runBlocking { GatewayAuthClient.refreshCredentials(creds) }
        assertNull(result)
    }

    @Test fun refreshCredentialsReusesAlreadyRotatedToken() {
        val creds = GatewayCredentials(
            baseUrl = "https://gw.example",
            accessToken = "old-token",
            installationId = "inst-12345678",
            refreshToken = "refresh-1",
            tokenProvider = { "new-token" },
        )
        val result = kotlinx.coroutines.runBlocking { GatewayAuthClient.refreshCredentials(creds) }
        assertEquals("new-token", result?.accessToken)
    }
}
