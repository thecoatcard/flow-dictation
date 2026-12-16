package dev.flow.dictation

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class CleanupLevel { NONE, AUTO, LIGHT, MEDIUM }
enum class Tone { CASUAL, PROFESSIONAL, LITERAL, CODE }

/** How spoken Hindi is written: Roman letters ("Hinglish") or Devanagari. Other languages are untouched. */
enum class HindiOutput { HINGLISH, DEVANAGARI }

data class DictationPreferences(
    val level: CleanupLevel,
    val tone: Tone,
    val dictionary: List<String>,
    val style: String,
    val snippets: Map<String, String>,
    val hindi: HindiOutput = HindiOutput.HINGLISH,
    /** Write every dictation in this language whatever was spoken; '' keeps the spoken language. */
    val outputLanguage: String = "",
    /** The cleanup model shapes long or structured speech into lists and paragraphs. On by default. */
    val smartFormatting: Boolean = true,
)

class FlowSettings(context: Context) {
    private val prefs = context.getSharedPreferences("flow-settings", Context.MODE_PRIVATE)

    /** Save the final text of each dictation on this phone, so it can be searched and fixed later. */
    var keepHistory: Boolean
        get() = prefs.getBoolean("keep-history", true)
        set(value) { prefs.edit().putBoolean("keep-history", value).apply() }

    /** A short chime when recording starts and stops. */
    var soundCues: Boolean
        get() = prefs.getBoolean("sound-cues", true)
        set(value) { prefs.edit().putBoolean("sound-cues", value).apply() }

    /** A small vibration when recording starts and stops. */
    var haptics: Boolean
        get() = prefs.getBoolean("haptics", true)
        set(value) { prefs.edit().putBoolean("haptics", value).apply() }

    /** BCP-47 code the transcription is pinned to, or '' to detect the language. */
    var language: String
        get() = prefs.getString("language", "").orEmpty()
        set(value) { prefs.edit().putString("language", value).apply() }

    /** With text selected, what you say is an instruction to rewrite it ("make this shorter") instead of new text. */
    var voiceEditing: Boolean
        get() = prefs.getBoolean("voice-editing", true)
        set(value) { prefs.edit().putBoolean("voice-editing", value).apply() }

    /** Ask may read the saved notes and reminders to answer ("what is my locker code"). On by default. */
    var askUsesNotes: Boolean
        get() = prefs.getBoolean("ask-uses-notes", true)
        set(value) { prefs.edit().putBoolean("ask-uses-notes", value).apply() }

    /** Lists and paragraphs for long or structured speech. */
    var smartFormatting: Boolean
        get() = prefs.getBoolean("smart-formatting", true)
        set(value) { prefs.edit().putBoolean("smart-formatting", value).apply() }

    /** Language the text is written in whatever was spoken, or '' to keep the spoken language. */
    var outputLanguage: String
        get() = Languages.cleanWriteIn(prefs.getString("output-language", ""))
        set(value) { prefs.edit().putString("output-language", Languages.cleanWriteIn(value)).apply() }

    /** The floating mic stays on, and comes back by itself, until the user stops it. On by default. */
    var bubbleEnabled: Boolean
        get() = prefs.getBoolean("bubble-enabled", true)
        set(value) { prefs.edit().putBoolean("bubble-enabled", value).apply() }

    var hindiOutput: HindiOutput
        get() = enumValue(prefs.getString("hindi-output", null), HindiOutput.HINGLISH)
        set(value) { prefs.edit().putString("hindi-output", value.name).apply() }

    /** Version of an update that is already downloaded and verified, waiting for the user to install it. */
    var readyUpdate: String
        get() = prefs.getString("ready-update", "").orEmpty()
        set(value) { prefs.edit().putString("ready-update", value).apply() }

    var lastUpdateCheck: Long
        get() = prefs.getLong("last-update-check", 0L)
        set(value) { prefs.edit().putLong("last-update-check", value).apply() }

    var cleanupLevel: CleanupLevel
        get() = enumValue(prefs.getString("cleanup-level", null), CleanupLevel.LIGHT)
        set(value) { prefs.edit().putString("cleanup-level", value.name).apply() }

    var defaultTone: Tone
        get() = enumValue(prefs.getString("default-tone", null), Tone.CASUAL)
        set(value) { prefs.edit().putString("default-tone", value.name).apply() }

    var dictionary: List<String>
        get() = prefs.getString("dictionary", "").orEmpty().lines().map(String::trim).filter(String::isNotEmpty)
        set(value) { prefs.edit().putString("dictionary", value.joinToString("\n")).apply() }

    var style: String
        get() = prefs.getString("style", "").orEmpty()
        set(value) { prefs.edit().putString("style", value.take(800)).apply() }

    var snippets: Map<String, String>
        get() = prefs.getString("snippets", "").orEmpty().lines().mapNotNull { line ->
            val parts = line.split("=>", limit = 2)
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank())
                parts[0].trim() to parts[1].trim() else null
        }.toMap()
        set(value) {
            prefs.edit().putString("snippets", value.entries.joinToString("\n") { "${it.key} => ${it.value}" }).apply()
        }

    var appTones: Map<String, Tone>
        get() = prefs.getString("app-tones", "").orEmpty().lines().mapNotNull { line ->
            val parts = line.split("=", limit = 2)
            val tone = Tone.entries.firstOrNull { it.name.equals(parts.getOrNull(1)?.trim(), ignoreCase = true) }
            if (parts.size == 2 && parts[0].isNotBlank() && tone != null)
                parts[0].trim().lowercase() to tone else null
        }.toMap()
        set(value) {
            prefs.edit().putString("app-tones", value.entries.joinToString("\n") { "${it.key}=${it.value.name.lowercase()}" }).apply()
        }

    /** US dollars per hour of live transcription; the published price is unclear, so the user can adjust it. */
    var sttUsdPerHour: Float
        get() = prefs.getFloat("stt-usd-per-hour", 0.54f)
        set(value) { prefs.edit().putFloat("stt-usd-per-hour", value.coerceIn(0f, 999f)).apply() }

    data class Usage(val dictations: Int, val audioSeconds: Double)

    private fun monthKey(): String = java.util.Calendar.getInstance().let { "${it.get(java.util.Calendar.YEAR)}-${it.get(java.util.Calendar.MONTH)}" }

    /** This calendar month's totals; they start over each month like the desktop Usage page. */
    fun usage(): Usage =
        if (prefs.getString("usage-month", null) != monthKey()) Usage(0, 0.0)
        else Usage(prefs.getInt("usage-count", 0), prefs.getFloat("usage-seconds", 0f).toDouble())

    fun recordProcessedAudio(audioSeconds: Double) {
        val now = usage()
        prefs.edit().putString("usage-month", monthKey()).putInt("usage-count", now.dictations)
            .putFloat("usage-seconds", (now.audioSeconds + audioSeconds).toFloat()).apply()
    }

    fun recordInsertedDictation() {
        val now = usage()
        prefs.edit().putString("usage-month", monthKey()).putInt("usage-count", now.dictations + 1)
            .putFloat("usage-seconds", now.audioSeconds.toFloat()).apply()
    }

    var recentApp: String
        get() = prefs.getString("recent-app", "").orEmpty()
        set(value) { prefs.edit().putString("recent-app", value).apply() }

    var bubblePosition: Pair<Int, Int>?
        get() = if (prefs.contains("bubble-x") && prefs.contains("bubble-y"))
            prefs.getInt("bubble-x", 0) to prefs.getInt("bubble-y", 0) else null
        set(value) {
            val edit = prefs.edit()
            if (value == null) edit.remove("bubble-x").remove("bubble-y")
            else edit.putInt("bubble-x", value.first).putInt("bubble-y", value.second)
            edit.apply()
        }

    fun snapshot(appId: String? = null) = DictationPreferences(
        cleanupLevel, appTones[appId?.lowercase()] ?: defaultTone, dictionary, style, snippets, hindiOutput,
        outputLanguage, smartFormatting,
    )

    var gatewayBaseUrl: String
        get() = prefs.getString("gateway-base-url", DEFAULT_GATEWAY_URL).orEmpty().ifBlank { DEFAULT_GATEWAY_URL }
        set(value) { prefs.edit().putString("gateway-base-url", GatewayProtocol.normalizeBaseUrl(value)).apply() }

    /** Signed-in AiMagic account email, or empty string when logged out. */
    var accountEmail: String
        get() = prefs.getString(KEY_ACCOUNT_EMAIL, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_ACCOUNT_EMAIL, value.trim()).apply() }

    /** Server-assigned installation identifier (falls back to a local UUID if not yet signed in). */
    var installationId: String
        get() {
            val existing = prefs.getString(KEY_INSTALLATION_ID, null)
            if (!existing.isNullOrBlank()) return existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_INSTALLATION_ID, created).apply()
            return created
        }
        set(value) {
            val clean = value.trim()
            if (clean.isNotEmpty()) {
                prefs.edit().putString(KEY_INSTALLATION_ID, clean).apply()
            }
        }

    fun gatewayAccessToken(): String? = decryptSecret(KEY_ACCESS_TOKEN)

    fun gatewayRefreshToken(): String? = decryptSecret(KEY_REFRESH_TOKEN)

    /** True when the user has an active AiMagic installation session. */
    fun isLoggedIn(): Boolean =
        prefs.contains(KEY_ACCESS_TOKEN) &&
            accountEmail.isNotBlank() &&
            !prefs.getString(KEY_INSTALLATION_ID, null).isNullOrBlank()

    fun gatewayCredentials(): GatewayCredentials? {
        if (!isLoggedIn()) return null
        val token = gatewayAccessToken() ?: return null
        val url = try { GatewayProtocol.normalizeBaseUrl(gatewayBaseUrl) } catch (_: Exception) { return null }
        val boundId = installationId
        return GatewayCredentials(
            baseUrl = url,
            accessToken = token,
            installationId = boundId,
            refreshToken = gatewayRefreshToken(),
            tokenProvider = { if (prefs.getString(KEY_INSTALLATION_ID, null) == boundId) gatewayAccessToken() else null },
            onTokensRefreshed = { refreshed ->
                if (prefs.getString(KEY_INSTALLATION_ID, null) == boundId && refreshed.installationId == boundId)
                    applyRefreshedSession(refreshed)
            },
        )
    }

    fun saveInstallationSession(
        baseUrl: String,
        session: InstallationSessionResponse,
        fallbackEmail: String = "",
    ) {
        val normalizedUrl = GatewayProtocol.normalizeBaseUrl(baseUrl)
        val trimmedAccess = session.accessToken.trim()
        val trimmedRefresh = session.refreshToken.trim()
        val trimmedInstall = session.installationId.trim()
        require(trimmedAccess.isNotEmpty()) { "Missing gateway access token." }
        require(trimmedRefresh.isNotEmpty()) { "Missing gateway refresh token." }
        require(trimmedInstall.isNotEmpty()) { "Missing installation ID." }
        val email = session.user?.email?.trim()?.takeIf(String::isNotEmpty) ?: fallbackEmail.trim()
        val edit = prefs.edit()
            .putString("gateway-base-url", normalizedUrl)
            .putString(KEY_INSTALLATION_ID, trimmedInstall)
            .putString(KEY_ACCOUNT_EMAIL, email)
            .putString(KEY_ACCESS_TOKEN, encryptSecret(trimmedAccess))
            .putString(KEY_REFRESH_TOKEN, encryptSecret(trimmedRefresh))
            .remove("api-key")
        edit.apply()
    }

    fun applyRefreshedSession(session: InstallationSessionResponse) {
        val trimmedAccess = session.accessToken.trim()
        val trimmedRefresh = session.refreshToken.trim()
        if (trimmedAccess.isEmpty() || trimmedRefresh.isEmpty()) return
        val edit = prefs.edit()
            .putString(KEY_ACCESS_TOKEN, encryptSecret(trimmedAccess))
            .putString(KEY_REFRESH_TOKEN, encryptSecret(trimmedRefresh))
        session.installationId.trim().takeIf(String::isNotEmpty)?.let {
            edit.putString(KEY_INSTALLATION_ID, it)
        }
        session.user?.email?.trim()?.takeIf(String::isNotEmpty)?.let {
            edit.putString(KEY_ACCOUNT_EMAIL, it)
        }
        edit.apply()
    }

    fun clearSession() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_ACCOUNT_EMAIL)
            .remove(KEY_INSTALLATION_ID)
            .remove("api-key")
            .apply()
    }

    fun clearGatewaySession() = clearSession()

    private fun encryptSecret(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val stored = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(stored, Base64.NO_WRAP)
    }

    private fun decryptSecret(prefKey: String): String? {
        val stored = prefs.getString(prefKey, null) ?: return null
        return try {
            val bytes = Base64.decode(stored, Base64.NO_WRAP)
            if (bytes.size <= 12) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
        } catch (_: Exception) { null }
    }

    private fun secretKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEYSTORE_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    private inline fun <reified T : Enum<T>> enumValue(raw: String?, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == raw } ?: fallback

    companion object {
        const val DEFAULT_GATEWAY_URL = "https://aimagicbackend.onrender.com"
        private const val KEYSTORE_ALIAS = "flow-gateway-secret"
        private const val KEY_ACCESS_TOKEN = "gateway-access-token"
        private const val KEY_REFRESH_TOKEN = "gateway-refresh-token"
        private const val KEY_ACCOUNT_EMAIL = "gateway-account-email"
        private const val KEY_INSTALLATION_ID = "gateway-installation-id"
    }
}
