package dev.flow.dictation

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Today's request quota, as the web dashboard shows it. [limit] is null for plans without a daily cap. */
data class QuotaInfo(val plan: String, val used: Long, val limit: Long?, val resetInSeconds: Long?) {
    val fraction: Float get() = if (limit == null || limit <= 0) 0f else (used.toFloat() / limit).coerceIn(0f, 1f)
    val remaining: Long? get() = limit?.let { (it - used).coerceAtLeast(0) }
}

/** One product's usage over the last 30 days (Flow, Dictation, Web, Interview). */
data class ServiceUsage(val label: String, val requests: Long, val today: Long, val failed: Long, val tokens: Long, val countLabel: String = "attempts")

/** Everything the Home and Usage pages draw. Any part can be missing when its request failed. */
data class DashboardData(
    val quota: QuotaInfo?,
    val services: List<ServiceUsage>?,
    val month: UsageSummaryResponse?,
    val events: List<UsageEventItem>?,
    val week: UsageWeek,
    val stale: Set<DashboardFeed> = emptySet(),
    val monthJustStarted: Boolean = false,
    val monthStartsAt: Instant? = null,
)

enum class DashboardFeed { QUOTA, SERVICES, MONTH, HISTORY }

internal fun DashboardData.withCachedUnavailable(cached: DashboardData?): DashboardData {
    if (cached == null) return this
    val stale = mutableSetOf<DashboardFeed>()
    if (quota == null && cached.quota != null) stale.add(DashboardFeed.QUOTA)
    if (services == null && cached.services != null) stale.add(DashboardFeed.SERVICES)
    val cachedMonth = cached.month.takeIf { !monthJustStarted && monthStartsAt == cached.monthStartsAt }
    if (month == null && cachedMonth != null) stale.add(DashboardFeed.MONTH)
    if (events == null && cached.events != null) stale.add(DashboardFeed.HISTORY)
    return copy(
        quota = quota ?: cached.quota,
        services = services ?: cached.services,
        month = month ?: cachedMonth,
        events = events ?: cached.events,
        week = if (DashboardFeed.HISTORY in stale) cached.week else week,
        stale = stale,
    )
}

data class UsageWeek(val events: List<UsageEventItem>?, val days: List<Pair<LocalDate, Int>>, val complete: Boolean)

internal class DashboardRefreshSequence {
    private var generation = 0L
    fun begin() = ++generation
    fun accepts(request: Long, requestedInstallation: String, currentInstallation: String): Boolean =
        request == generation && requestedInstallation == currentInstallation
}

internal data class ReportedTokens(val input: Long?, val output: Long?, val total: Long?) {
    val known get() = input != null || output != null || total != null
}
internal data class TokenCoverage(val observed: ReportedTokens, val estimated: ReportedTokens, val missing: Long?) {
    val known get() = observed.known || estimated.known
    val partial get() = known && (missing ?: 0) > 0
}

internal fun UsageSummaryResponse.tokenCoverage(): TokenCoverage {
    fun tokens(bucket: UsageBucket) = with(bucket.counters) {
        ReportedTokens(get("input_tokens")?.takeIf { it >= 0 }, get("output_tokens")?.takeIf { it >= 0 },
            get("total_tokens")?.takeIf { it >= 0 })
    }
    return TokenCoverage(tokens(observed), tokens(estimated), missingEventCount.takeIf { missingBreakdownAvailable })
}

/** Parsing and arithmetic behind the dashboard. Pure, so it is covered by unit tests. */
internal object DashboardLogic {
    @Suppress("UNCHECKED_CAST")
    private fun asMap(value: Any?): Map<String, Any?>? = value as? Map<String, Any?>
    private fun Map<String, Any?>.num(key: String): Long? = (this[key] as? Number)?.toLong()

    fun parseQuota(raw: String): QuotaInfo? {
        val o = SimpleJson.parseObject(raw) ?: return null
        if (!o.containsKey("limit") || (o["limit"] != null && o.num("limit")?.takeIf { it >= 0 } == null)) return null
        return QuotaInfo(
            plan = (o["plan"] as? String)?.takeIf { it.isNotBlank() } ?: return null,
            used = o.num("used_today")?.takeIf { it >= 0 } ?: return null,
            limit = o.num("limit"),
            resetInSeconds = o.num("reset_in_seconds"),
        )
    }

    fun parseServices(raw: String): List<ServiceUsage>? {
        val o = SimpleJson.parseObject(raw) ?: return null
        val list = o["services"] as? List<*> ?: return null
        return list.map { entry ->
            val s = asMap(entry) ?: return null
            ServiceUsage(
                label = (s["label"] as? String) ?: (s["service"] as? String) ?: return null,
                requests = s.num("requests_window")?.takeIf { it >= 0 } ?: return null,
                countLabel = if (s["quota_scope"] == "daily_account" || s["service"] == "legacy") "requests" else "attempts",
                today = s.num("requests_today") ?: 0L,
                failed = s.num("failed") ?: 0L,
                tokens = (s.num("observed_tokens") ?: 0L) + (s.num("estimated_tokens") ?: 0L),
            )
        }
    }

    /** Requests per local day for the last [days] days, oldest first, with zero for quiet days. */
    fun dailyCounts(events: List<UsageEventItem>, days: Int, now: Instant, zone: ZoneId): List<Pair<LocalDate, Int>> {
        val today = now.atZone(zone).toLocalDate()
        val counts = HashMap<LocalDate, Int>()
        for (event in events) {
            val day = runCatching { Instant.parse(event.occurredAt).atZone(zone).toLocalDate() }.getOrNull() ?: continue
            counts.merge(day, 1, Int::plus)
        }
        return (days - 1 downTo 0).map { back -> today.minusDays(back.toLong()).let { it to (counts[it] ?: 0) } }
    }

    /** Percent of requests that succeeded, or null with no requests. */
    fun successPercent(events: List<UsageEventItem>): Int? {
        if (events.isEmpty()) return null
        return (events.count { it.status.equals("SUCCEEDED", ignoreCase = true) } * 100.0 / events.size).toInt()
    }

    fun operationLabel(operation: String): String = when (operation) {
        GatewayProtocol.OPERATION_LIVE -> "Dictation"
        GatewayProtocol.OPERATION_CLEANUP -> "Cleanup"
        GatewayProtocol.OPERATION_ASK -> "Ask"
        GatewayProtocol.OPERATION_COMMAND -> "Voice edit"
        else -> operation.replace('_', ' ').replaceFirstChar(Char::uppercase)
    }

    /** "1.2K", "3.4M": short numbers for tiles. */
    fun compact(n: Long): String = when {
        n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
        n >= 10_000 -> "${n / 1_000}K"
        n >= 1_000 -> "%.1fK".format(n / 1_000.0)
        else -> n.toString()
    }

    /** "Resets in 5h 12m", or null when the server did not say. */
    fun resetText(seconds: Long?): String? {
        if (seconds == null || seconds < 0) return null
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        return "Resets in " + if (h > 0) "${h}h ${m}m" else "${maxOf(m, 1)}m"
    }

    /** "12 Mar, 14:05" in the phone's zone for an ISO time, or the raw text when it is not one. */
    fun timeText(iso: String, zone: ZoneId): String = runCatching {
        val t = Instant.parse(iso).atZone(zone)
        "%02d %s, %02d:%02d".format(t.dayOfMonth, t.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH), t.hour, t.minute)
    }.getOrDefault(iso.replace('T', ' ').take(16))

    private suspend fun readUsageWeek(credentials: GatewayCredentials, now: Instant, zone: ZoneId): UsageWeek {
        val cutoff = now.atZone(zone).toLocalDate().minusDays(6).atStartOfDay(zone).toInstant()
        val included = LinkedHashMap<String, UsageEventItem>()
        val seenCursors = HashSet<String>()
        var latest: List<UsageEventItem>? = null
        var cursor: String? = null
        var badTimestamp = false
        fun result(complete: Boolean) = UsageWeek(latest, dailyCounts(included.values.toList(), 7, now, zone), complete && !badTimestamp)
        fun isSameInstallation() = credentials.tokenProvider?.invoke() != null || credentials.tokenProvider == null
        repeat(5) { pageIndex ->
            if (!isSameInstallation()) return UsageWeek(null, emptyList(), false)
            val page = try { GatewayAuthClient.fetchUsageEvents(credentials, limit = 100, cursor = cursor) }
            catch (_: IOException) { return result(false) }
            if (!isSameInstallation()) return UsageWeek(null, emptyList(), false)
            if (pageIndex == 0) latest = page.events
            var reachedCutoff = false
            for ((index, event) in page.events.withIndex()) {
                val instant = runCatching { Instant.parse(event.occurredAt) }.getOrNull()
                if (instant == null) { badTimestamp = true; continue }
                if (instant < cutoff) reachedCutoff = true
                else if (instant <= now) included.putIfAbsent(event.eventId.ifBlank { "$pageIndex:$index" }, event)
            }
            val next = page.nextCursor
            if (reachedCutoff || next == null) return result(true)
            if (!seenCursors.add(next)) return result(false)
            cursor = next
        }
        return result(false)
    }

    fun monthStart(now: Instant, zone: ZoneId): Instant =
        now.atZone(zone).toLocalDate().withDayOfMonth(1).atStartOfDay(zone).toInstant()

    suspend fun load(credentials: GatewayCredentials, now: Instant = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS), zone: ZoneId = ZoneId.systemDefault()): DashboardData = coroutineScope {
        suspend fun get(path: String, query: String = ""): String? = try {
            val r = GatewayAuthClient.executeAuthorizedGet(credentials, GatewayProtocol.httpUrl(credentials.baseUrl, path) + query, timeoutMs = 10_000)
            if (r.code in 200..299) r.body else null
        } catch (_: IOException) { null }

        // Both local calendar ranges use the same clock and zone; UTC ISO is only the wire format.
        val start = monthStart(now, zone)
        val monthJustStarted = !start.isBefore(now)

        // The reads are independent. Cancel them together when the dashboard closes.
        val serviceRead = async { get("/v1/usage/services", "?days=30")?.let(::parseServices) }
        val quotaRead = async { get("/v1/quota")?.let(::parseQuota) }
        val eventRead = async { readUsageWeek(credentials, now, zone) }
        val month = if (monthJustStarted) null else try {
            GatewayAuthClient.fetchUsageSummary(credentials, start.toString(), now.toString())
        } catch (_: IOException) {
            null
        }
        val services = serviceRead.await()
        DashboardData(quotaRead.await(), services, month, eventRead.await().events, eventRead.await(), monthJustStarted = monthJustStarted, monthStartsAt = start)
    }
}

/** A ring that fills as today's quota is used. Green, then amber, then red as it runs out. */
class QuotaRingView(context: Context) : View(context) {
    var fraction = 0f
        set(value) { field = value.coerceIn(0f, 1f); invalidate() }
    var big = ""
        set(value) { field = value; invalidate() }
    var small = ""
        set(value) { field = value; invalidate() }

    private val density = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 12 * density; color = context.getColor(R.color.ds_secondary)
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 12 * density }
    private val bigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_foreground); textSize = 30 * density; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER
    }
    private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_muted_foreground); textSize = 12 * density; textAlign = Paint.Align.CENTER
    }
    private val box = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = (150 * density).toInt()
        setMeasuredDimension(resolveSize(size, widthMeasureSpec), resolveSize(size, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val pad = arc.strokeWidth / 2 + 2 * density
        val side = minOf(width, height) - 2 * pad
        val left = (width - side) / 2
        val top = (height - side) / 2
        box.set(left, top, left + side, top + side)
        canvas.drawArc(box, 0f, 360f, false, track)
        arc.color = context.getColor(when {
            fraction >= 0.9f -> R.color.ds_destructive
            fraction >= 0.7f -> R.color.ds_warning
            else -> R.color.ds_primary
        })
        if (fraction > 0f) canvas.drawArc(box, -90f, 360f * fraction, false, arc)
        canvas.drawText(big, width / 2f, height / 2f + bigPaint.textSize * 0.15f, bigPaint)
        canvas.drawText(small, width / 2f, height / 2f + bigPaint.textSize * 0.15f + 20 * density, smallPaint)
    }
}

/** Small vertical bars, one per day, with the count above and the weekday below. */
class DayBarsView(context: Context) : View(context) {
    private var values: List<Int> = emptyList()
    private var names: List<String> = emptyList()
    private val density = resources.displayMetrics.density
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ds_primary) }
    private val past = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ds_primary); alpha = 120 }
    private val today = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_foreground); textSize = 11 * density; textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD
    }
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ds_secondary) }
    private val value = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_foreground); textSize = 11 * density; textAlign = Paint.Align.CENTER
    }
    private val name = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_muted_foreground); textSize = 11 * density; textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    fun set(data: List<Pair<LocalDate, Int>>) {
        values = data.map { it.second }
        names = data.map { it.first.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH).take(3) }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((300 * density).toInt(), widthMeasureSpec), (150 * density).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        if (values.isEmpty()) return
        val top = 18 * density
        val bottom = height - 22 * density
        val slot = width.toFloat() / values.size
        val barWidth = slot * 0.5f
        val peak = (values.maxOrNull() ?: 0).coerceAtLeast(1)
        canvas.drawRect(0f, bottom, width.toFloat(), bottom + density, empty)
        values.forEachIndexed { i, v ->
            val cx = slot * i + slot / 2
            val isToday = i == values.lastIndex
            val h = if (v == 0) 3 * density else maxOf((bottom - top) * v / peak, 6 * density)
            rect.set(cx - barWidth / 2, bottom - h, cx + barWidth / 2, bottom)
            // Today stands out, earlier days are quieter, and a day with no requests is only a stub.
            canvas.drawRoundRect(rect, 6 * density, 6 * density, if (v == 0) empty else if (isToday) bar else past)
            if (v > 0) canvas.drawText(v.toString(), cx, bottom - h - 5 * density, value)
            canvas.drawText(if (isToday) "Today" else names[i], cx, height - 5 * density, if (isToday) today else name)
        }
    }
}

/** A thin rounded progress bar. */
class MeterBarView(context: Context) : View(context) {
    var fraction = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }
    var tint: Int = context.getColor(R.color.ds_primary)
        set(v) { field = v; invalidate() }
    private val density = resources.displayMetrics.density
    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ds_secondary) }
    private val front = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(resolveSize((100 * density).toInt(), widthMeasureSpec), (8 * density).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        rect.set(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, r, r, back)
        if (fraction > 0f) {
            front.color = tint
            rect.set(0f, 0f, maxOf(width * fraction, height.toFloat()), height.toFloat())
            canvas.drawRoundRect(rect, r, r, front)
        }
    }
}
