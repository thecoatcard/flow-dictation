package dev.flow.dictation

import java.io.IOException

/** An auth endpoint answered with a non-2xx status. Carries only the status and backend code, never a body or token. */
class AuthApiException(val status: Int, val code: String?, message: String) : IOException(message)

/** Result of the launch-time session refresh. */
enum class RefreshResult { Refreshed, Rejected, NetworkError }

enum class StartupDecision { OpenApp, ShowSignIn }

/** Pure logic for the sign-in screen: startup decision, error text, input checks and resend cooldown. */
object AuthFlow {
    const val OTP_LENGTH = 6
    const val RESEND_COOLDOWN_SECONDS = 60

    /** No session, or a refresh the server refused, means sign-in. A network error keeps the session. */
    fun startupDecision(hasSession: Boolean, refresh: RefreshResult?): StartupDecision = when {
        !hasSession -> StartupDecision.ShowSignIn
        refresh == RefreshResult.Rejected -> StartupDecision.ShowSignIn
        else -> StartupDecision.OpenApp
    }

    fun isValidEmail(raw: String): Boolean {
        val e = raw.trim()
        val at = e.indexOf('@')
        return at > 0 && at == e.lastIndexOf('@') && e.indexOf('.', at) > at + 1 && !e.endsWith(".") && !e.contains(' ')
    }

    fun digitsOnly(raw: String): String = raw.filter(Char::isDigit).take(OTP_LENGTH)

    /** Friendly, fixed text for a failure. Never includes raw JSON, tokens or server detail. */
    fun friendlyError(error: Throwable, verifying: Boolean): String {
        if (error is AuthApiException) {
            return when {
                error.code == "NOT_WHITELISTED" -> "This email is not approved yet."
                error.code == "REGISTRATION_DISABLED" -> "Sign-ins are paused by the administrator."
                error.code == "RATE_LIMITED" || error.status == 429 -> "Too many attempts. Try again in a minute."
                error.code == "OTP_INVALID" || (verifying && (error.status == 400 || error.status == 401)) ->
                    "That code is invalid or has expired. Check it or request a new one."
                error.code == "EMAIL_ERROR" -> "We could not send the email. Try again shortly."
                error.status >= 500 -> "Something went wrong on our side. Try again shortly."
                else -> "Could not sign in. Please try again."
            }
        }
        if (error is IllegalArgumentException) return "Enter a valid email address."
        if (error is IOException) return "You appear to be offline. Check your connection and try again."
        return "Could not sign in. Please try again."
    }

    /** Seconds left before Resend is allowed again, 0 when allowed. Wall-clock based so it survives process death. */
    fun cooldownRemaining(untilMillis: Long, nowMillis: Long): Int {
        if (untilMillis <= nowMillis) return 0
        return ((untilMillis - nowMillis + 999) / 1000).toInt().coerceAtMost(RESEND_COOLDOWN_SECONDS)
    }
}
