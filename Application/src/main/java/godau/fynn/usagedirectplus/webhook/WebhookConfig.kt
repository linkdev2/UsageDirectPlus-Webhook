package godau.fynn.usagedirectplus.webhook

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import java.net.URI
import java.net.URISyntaxException

/**
 * User configuration for optional HTTPS webhook synchronization.
 *
 * Credentials are redacted from [toString] to avoid accidental leaks in logs or test output.
 */
data class WebhookConfig(
    val enabled: Boolean = false,
    val endpointUrl: String = "",
    val hmacSecret: String = "",
    val bearerToken: String = "",
    val deviceId: String = "",
    val intervalHours: Long = WebhookConfigStore.DEFAULT_INTERVAL_HOURS,
    val wifiOnly: Boolean = false
) {
    sealed class ValidationResult {
        object Valid : ValidationResult()
        data class Invalid(val reason: String) : ValidationResult()
    }

    fun effectiveDeviceId(fallback: String = WebhookConfigStore.defaultDeviceId()): String =
        deviceId.trim().ifEmpty { fallback }

    fun validate(): ValidationResult {
        val url = endpointUrl.trim()
        if (url.isEmpty()) {
            return ValidationResult.Invalid("Endpoint URL is required")
        }
        if (url.any { it.isWhitespace() || it.isISOControl() }) {
            return ValidationResult.Invalid("Endpoint URL contains invalid characters")
        }
        val parsed = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return ValidationResult.Invalid("Endpoint URL is not valid")
        }
        if (!"https".equals(parsed.scheme, ignoreCase = true)) {
            return ValidationResult.Invalid("Endpoint URL must use https://")
        }
        if (parsed.host.isNullOrBlank()) {
            return ValidationResult.Invalid("Endpoint URL must include a host")
        }
        if (hmacSecret.trim().isEmpty() && bearerToken.trim().isEmpty()) {
            return ValidationResult.Invalid("Provide an HMAC secret, a Bearer token, or both")
        }
        if (intervalHours !in WebhookConfigStore.SUPPORTED_INTERVAL_HOURS) {
            return ValidationResult.Invalid("Unsupported sync interval: ${intervalHours}h")
        }
        return ValidationResult.Valid
    }

    override fun toString(): String {
        val redactedHmac = if (hmacSecret.isEmpty()) "" else "[REDACTED]"
        val redactedBearer = if (bearerToken.isEmpty()) "" else "[REDACTED]"
        return "WebhookConfig(enabled=$enabled, endpointUrl='$endpointUrl', " +
            "hmacSecret='$redactedHmac', bearerToken='$redactedBearer', " +
            "deviceId='$deviceId', intervalHours=$intervalHours, wifiOnly=$wifiOnly)"
    }
}

/**
 * Composite pagination cursor tracking the last successfully acknowledged row of each table.
 */
data class WebhookSyncCursor(
    val intervalEndTime: Long = -1L,
    val intervalBeginTime: Long = -1L,
    val intervalAppId: String = "",
    val screenEventTimestamp: Long = -1L,
    val screenEventType: Int = -1
)

/**
 * Non-sensitive sync telemetry displayed in the in-app health card.
 */
data class WebhookSyncStatus(
    val lastSyncTimeMs: Long = 0L,
    val lastSyncStatus: String = "Never",
    val consecutiveFailures: Int = 0
)

/**
 * Persistence wrapper backed by a dedicated SharedPreferences file (`webhook_sync.xml`).
 *
 * That file is explicitly excluded from Android Auto Backup and device-transfer backups via
 * `res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml`.
 */
class WebhookConfigStore(private val prefs: SharedPreferences) {

    fun loadConfig(): WebhookConfig = WebhookConfig(
        enabled = prefs.getBoolean(PREF_ENABLED, false),
        endpointUrl = prefs.getString(PREF_ENDPOINT_URL, "") ?: "",
        hmacSecret = prefs.getString(PREF_HMAC_SECRET, "") ?: "",
        bearerToken = prefs.getString(PREF_BEARER_TOKEN, "") ?: "",
        deviceId = prefs.getString(PREF_DEVICE_ID, "") ?: "",
        intervalHours = prefs.getLong(PREF_INTERVAL_HOURS, DEFAULT_INTERVAL_HOURS),
        wifiOnly = prefs.getBoolean(PREF_WIFI_ONLY, false)
    )

    fun saveConfig(config: WebhookConfig) {
        prefs.edit()
            .putBoolean(PREF_ENABLED, config.enabled)
            .putString(PREF_ENDPOINT_URL, config.endpointUrl.trim())
            .putString(PREF_HMAC_SECRET, config.hmacSecret.trim())
            .putString(PREF_BEARER_TOKEN, config.bearerToken.trim())
            .putString(PREF_DEVICE_ID, config.deviceId.trim())
            .putLong(PREF_INTERVAL_HOURS, config.intervalHours)
            .putBoolean(PREF_WIFI_ONLY, config.wifiOnly)
            .apply()
    }

    fun loadCursor(): WebhookSyncCursor = WebhookSyncCursor(
        intervalEndTime = prefs.getLong(PREF_CURSOR_INTERVAL_END_TIME, -1L),
        intervalBeginTime = prefs.getLong(PREF_CURSOR_INTERVAL_BEGIN_TIME, -1L),
        intervalAppId = prefs.getString(PREF_CURSOR_INTERVAL_APP_ID, "") ?: "",
        screenEventTimestamp = prefs.getLong(PREF_CURSOR_SCREEN_TIMESTAMP, -1L),
        screenEventType = prefs.getInt(PREF_CURSOR_SCREEN_EVENT_TYPE, -1)
    )

    fun saveCursor(cursor: WebhookSyncCursor) {
        prefs.edit()
            .putLong(PREF_CURSOR_INTERVAL_END_TIME, cursor.intervalEndTime)
            .putLong(PREF_CURSOR_INTERVAL_BEGIN_TIME, cursor.intervalBeginTime)
            .putString(PREF_CURSOR_INTERVAL_APP_ID, cursor.intervalAppId)
            .putLong(PREF_CURSOR_SCREEN_TIMESTAMP, cursor.screenEventTimestamp)
            .putInt(PREF_CURSOR_SCREEN_EVENT_TYPE, cursor.screenEventType)
            .apply()
    }

    fun resetCursor() {
        saveCursor(WebhookSyncCursor())
        prefs.edit()
            .putString(PREF_LAST_SYNC_STATUS, "Cursor reset (full re-sync pending)")
            .putInt(PREF_CONSECUTIVE_FAILURES, 0)
            .apply()
    }

    fun loadStatus(): WebhookSyncStatus = WebhookSyncStatus(
        lastSyncTimeMs = prefs.getLong(PREF_LAST_SYNC_TIME, 0L),
        lastSyncStatus = prefs.getString(PREF_LAST_SYNC_STATUS, "Never") ?: "Never",
        consecutiveFailures = prefs.getInt(PREF_CONSECUTIVE_FAILURES, 0)
    )

    fun recordSuccess(timeMs: Long, statusMessage: String) {
        prefs.edit()
            .putLong(PREF_LAST_SYNC_TIME, timeMs)
            .putString(PREF_LAST_SYNC_STATUS, statusMessage)
            .putInt(PREF_CONSECUTIVE_FAILURES, 0)
            .apply()
    }

    fun recordTransientFailure(statusMessage: String): Int {
        val nextFailures = prefs.getInt(PREF_CONSECUTIVE_FAILURES, 0) + 1
        prefs.edit()
            .putString(PREF_LAST_SYNC_STATUS, statusMessage)
            .putInt(PREF_CONSECUTIVE_FAILURES, nextFailures)
            .apply()
        return nextFailures
    }

    fun recordPermanentFailure(statusMessage: String) {
        prefs.edit()
            .putString(PREF_LAST_SYNC_STATUS, statusMessage)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "webhook_sync"
        const val DEFAULT_INTERVAL_HOURS = 12L
        val SUPPORTED_INTERVAL_HOURS = longArrayOf(6L, 12L, 24L, 48L)

        const val PREF_ENABLED = "enabled"
        const val PREF_ENDPOINT_URL = "endpoint_url"
        const val PREF_HMAC_SECRET = "hmac_secret"
        const val PREF_BEARER_TOKEN = "bearer_token"
        const val PREF_DEVICE_ID = "device_id"
        const val PREF_INTERVAL_HOURS = "interval_hours"
        const val PREF_WIFI_ONLY = "wifi_only"

        const val PREF_CURSOR_INTERVAL_END_TIME = "cursor_interval_end_time"
        const val PREF_CURSOR_INTERVAL_BEGIN_TIME = "cursor_interval_begin_time"
        const val PREF_CURSOR_INTERVAL_APP_ID = "cursor_interval_app_id"
        const val PREF_CURSOR_SCREEN_TIMESTAMP = "cursor_screen_timestamp"
        const val PREF_CURSOR_SCREEN_EVENT_TYPE = "cursor_screen_event_type"

        const val PREF_LAST_SYNC_TIME = "last_sync_time"
        const val PREF_LAST_SYNC_STATUS = "last_sync_status"
        const val PREF_CONSECUTIVE_FAILURES = "consecutive_failures"

        @JvmStatic
        fun of(context: Context): WebhookConfigStore = WebhookConfigStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        )

        /**
         * Derives a stable, URL-safe default device identifier from [Build.MODEL].
         */
        fun defaultDeviceId(): String {
            val raw = Build.MODEL.orEmpty().trim().lowercase()
            if (raw.isEmpty()) return "android-device"
            val sanitized = raw
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
            return sanitized.ifEmpty { "android-device" }
        }
    }
}
