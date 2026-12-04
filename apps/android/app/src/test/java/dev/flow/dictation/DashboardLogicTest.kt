package dev.flow.dictation

import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DashboardLogicTest {
    private fun event(at: String, status: String = "SUCCEEDED", op: String = "dictation_live") =
        UsageEventItem("e", "r", op, status, at, 120, 0, null)

    @Test
    fun quotaWithLimitReportsFractionAndRemaining() {
        val q = DashboardLogic.parseQuota("""{"plan":"free","used_today":50,"limit":200,"remaining":150,"reset_in_seconds":4000}""")!!
        assertEquals("free", q.plan)
        assertEquals(0.25f, q.fraction)
        assertEquals(150L, q.remaining)
        assertEquals(4000L, q.resetInSeconds)
    }

    @Test
    fun appRequestsCountTowardsTodaysQuota() {
        val quota = QuotaInfo("premium", used = 0, limit = 1000, resetInSeconds = 86_400)
        val services = listOf(ServiceUsage("Dictation", 9, 3, 0, 0), ServiceUsage("Flow", 4, 2, 0, 0))
        assertEquals(5L, DashboardLogic.withGatewayUse(quota, services).used)
        // The older web API count wins when it is larger.
        assertEquals(7L, DashboardLogic.withGatewayUse(quota.copy(used = 7), services).used)
    }

    @Test
    fun quotaWithoutLimitIsUnlimited() {
        val q = DashboardLogic.parseQuota("""{"plan":"owner","used_today":0,"limit":null,"remaining":null,"reset_in_seconds":null}""")!!
        assertNull(q.limit)
        assertNull(q.remaining)
        assertEquals(0f, q.fraction)
    }

    @Test
    fun overQuotaFractionStopsAtOne() {
        assertEquals(1f, QuotaInfo("free", 300, 200, null).fraction)
    }

    @Test
    fun servicesAreParsedWithTokens() {
        val raw = """{"days":30,"services":[{"service":"dictation","label":"Dictation","requests_window":12,"requests_today":3,
            "failed":1,"observed_tokens":100,"estimated_tokens":20},{"service":"web"}]}"""
        val list = DashboardLogic.parseServices(raw)
        assertEquals(2, list.size)
        assertEquals(ServiceUsage("Dictation", 12, 3, 1, 120), list[0])
        assertEquals("web", list[1].label)
        assertEquals(0L, list[1].requests)
    }

    @Test
    fun badJsonGivesNothing() {
        assertNull(DashboardLogic.parseQuota("not json"))
        assertEquals(emptyList<ServiceUsage>(), DashboardLogic.parseServices("not json"))
    }

    @Test
    fun dailyCountsFillQuietDaysAndKeepOrder() {
        val now = Instant.parse("2026-12-03T10:00:00Z")
        val events = listOf(
            event("2026-12-03T09:00:00Z"), event("2026-12-03T01:00:00Z"), event("2026-12-01T23:59:00Z"),
            event("2026-11-20T00:00:00Z"), event("garbage"),
        )
        val days = DashboardLogic.dailyCounts(events, 4, now, ZoneOffset.UTC)
        assertEquals(listOf(0, 1, 0, 2), days.map { it.second })
        assertEquals("2026-12-03", days.last().first.toString())
        assertEquals("2026-11-30", days.first().first.toString())
    }

    @Test
    fun successPercentCountsSucceededOnly() {
        assertNull(DashboardLogic.successPercent(emptyList()))
        val events = listOf(event("x"), event("x"), event("x", "FAILED"), event("x", "CANCELLED"))
        assertEquals(50, DashboardLogic.successPercent(events))
    }

    @Test
    fun labelsAndNumbersAreShort() {
        assertEquals("Dictation", DashboardLogic.operationLabel("dictation_live"))
        assertEquals("Ask", DashboardLogic.operationLabel("dictation_ask"))
        assertEquals("Some thing", DashboardLogic.operationLabel("some_thing"))
        assertEquals("999", DashboardLogic.compact(999))
        assertEquals("1.5K", DashboardLogic.compact(1_500))
        assertEquals("25K", DashboardLogic.compact(25_000))
        assertEquals("2.5M", DashboardLogic.compact(2_500_000))
    }

    @Test
    fun resetTextUsesHoursAndMinutes() {
        assertNull(DashboardLogic.resetText(null))
        assertEquals("Resets in 5h 12m", DashboardLogic.resetText(5 * 3600L + 12 * 60))
        assertEquals("Resets in 1m", DashboardLogic.resetText(10))
    }

    @Test
    fun timeTextFormatsInTheGivenZone() {
        assertEquals("03 Dec, 14:05", DashboardLogic.timeText("2026-12-03T14:05:30Z", ZoneOffset.UTC))
    }
}
