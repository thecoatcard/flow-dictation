package dev.flow.dictation

import java.io.IOException
import java.net.URLEncoder

/** Credentials and endpoint for the AiMagicBackend gateway under `/v1/ai`. Never placed in URLs. */
data class GatewayCredentials(
    val baseUrl: String,
    val accessToken: String,
    val installationId: String,
    val refreshToken: String? = null,
    val tokenProvider: (() -> String?)? = null,
    val onTokensRefreshed: ((InstallationSessionResponse) -> Unit)? = null,
)

data class AuthUser(
    val email: String,
    val role: String = "",
    val plan: String = "",
)

data class OtpLoginResponse(
    val message: String? = null,
)

data class OtpVerifyResponse(
    val token: String,
    val user: AuthUser,
)

data class InstallationSessionResponse(
    val installationId: String,
    val product: String,
    val accessToken: String,
    val accessExpiresIn: Long,
    val refreshToken: String,
    val refreshExpiresAt: String? = null,
    val user: AuthUser? = null,
)

data class LogoutResponse(
    val loggedOut: Boolean,
)

data class UsageBucket(
    val eventCount: Long = 0L,
    val counters: Map<String, Long> = emptyMap(),
) {
    val inputTokens: Long get() = counters["input_tokens"] ?: 0L
    val outputTokens: Long get() = counters["output_tokens"] ?: 0L
    val totalTokens: Long get() = counters["total_tokens"] ?: (inputTokens + outputTokens)
    val audioInputDurationMs: Long get() = counters["audio_input_duration_ms"] ?: 0L
}

data class RequestOutcomes(val succeeded: Long, val failed: Long, val cancelled: Long, val unresolved: Long) {
    val successPercent: Int? get() {
        val completed = succeeded.toDouble() + failed
        return if (completed == 0.0) null else (100.0 * succeeded / completed).toInt()
    }
}

data class UsageSummaryResponse(
    val from: String,
    val to: String,
    val observed: UsageBucket,
    val estimated: UsageBucket,
    val missingEventCount: Long,
    val requestCount: Long? = null,
    val attemptCount: Long? = null,
    val requestOutcomes: RequestOutcomes? = null,
    val missingBreakdownAvailable: Boolean = true,
) {
    val totalEvents: Long get() = attemptCount ?: (observed.eventCount + estimated.eventCount + missingEventCount)
}

data class UsageEventMetrics(
    val source: String,
    val counters: Map<String, Long>,
) {
    val inputTokens: Long get() = counters["input_tokens"] ?: 0L
    val outputTokens: Long get() = counters["output_tokens"] ?: 0L
    val totalTokens: Long get() = counters["total_tokens"] ?: (inputTokens + outputTokens)
    val audioInputDurationMs: Long get() = counters["audio_input_duration_ms"] ?: 0L
}

data class UsageEventItem(
    val eventId: String,
    val requestId: String,
    val operation: String,
    val status: String,
    val occurredAt: String,
    val latencyMs: Long?,
    val retries: Long,
    val usage: UsageEventMetrics?,
)

data class UsageEventsResponse(
    val events: List<UsageEventItem>,
    val nextCursor: String? = null,
)

data class GenerateResponse(
    val requestId: String,
    val modelUsed: String,
    val text: String,
)

data class GatewayStatusResponse(
    val status: String,
    val message: String? = null,
)

data class LiveLimits(
    val maxSessionMs: Long = 0L,
    val maxAudioFrameBytes: Int = DEFAULT_MAX_AUDIO_FRAME_BYTES,
    val maxMessageBytes: Int = 262_144,
    val maxFramesPerSecond: Int = 100,
) {
    companion object {
        const val DEFAULT_MAX_AUDIO_FRAME_BYTES = 65_536
    }
}

data class LiveSessionTicket(
    val sessionId: String,
    val ticket: String,
    val connectPath: String,
    val subprotocol: String,
    val limits: LiveLimits,
)

sealed interface LiveServerFrame {
    data class Ready(
        val sessionId: String,
        val expiresAt: String?,
        val authExpiresAt: String?,
        val limits: LiveLimits,
        /** Extra abilities of this session. "cleanup" means the gateway can clean the final transcript itself. */
        val features: Set<String> = emptySet(),
    ) : LiveServerFrame

    data class Transcript(val role: String, val text: String, val final: Boolean) : LiveServerFrame
    data class Text(val text: String) : LiveServerFrame
    data object TurnComplete : LiveServerFrame
    /** The gateway began cleaning the final transcript. */
    data object CleanupStarted : LiveServerFrame
    /** The gateway's cleaned text for [source], or null when it could not produce one. */
    data class Cleaned(val source: String, val text: String?) : LiveServerFrame
    data object Interrupted : LiveServerFrame
    data class AuthExpiring(val expiresAt: String?, val graceMs: Long) : LiveServerFrame
    data class AuthExtended(val expiresAt: String?) : LiveServerFrame
    data class Warning(val code: String) : LiveServerFrame
    data class Closing(val code: String, val message: String, val closeCode: Int) : LiveServerFrame
    data class Pong(val id: String?) : LiveServerFrame
    data class Unknown(val type: String) : LiveServerFrame
}

/**
 * Pure Kotlin builder/parser for the AiMagicBackend `/v1/ai` HTTP and `aimagic-live.v1` WebSocket protocol.
 * Kept free of Android framework imports so it is directly testable in JVM unit tests.
 */
object GatewayProtocol {
    const val OPERATION_CLEANUP = "dictation_cleanup"
    const val OPERATION_ASK = "dictation_ask"
    const val OPERATION_COMMAND = "dictation_command"
    const val OPERATION_LIVE = "dictation_live"
    const val OPERATION_SPEAK = "dictation_speak"

    const val MODEL_TEXT_FAST = "text_fast"
    const val MODEL_LIVE_STT = "live_stt"
    const val MODEL_TTS = "tts_default"

    const val TOOL_GOOGLE_SEARCH = "google_search"

    const val LIVE_SUBPROTOCOL = "aimagic-live.v1"
    const val GENERATE_PATH = "/v1/ai/generate"
    const val SPEAK_PATH = "/v1/ai/speak"
    const val STATUS_PATH = "/v1/ai/status"
    const val LIVE_SESSIONS_PATH = "/v1/ai/live/sessions"
    const val LIVE_CONNECT_PATH = "/v1/ai/live/connect"

    const val AUTH_LOGIN_PATH = "/auth/login"
    const val AUTH_VERIFY_PATH = "/auth/verify"
    const val AUTH_INSTALLATIONS_SESSION_PATH = "/auth/v2/installations/session"
    const val AUTH_INSTALLATIONS_REFRESH_PATH = "/auth/v2/installations/refresh"
    const val AUTH_INSTALLATIONS_LOGOUT_PATH = "/auth/v2/installations/logout"
    const val USAGE_SUMMARY_PATH = "/v1/ai/usage"
    const val USAGE_EVENTS_PATH = "/v1/ai/usage/events"

    const val PRODUCT_DICTATION = "dictation"
    const val PLATFORM_ANDROID = "android"

    fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        require(trimmed.startsWith("https://") || trimmed.startsWith("http://")) {
            "Gateway URL must start with https:// or http://."
        }
        require(!trimmed.contains('?') && !trimmed.contains('#')) {
            "Gateway URL must not contain query parameters or fragments."
        }
        val hostPart = trimmed.substringAfter("://")
        require(hostPart.isNotBlank() && !hostPart.startsWith("/")) {
            "Gateway URL must include a host."
        }
        return trimmed
    }

    fun httpUrl(baseUrl: String, path: String): String {
        val base = normalizeBaseUrl(baseUrl)
        val cleanPath = normalizePath(path)
        return "$base$cleanPath"
    }

    fun usageSummaryUrl(baseUrl: String, fromIso: String, toIso: String): String {
        val from = fromIso.trim()
        val to = toIso.trim()
        require(from.isNotEmpty() && to.isNotEmpty()) { "Usage window start and end timestamps are required." }
        val base = httpUrl(baseUrl, USAGE_SUMMARY_PATH)
        return "$base?from=${encodeQuery(from)}&to=${encodeQuery(to)}"
    }

    fun usageEventsUrl(baseUrl: String, limit: Int = 20, cursor: String? = null): String {
        val bounded = limit.coerceIn(1, 100)
        val base = httpUrl(baseUrl, USAGE_EVENTS_PATH)
        val cleanCursor = cursor?.trim()?.takeIf(String::isNotEmpty)
        return if (cleanCursor != null) {
            "$base?limit=$bounded&cursor=${encodeQuery(cleanCursor)}"
        } else {
            "$base?limit=$bounded"
        }
    }

    fun liveSessionUrl(baseUrl: String, sessionId: String): String {
        val cleanId = sessionId.trim()
        require(cleanId.matches(Regex("^[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$"))) {
            "A valid live session ID is required."
        }
        return httpUrl(baseUrl, "$LIVE_SESSIONS_PATH/$cleanId")
    }

    private fun encodeQuery(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun wsConnectUrl(baseUrl: String, connectPath: String = LIVE_CONNECT_PATH): String {
        val base = normalizeBaseUrl(baseUrl)
        val cleanPath = normalizePath(connectPath)
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> throw IllegalArgumentException("Unsupported gateway URL scheme.")
        }
        return "$wsBase$cleanPath"
    }

    private fun normalizePath(path: String): String {
        val trimmed = path.trim()
        require(!trimmed.contains('?') && !trimmed.contains('#')) {
            "Gateway path must not contain query parameters or fragments."
        }
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }

    fun bearerHeader(accessToken: String): String {
        val clean = accessToken.trim()
        require(clean.isNotEmpty()) { "Gateway access token is required." }
        return "Bearer $clean"
    }

    /** Formats `Sec-WebSocket-Protocol: aimagic-live.v1, ticket.<ticket>` without putting secrets in URLs. */
    fun webSocketProtocolHeader(ticket: String, subprotocol: String = LIVE_SUBPROTOCOL): String {
        val cleanTicket = ticket.trim()
        val cleanProto = subprotocol.trim().ifEmpty { LIVE_SUBPROTOCOL }
        require(cleanTicket.isNotEmpty()) { "Live session ticket is required." }
        return "$cleanProto, ticket.$cleanTicket"
    }

    fun buildGenerateBody(
        operation: String,
        text: String,
        systemInstruction: String,
        tools: List<String> = emptyList(),
        model: String = MODEL_TEXT_FAST,
    ): String {
        val toolsJson = tools.joinToString(",") { jsonString(it) }
        return buildString {
            append('{')
            append("\"operation\":").append(jsonString(operation)).append(',')
            append("\"model\":").append(jsonString(model)).append(',')
            append("\"input\":{")
            append("\"text\":").append(jsonString(text))
            // The gateway rejects an empty systemInstruction with 400, so a blank one is left out.
            if (systemInstruction.isNotBlank()) append(',').append("\"systemInstruction\":").append(jsonString(systemInstruction))
            append("},")
            append("\"tools\":[").append(toolsJson).append(']')
            append('}')
        }
    }

    fun buildSpeakBody(text: String): String =
        "{\"operation\":${jsonString(OPERATION_SPEAK)},\"model\":${jsonString(MODEL_TTS)},\"input\":{\"text\":${jsonString(text)}}}"

    /** The WAV clip bytes from a `/v1/ai/speak` reply. */
    fun parseSpeakResponse(raw: String): ByteArray {
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("Gateway response was invalid.")
        val audio = obj.string("audio")?.takeIf(String::isNotEmpty) ?: throw IOException("Gateway response missing audio.")
        return try {
            java.util.Base64.getDecoder().decode(audio)
        } catch (_: IllegalArgumentException) {
            throw IOException("Gateway audio was invalid.")
        }
    }

    fun buildLiveSessionBody(
        operation: String = OPERATION_LIVE,
        model: String = MODEL_LIVE_STT,
        tools: List<String> = emptyList(),
    ): String {
        val toolsJson = tools.joinToString(",") { jsonString(it) }
        return "{\"operation\":${jsonString(operation)},\"model\":${jsonString(model)},\"tools\":[$toolsJson]}"
    }

    fun buildHelloFrame(sessionId: String, installationId: String): String =
        "{\"type\":\"hello\",\"session_id\":${jsonString(sessionId)},\"installation_id\":${jsonString(installationId)}}"

    /** With [cleanupSystem], the gateway also cleans the final transcript with that instruction as the audio ends. */
    fun buildAudioEndFrame(cleanupSystem: String? = null): String =
        if (cleanupSystem.isNullOrEmpty()) "{\"type\":\"audio_end\"}"
        else "{\"type\":\"audio_end\",\"cleanup\":{\"system\":${jsonString(cleanupSystem)}}}"

    fun buildReauthFrame(accessToken: String): String =
        "{\"type\":\"reauth\",\"access_token\":${jsonString(accessToken)}}"

    fun buildPingFrame(id: String? = null): String =
        if (id == null) "{\"type\":\"ping\"}" else "{\"type\":\"ping\",\"id\":${jsonString(id)}}"

    fun buildCloseFrame(): String = "{\"type\":\"close\"}"

    fun buildOtpLoginBody(email: String): String {
        val cleanEmail = email.trim()
        require(cleanEmail.contains('@') && cleanEmail.length >= 3) { "Enter a valid email address." }
        return "{\"email\":${jsonString(cleanEmail)}}"
    }

    fun buildOtpVerifyBody(email: String, otp: String, referralCode: String? = null): String {
        val cleanEmail = email.trim()
        val cleanOtp = otp.trim()
        require(cleanEmail.contains('@') && cleanEmail.length >= 3) { "Enter a valid email address." }
        require(cleanOtp.isNotEmpty()) { "Enter the 6-digit OTP code." }
        val cleanReferral = referralCode?.trim()?.takeIf(String::isNotEmpty)
        // `client` gives this app its own session slot, so signing in here never logs the user out of other apps.
        val base = "\"email\":${jsonString(cleanEmail)},\"otp\":${jsonString(cleanOtp)},\"client\":\"dictation\""
        return if (cleanReferral != null) {
            "{$base,\"referralCode\":${jsonString(cleanReferral)}}"
        } else {
            "{$base}"
        }
    }

    /** The machine-readable `code` field of an auth error body (for example NOT_WHITELISTED), or null. */
    fun parseErrorCode(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return SimpleJson.parseObject(raw)?.string("code")?.takeIf(String::isNotBlank)
    }

    fun buildInstallationSessionBody(
        version: String,
        product: String = PRODUCT_DICTATION,
        platform: String = PLATFORM_ANDROID,
    ): String {
        val cleanVersion = version.trim().ifEmpty { "1.0.0" }
        return "{\"product\":${jsonString(product)},\"platform\":${jsonString(platform)},\"version\":${jsonString(cleanVersion)}}"
    }

    fun buildInstallationRefreshBody(refreshToken: String, installationId: String): String {
        val cleanRefresh = refreshToken.trim()
        val cleanInstall = installationId.trim()
        require(cleanRefresh.isNotEmpty()) { "Refresh token is required." }
        require(cleanInstall.isNotEmpty()) { "Installation ID is required." }
        return "{\"refresh_token\":${jsonString(cleanRefresh)},\"installation_id\":${jsonString(cleanInstall)}}"
    }

    fun buildInstallationLogoutBody(refreshToken: String, installationId: String? = null): String {
        val cleanRefresh = refreshToken.trim()
        require(cleanRefresh.isNotEmpty()) { "Refresh token is required." }
        val cleanInstall = installationId?.trim()?.takeIf(String::isNotEmpty)
        return if (cleanInstall != null) {
            "{\"refresh_token\":${jsonString(cleanRefresh)},\"installation_id\":${jsonString(cleanInstall)}}"
        } else {
            "{\"refresh_token\":${jsonString(cleanRefresh)}}"
        }
    }

    fun parseErrorMessage(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val obj = SimpleJson.parseObject(raw) ?: return null
        return obj.string("error")?.takeIf(String::isNotBlank)
            ?: obj.string("message")?.takeIf(String::isNotBlank)
    }

    fun parseOtpLoginResponse(raw: String): OtpLoginResponse {
        if (raw.isBlank()) return OtpLoginResponse(message = null)
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("OTP login response was invalid.")
        return OtpLoginResponse(message = obj.string("message"))
    }

    fun parseOtpVerifyResponse(raw: String): OtpVerifyResponse {
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("OTP verify response was invalid.")
        val token = obj.string("token")?.takeIf(String::isNotBlank)
            ?: throw IOException("OTP verify response missing token.")
        val userObj = obj.obj("user")
        val user = AuthUser(
            email = userObj?.string("email").orEmpty(),
            role = userObj?.string("role").orEmpty(),
            plan = userObj?.string("plan").orEmpty(),
        )
        return OtpVerifyResponse(token = token, user = user)
    }

    fun parseInstallationSessionResponse(raw: String): InstallationSessionResponse {
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("Installation session response was invalid.")
        val installationId = obj.string("installation_id")?.takeIf(String::isNotBlank)
            ?: throw IOException("Installation session missing installation_id.")
        val product = obj.string("product")?.takeIf(String::isNotBlank) ?: PRODUCT_DICTATION
        val accessToken = obj.string("access_token")?.takeIf(String::isNotBlank)
            ?: throw IOException("Installation session missing access_token.")
        val refreshToken = obj.string("refresh_token")?.takeIf(String::isNotBlank)
            ?: throw IOException("Installation session missing refresh_token.")
        val accessExpiresIn = obj.long("access_expires_in") ?: 900L
        val refreshExpiresAt = obj.string("refresh_expires_at")
        val userObj = obj.obj("user")
        val user = userObj?.let {
            AuthUser(
                email = it.string("email").orEmpty(),
                role = it.string("role").orEmpty(),
                plan = it.string("plan").orEmpty(),
            )
        }
        return InstallationSessionResponse(
            installationId = installationId,
            product = product,
            accessToken = accessToken,
            accessExpiresIn = accessExpiresIn,
            refreshToken = refreshToken,
            refreshExpiresAt = refreshExpiresAt,
            user = user,
        )
    }

    fun parseLogoutResponse(raw: String): LogoutResponse {
        if (raw.isBlank()) return LogoutResponse(loggedOut = true)
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("Logout response was invalid.")
        return LogoutResponse(loggedOut = obj.bool("logged_out") ?: true)
    }

    fun parseUsageSummaryResponse(raw: String): UsageSummaryResponse {
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("Usage summary response was invalid.")
        if (listOf("observed", "estimated", "missing").none { obj.obj(it)?.long("event_count")?.let { n -> n >= 0 } == true } && obj.long("request_count")?.let { it >= 0 } != true) throw IOException("Usage summary response was invalid.")
        val from = obj.string("from").orEmpty()
        val to = obj.string("to").orEmpty()
        val observed = parseUsageBucket(obj.obj("observed"))
        val estimated = parseUsageBucket(obj.obj("estimated"))
        val missingCount = obj.obj("missing")?.long("event_count")?.takeIf { it >= 0 }
        val o = obj.obj("request_outcomes")
        val counts = listOf("succeeded", "failed", "cancelled", "unresolved").map { field -> o?.long(field)?.takeIf { it >= 0 } }
        return UsageSummaryResponse(
            from = from,
            to = to,
            observed = observed,
            estimated = estimated,
            missingEventCount = missingCount ?: 0L,
            missingBreakdownAvailable = missingCount != null,
            requestCount = obj.long("request_count")?.takeIf { it >= 0 },
            attemptCount = obj.long("attempt_count")?.takeIf { it >= 0 },
            requestOutcomes = if (counts.all { it != null }) RequestOutcomes(counts[0]!!, counts[1]!!, counts[2]!!, counts[3]!!) else null,
        )
    }

    fun parseUsageEventsResponse(raw: String): UsageEventsResponse {
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("Usage events response was invalid.")
        val rawEvents = obj.list("events") ?: throw IOException("Usage events response was invalid.")
        val events = rawEvents.mapNotNull { entry ->
            @Suppress("UNCHECKED_CAST")
            val item = entry as? Map<String, Any?> ?: throw IOException("Usage event was invalid.")
            val usageObj = item.obj("usage")
            val usage = usageObj?.let { u ->
                val source = u.string("source").orEmpty()
                val counters = LinkedHashMap<String, Long>()
                for ((k, v) in u) {
                    if (k != "source" && v is Number) {
                        counters[k] = v.toLong()
                    }
                }
                if (source.isNotEmpty() || counters.isNotEmpty()) {
                    UsageEventMetrics(source = source, counters = counters)
                } else null
            }
            UsageEventItem(
                eventId = item.string("event_id").orEmpty(),
                requestId = item.string("request_id").orEmpty(),
                operation = item.string("operation").orEmpty(),
                status = item.string("status").orEmpty(),
                occurredAt = item.string("occurred_at").orEmpty(),
                latencyMs = item.long("latency_ms"),
                retries = item.long("retries") ?: 0L,
                usage = usage,
            )
        }
        return UsageEventsResponse(
            events = events,
            nextCursor = obj.string("next_cursor"),
        )
    }

    private fun parseUsageBucket(obj: Map<String, Any?>?): UsageBucket {
        if (obj == null) return UsageBucket()
        val count = obj.long("event_count") ?: 0L
        val rawCounters = obj.obj("counters")
        val counters = LinkedHashMap<String, Long>()
        if (rawCounters != null) {
            for ((k, v) in rawCounters) {
                if (v is Number) counters[k] = v.toLong()
            }
        }
        return UsageBucket(eventCount = count, counters = counters)
    }

    fun parseGenerateResponse(raw: String): GenerateResponse {
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("Gateway response was invalid.")
        val text = obj.string("text") ?: throw IOException("Gateway response missing text.")
        return GenerateResponse(
            requestId = obj.string("request_id").orEmpty(),
            modelUsed = obj.string("model_used").orEmpty(),
            text = text,
        )
    }

    fun availableOperations(raw: String): Set<String> {
        val ops = SimpleJson.parseObject(raw)?.list("operations")
            ?: throw IOException("Gateway capabilities missing.")
        return ops.mapNotNull { entry ->
            val item = entry as? Map<*, *> ?: return@mapNotNull null
            val operation = item["operation"] as? String ?: return@mapNotNull null
            val model = when (operation) { OPERATION_LIVE -> MODEL_LIVE_STT; OPERATION_SPEAK -> MODEL_TTS; else -> MODEL_TEXT_FAST }
            operation.takeIf { item["enabled"] == true && model in (item["models"] as? List<*> ?: emptyList<Any>()) }
        }.toSet()
    }

    fun requestWithoutText(httpStatus: Int, raw: String): Boolean {
        val body = SimpleJson.parseObject(raw) ?: return false
        return (httpStatus in 200..299 && body.string("text") == null && body.string("state") != null) ||
            (httpStatus == 409 && body.string("code") == "OUTCOME_UNKNOWN")
    }

    fun parseStatusResponse(raw: String): GatewayStatusResponse {
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("Gateway status response was invalid.")
        val status = obj.string("status") ?: throw IOException("Gateway status missing.")
        val message = obj.string("message") ?: obj.string("reason") ?: obj.string("error")
        return GatewayStatusResponse(status = status, message = message)
    }

    fun parseLiveSessionTicket(raw: String): LiveSessionTicket {
        val obj = SimpleJson.parseObject(raw) ?: throw IOException("Live session response was invalid.")
        val sessionId = obj.string("session_id")?.takeIf(String::isNotBlank)
            ?: throw IOException("Live session missing session_id.")
        val ticket = obj.string("ticket")?.takeIf(String::isNotBlank)
            ?: throw IOException("Live session missing ticket.")
        val connectPath = obj.string("connect_path")?.takeIf(String::isNotBlank) ?: LIVE_CONNECT_PATH
        val subprotocol = obj.string("subprotocol")?.takeIf(String::isNotBlank) ?: LIVE_SUBPROTOCOL
        val limits = parseLimits(obj.obj("limits"))
        return LiveSessionTicket(sessionId, ticket, connectPath, subprotocol, limits)
    }

    fun parseServerFrame(raw: String): LiveServerFrame? {
        val obj = SimpleJson.parseObject(raw) ?: return null
        val type = obj.string("type") ?: return null
        return when (type) {
            "ready" -> LiveServerFrame.Ready(
                sessionId = obj.string("session_id").orEmpty(),
                expiresAt = obj.string("expires_at"),
                authExpiresAt = obj.string("auth_expires_at"),
                limits = parseLimits(obj.obj("limits")),
                features = obj.list("features").orEmpty().filterIsInstance<String>().toSet(),
            )
            "transcript" -> LiveServerFrame.Transcript(
                role = obj.string("role").orEmpty(),
                text = obj.string("text").orEmpty(),
                final = obj.bool("final") ?: false,
            )
            "text" -> LiveServerFrame.Text(text = obj.string("text").orEmpty())
            "turn_complete" -> LiveServerFrame.TurnComplete
            "cleanup_started" -> LiveServerFrame.CleanupStarted
            "cleaned" -> obj.string("source")?.let { LiveServerFrame.Cleaned(it, obj.string("text")) }
                ?: LiveServerFrame.Unknown(type)
            "interrupted" -> LiveServerFrame.Interrupted
            "auth_expiring" -> LiveServerFrame.AuthExpiring(
                expiresAt = obj.string("expires_at"),
                graceMs = obj.long("grace_ms") ?: 0L,
            )
            "auth_extended" -> LiveServerFrame.AuthExtended(expiresAt = obj.string("expires_at"))
            "warning" -> LiveServerFrame.Warning(code = obj.string("code").orEmpty())
            "closing" -> LiveServerFrame.Closing(
                code = obj.string("code").orEmpty(),
                message = obj.string("message").orEmpty(),
                closeCode = (obj.long("close_code") ?: 1000L).toInt(),
            )
            "pong" -> LiveServerFrame.Pong(id = obj.string("id"))
            else -> LiveServerFrame.Unknown(type)
        }
    }

    private fun parseLimits(obj: Map<String, Any?>?): LiveLimits {
        if (obj == null) return LiveLimits()
        val maxAudio = (obj.long("max_audio_frame_bytes") ?: LiveLimits.DEFAULT_MAX_AUDIO_FRAME_BYTES.toLong()).toInt()
        val maxMsg = (obj.long("max_message_bytes") ?: 262_144L).toInt()
        val maxFps = (obj.long("max_frames_per_second") ?: 100L).toInt()
        return LiveLimits(
            maxSessionMs = obj.long("max_session_ms") ?: 0L,
            maxAudioFrameBytes = if (maxAudio > 0) maxAudio else LiveLimits.DEFAULT_MAX_AUDIO_FRAME_BYTES,
            maxMessageBytes = if (maxMsg > 0) maxMsg else 262_144,
            maxFramesPerSecond = if (maxFps > 0) maxFps else 100,
        )
    }

    internal fun jsonString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) {
                    append("\\u")
                    append(c.code.toString(16).padStart(4, '0'))
                } else {
                    append(c)
                }
            }
        }
        append('"')
    }

    private fun Map<String, Any?>.string(key: String): String? = this[key] as? String
    private fun Map<String, Any?>.bool(key: String): Boolean? = this[key] as? Boolean
    private fun Map<String, Any?>.long(key: String): Long? = (this[key] as? Number)?.toLong()

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.obj(key: String): Map<String, Any?>? = this[key] as? Map<String, Any?>

    @Suppress("UNCHECKED_CAST")
    private fun Map<String, Any?>.list(key: String): List<Any?>? = this[key] as? List<Any?>
}

/** Minimal recursive-descent JSON parser with zero Android runtime dependencies. */
internal object SimpleJson {
    fun parseObject(text: String): Map<String, Any?>? {
        val parser = Parser(text)
        val value = parser.parseValue() ?: return null
        parser.skipWhitespace()
        if (!parser.eof()) return null
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?>
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun eof(): Boolean = i >= s.length

        fun skipWhitespace() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> if (s.startsWith("true", i)) { i += 4; true } else null
                'f' -> if (s.startsWith("false", i)) { i += 5; false } else null
                'n' -> if (s.startsWith("null", i)) { i += 4; null } else null
                '-', in '0'..'9' -> parseNumber()
                else -> null
            }
        }

        private fun parseObject(): Map<String, Any?>? {
            if (s[i] != '{') return null
            i++
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (i < s.length && s[i] == '}') { i++; return map }
            while (true) {
                skipWhitespace()
                if (i >= s.length || s[i] != '"') return null
                val key = parseString() ?: return null
                skipWhitespace()
                if (i >= s.length || s[i] != ':') return null
                i++
                skipWhitespace()
                if (i >= s.length) return null
                val isNull = s.startsWith("null", i)
                val value = parseValue()
                if (value == null && !isNull) return null
                map[key] = value
                skipWhitespace()
                if (i >= s.length) return null
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return map }
                    else -> return null
                }
            }
        }

        private fun parseArray(): List<Any?>? {
            if (s[i] != '[') return null
            i++
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (i < s.length && s[i] == ']') { i++; return list }
            while (true) {
                skipWhitespace()
                if (i >= s.length) return null
                val isNull = s.startsWith("null", i)
                val value = parseValue()
                if (value == null && !isNull) return null
                list.add(value)
                skipWhitespace()
                if (i >= s.length) return null
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return list }
                    else -> return null
                }
            }
        }

        private fun parseString(): String? {
            if (i >= s.length || s[i] != '"') return null
            i++
            val out = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (i >= s.length) return null
                        when (val e = s[i++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) return null
                                val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                                out.append(code.toChar())
                                i += 4
                            }
                            else -> return null
                        }
                    }
                    else -> out.append(c)
                }
            }
            return null
        }

        private fun parseNumber(): Number? {
            val start = i
            if (s[i] == '-') i++
            if (i >= s.length || s[i] !in '0'..'9') return null
            while (i < s.length && s[i] in '0'..'9') i++
            var isFloat = false
            if (i < s.length && s[i] == '.') {
                isFloat = true
                i++
                if (i >= s.length || s[i] !in '0'..'9') return null
                while (i < s.length && s[i] in '0'..'9') i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                isFloat = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                if (i >= s.length || s[i] !in '0'..'9') return null
                while (i < s.length && s[i] in '0'..'9') i++
            }
            val token = s.substring(start, i)
            return if (isFloat) token.toDoubleOrNull() else token.toLongOrNull() ?: token.toDoubleOrNull()
        }
    }
}
