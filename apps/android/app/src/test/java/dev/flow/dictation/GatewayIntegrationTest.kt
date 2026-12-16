package dev.flow.dictation

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.measureNanoTime

class GatewayIntegrationTest {
    // Optional smoke run against the local backend with a seeded dictation installation.
    @Test fun localBackendDictation() = runBlocking {
        val base = System.getenv("AIMAGIC_LOCAL_TEST_URL").orEmpty()
        org.junit.Assume.assumeTrue(base.isNotEmpty())
        require(base.matches(Regex("http://127[.]0[.]0[.]1:[0-9]+")))
        val credentials = GatewayCredentials(base, requireNotNull(System.getenv("AIMAGIC_TEST_TOKEN")), "local-test")
        assertTrue(testGatewayConnection(credentials) {}.contains("Cleanup"))
        assertTrue(GeminiEditor(credentials).edit("Clean punctuation.", "ping", timeoutMs = 10_000).isNotBlank())
        val dashboard = DashboardLogic.load(credentials)
        assertTrue(dashboard.services?.isNotEmpty() == true && dashboard.quota != null && dashboard.month != null)
    }

    private val fixtures = mapOf(
        "/v1/usage/services" to """{"services":[{"service":"dictation","label":"Dictation","requests_today":3,"requests_window":3}]}""",
        "/v1/quota" to """{"plan":"free","used_today":1,"limit":50,"reset_in_seconds":1000}""",
        "/v1/ai/usage" to """{"observed":{"event_count":4,"counters":{"total_tokens":20}}}""",
        "/v1/ai/usage/events" to """{"events":[{"operation":"dictation_cleanup","status":"SUCCEEDED"}]}""",
    )

    private fun dashboardReply(request: RecordedRequest): MockResponse {
        val url = requireNotNull(request.requestUrl)
        if (request.method != "GET" || request.getHeader("Authorization") != "Bearer access") {
            return MockResponse().setResponseCode(401)
        }
        val body = fixtures[url.encodedPath] ?: return MockResponse().setResponseCode(404)
        return MockResponse().setBody(body)
    }

    @Test fun dashboardReadsAllFourRoutes() = runBlocking {
        MockWebServer().use { server ->
            val benchmark = System.getenv("FLOW_DASHBOARD_BENCH") == "1"
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = dashboardReply(request)
                    .setHeadersDelay(if (benchmark) 20 else 0, TimeUnit.MILLISECONDS)
            }
            val credentials = GatewayCredentials(server.url("/").toString(), "access", "installation")
            suspend fun load() {
                val data = DashboardLogic.load(credentials)
                assertEquals(1L, data.quota?.used)
                assertEquals(49L, data.quota?.remaining)
                assertEquals("Dictation", data.services!!.single().label)
                assertEquals(4L, data.month?.observed?.eventCount)
                assertEquals("dictation_cleanup", data.events!!.single().operation)
            }
            load()
            assertEquals(4, server.requestCount)
            val urls = List(4) { server.takeRequest().requestUrl!! }
            assertEquals(fixtures.keys, urls.map { it.encodedPath }.toSet())
            assertEquals("30", urls.first { it.encodedPath == "/v1/usage/services" }.queryParameter("days"))
            assertEquals("100", urls.first { it.encodedPath == "/v1/ai/usage/events" }.queryParameter("limit"))
            if (benchmark) {
                suspend fun sample(name: String, task: suspend () -> Unit) {
                    repeat(3) { task() }
                    val ms = List(30) { measureNanoTime { task() } / 1_000_000.0 }.sorted()
                    println("FLOW_DASHBOARD_BENCH $name p50=${ms[14]} p95=${ms[28]}")
                }
                for (url in urls.sortedBy { it.encodedPath }) {
                    sample(url.encodedPath) {
                        assertEquals(200, GatewayAuthClient.executeAuthorizedGet(credentials, url.toString(), 10_000).code)
                    }
                }
                sample("dashboard") { load() }
            }
        }
    }

    @Test fun monthSummaryUsesLocalBoundaryAndNeverQueriesFuture() = runBlocking {
        MockWebServer().use { server ->
            val queries = java.util.concurrent.ConcurrentLinkedQueue<okhttp3.HttpUrl>()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath == "/v1/ai/usage") queries.add(requireNotNull(request.requestUrl))
                    return dashboardReply(request)
                }
            }
            val credentials = GatewayCredentials(server.url("/").toString(), "access", "installation")
            val kolkata = java.time.ZoneId.of("Asia/Kolkata")
            val atMidnight = java.time.Instant.parse("2026-11-30T18:30:00Z")
            val atStart = DashboardLogic.load(credentials, atMidnight, kolkata)
            assertTrue(atStart.monthJustStarted)
            assertEquals(null, atStart.month)
            assertTrue(queries.isEmpty())
            DashboardLogic.load(credentials, atMidnight.plusMillis(1), kolkata)
            val india = queries.remove()
            assertEquals("2026-11-30T18:30:00Z", india.queryParameter("from"))
            assertEquals("2026-11-30T18:30:00.001Z", india.queryParameter("to"))
            val beforeNov = java.time.Instant.parse("2026-10-31T22:59:59Z")
            DashboardLogic.load(credentials, beforeNov, java.time.ZoneId.of("Europe/Berlin"))
            val berlin = queries.remove()
            assertEquals("2026-09-30T22:00:00Z", berlin.queryParameter("from"))
            assertEquals(beforeNov.toString(), berlin.queryParameter("to"))
            val elapsed = java.time.Duration.between(java.time.Instant.parse(berlin.queryParameter("from")), beforeNov)
            assertTrue(elapsed > java.time.Duration.ofDays(31))
            assertTrue(elapsed < java.time.Duration.ofDays(32))
        }
    }

    @Test fun dashboardFollowsAuthorizedCursorUntilLocalCutoff() = runBlocking {
        MockWebServer().use { server ->
            val pageReads = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath != "/v1/ai/usage/events") return dashboardReply(request)
                    assertEquals("Bearer access", request.getHeader("Authorization"))
                    pageReads.incrementAndGet()
                    val cursor = request.requestUrl?.queryParameter("cursor")
                    val sameDay = (1..100).joinToString(",") { """{"event_id":"recent$it","occurred_at":"2026-12-14T22:00:00Z"}""" }
                    return when (cursor) {
                        null -> MockResponse().setBody("""{"events":[$sameDay],"next_cursor":"page2"}""")
                        "page2" -> MockResponse().setBody("""{"events":[{"event_id":"cutoff","occurred_at":"2026-12-08T18:30:00Z"},{"event_id":"before","occurred_at":"2026-12-08T18:29:59Z"}],"next_cursor":"tooOld"}""")
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            val credentials = GatewayCredentials(server.url("/").toString(), "access", "installation")
            val week = DashboardLogic.load(credentials, java.time.Instant.parse("2026-12-15T00:00:00Z"), java.time.ZoneId.of("Asia/Kolkata"))
            assertEquals(2, pageReads.get())
            assertEquals(100, week.events!!.size)
            assertEquals(101, week.week.days.sumOf { it.second })
            assertEquals(1, week.week.days.first().second)
            assertTrue(week.week.complete)
        }
    }

    @Test fun loginAndDictateThenSignOut() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/").toString()
            server.enqueue(MockResponse().setBody("""{"message":"OTP sent"}"""))
            server.enqueue(MockResponse().setBody("""{"token":"legacy"}"""))
            server.enqueue(MockResponse().setBody("""{"installation_id":"installation","product":"dictation","access_token":"access","refresh_token":"refresh"}"""))
            server.enqueue(MockResponse().setBody("""{"text":"Test."}"""))
            server.enqueue(MockResponse().setBody("""{"audio":"V0FWRQ=="}"""))
            server.enqueue(MockResponse().setBody("""{"logged_out":true}"""))
            GatewayAuthClient.requestOtp(url, "person@example.test")
            val session = GatewayAuthClient.verifyOtpAndLogin(url, "person@example.test", "123456")
            val editor = GeminiEditor(GatewayCredentials(url, session.accessToken, session.installationId))
            assertEquals("Test.", editor.edit("Clean this", "test"))
            assertEquals("WAVE", editor.speakAudio("Test.").decodeToString())
            assertTrue(GatewayAuthClient.logout(url, session.refreshToken, session.installationId).loggedOut)
            fun post(path: String, auth: String? = null): RecordedRequest {
                val req = server.takeRequest()
                assertEquals("POST", req.method)
                assertEquals(path, req.path)
                assertEquals(auth, req.getHeader("Authorization"))
                return req
            }
            post("/auth/login")
            assertEquals("dictation", SimpleJson.parseObject(post("/auth/verify").body.readUtf8())?.get("client"))
            val install = post("/auth/v2/installations/session", "Bearer legacy")
            assertEquals("android", SimpleJson.parseObject(install.body.readUtf8())?.get("platform"))
            for (operation in listOf("generate" to "dictation_cleanup", "speak" to "dictation_speak")) {
                val req = post("/v1/ai/${operation.first}", "Bearer access")
                assertTrue(!req.getHeader("Idempotency-Key").isNullOrBlank())
                assertEquals(operation.second, SimpleJson.parseObject(req.body.readUtf8())?.get("operation"))
            }
            post("/auth/v2/installations/logout")
            Unit
        }
    }

    @Test fun fourExpiredReadsRotateOneRefreshToken() = runBlocking {
        MockWebServer().use { server ->
            val refreshes = AtomicInteger()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != "/auth/v2/installations/refresh") return dashboardReply(request)
                    refreshes.incrementAndGet()
                    return MockResponse().setBody("""{"installation_id":"installation","access_token":"access","refresh_token":"rotated"}""")
                }
            }
            var current = "expired"
            val auth = GatewayCredentials(server.url("/").toString(), current, "installation", "refresh",
                tokenProvider = { current }, onTokensRefreshed = { current = it.accessToken })
            val data = DashboardLogic.load(auth)
            assertEquals(1L, data.quota?.used)
                assertEquals(49L, data.quota?.remaining)
            assertEquals(4L, data.month?.totalEvents)
            assertEquals(1, refreshes.get())
        }
    }

    @Test fun dashboardPreservesPartialDataAndDoesNotRepeatFailedSummary() = runBlocking {
        MockWebServer().use { server ->
            val credentials = GatewayCredentials(server.url("/").toString(), "access", "installation")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    if (request.path == "/v1/quota") dashboardReply(request)
                    else MockResponse().setResponseCode(503)
            }
            assertEquals(1L, DashboardLogic.load(credentials).quota?.used)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(503)
            }
            val unavailable = DashboardLogic.load(credentials)
            assertEquals(null, unavailable.events)
            assertEquals(null, unavailable.services)
            assertEquals(null, unavailable.month)
            assertEquals(null, unavailable.quota)
            assertEquals(8, server.requestCount)
        }
    }

    @Test fun validEmptyAndMalformedFeedsAreDistinct() = runBlocking {
        MockWebServer().use { server ->
            val credentials = GatewayCredentials(server.url("/").toString(), "access", "installation")
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.requestUrl?.encodedPath) {
                    "/v1/usage/services" -> MockResponse().setBody("""{"services":[]}""")
                    "/v1/ai/usage/events", "/v1/quota" -> MockResponse().setBody("{}")
                    else -> MockResponse().setBody("""{"observed":{"event_count":0}}""")
                }
            }
            val data = DashboardLogic.load(credentials)
            assertEquals(emptyList<ServiceUsage>(), data.services)
            assertEquals(0L, data.month?.totalEvents)
            assertEquals(null, data.events)
            assertEquals(null, data.quota)
        }
    }

    @Test fun disconnectAfterHeadersCompletesTheSuspendedRead() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"events":[]}""")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            val credentials = GatewayCredentials(server.url("/").toString(), "access", "installation")
            val failure = runCatching { withTimeout(3_000) { GatewayAuthClient.fetchUsageEvents(credentials) } }.exceptionOrNull()
            assertTrue("Expected an I/O error, got $failure", failure is IOException)
        }
    }
}
