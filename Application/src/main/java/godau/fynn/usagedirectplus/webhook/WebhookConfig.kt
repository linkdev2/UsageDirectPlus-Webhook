package godau.fynn.usagedirectplus.webhook

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import godau.fynn.usagedirectplus.BuildConfig
import org.json.JSONException
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.Locale

/**
 * Network policy helper that restricts cleartext HTTP strictly to loopback/private/LAN hosts
 * when explicitly enabled (debug builds only).
 */
object WebhookNetworkPolicy {

    fun normalizeHost(rawHost: String): String =
        rawHost.trim()
            .removePrefix("[")
            .removeSuffix("]")
            .substringBefore('%')
            .lowercase(Locale.US)

    /**
     * Purely syntactic check (safe on the UI thread) to verify whether [rawHost] refers to a
     * loopback, private LAN IPv4/IPv6 literal, `localhost`, or `.local` hostname.
     */
    fun isLocalOrPrivateHostSyntax(rawHost: String?): Boolean {
        if (rawHost.isNullOrBlank()) return false
        val host = normalizeHost(rawHost)
        if (host.isEmpty()) return false

        if (host == "localhost") return true
        if (host.endsWith(".localhost")) {
            return isValidHostnamePrefix(host.removeSuffix(".localhost"))
        }
        if (host.endsWith(".local")) {
            return isValidHostnamePrefix(host.removeSuffix(".local"))
        }

        parseIpv4(host)?.let { (o0, o1) ->
            return isPrivateOrLoopbackIpv4(o0, o1)
        }

        if (host.contains(':') && host.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) {
            return try {
                // Numeric literal only — does not trigger DNS lookup.
                isLocalOrPrivateAddress(InetAddress.getByName(host))
            } catch (_: UnknownHostException) {
                false
            }
        }

        return false
    }

    /**
     * Verifies a resolved [InetAddress] is loopback, private RFC1918 IPv4, IPv6 link-local,
     * or IPv6 Unique Local Address (ULA `fc00::/7`).
     */
    fun isLocalOrPrivateAddress(address: InetAddress): Boolean = when (address) {
        is Inet4Address -> {
            val bytes = address.address
            isPrivateOrLoopbackIpv4(bytes[0].toInt() and 0xFF, bytes[1].toInt() and 0xFF)
        }
        is Inet6Address -> {
            val firstByte = address.address[0].toInt() and 0xFF
            address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                ((firstByte and 0xFE) == 0xFC)
        }
        else -> false
    }

    private fun isPrivateOrLoopbackIpv4(o0: Int, o1: Int): Boolean =
        o0 == 127 ||
            o0 == 10 ||
            (o0 == 192 && o1 == 168) ||
            (o0 == 172 && o1 in 16..31)

    private fun isValidHostnamePrefix(prefix: String): Boolean {
        if (prefix.isEmpty()) return false
        val labels = prefix.split('.')
        return labels.all { label ->
            label.isNotEmpty() &&
                !label.startsWith('-') &&
                !label.endsWith('-') &&
                label.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '-' }
        }
    }

    private fun parseIpv4(host: String): Pair<Int, Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[i] = value
        }
        return octets[0] to octets[1]
    }
}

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
    val intervalMinutes: Long = WebhookConfigStore.DEFAULT_INTERVAL_MINUTES,
    val wifiOnly: Boolean = false,
    val includeAppMetadata: Boolean = true,
    val includeAppIcons: Boolean = true,
    val excludedPackages: Set<String> = emptySet(),
    val hiddenPackages: Set<String> = emptySet()
) {
    sealed class ValidationResult {
        object Valid : ValidationResult()
        data class Invalid(val reason: String) : ValidationResult()
    }

    fun effectiveDeviceId(fallback: String = WebhookConfigStore.generateOpaqueDeviceId()): String =
        deviceId.trim().ifEmpty { fallback }

    fun validate(allowLocalHttp: Boolean = BuildConfig.DEBUG): ValidationResult {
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
        val scheme = parsed.scheme.orEmpty().lowercase(Locale.US)
        val host = parsed.host
        when (scheme) {
            "https" -> {
                if (host.isNullOrBlank()) {
                    return ValidationResult.Invalid("Endpoint URL must include a host")
                }
            }
            "http" -> {
                if (!allowLocalHttp) {
                    return ValidationResult.Invalid("Endpoint URL must use https://")
                }
                if (host.isNullOrBlank()) {
                    return ValidationResult.Invalid("Endpoint URL must include a host")
                }
                if (!WebhookNetworkPolicy.isLocalOrPrivateHostSyntax(host)) {
                    return ValidationResult.Invalid(
                        "Cleartext HTTP is only allowed for local/LAN hosts in debug builds; use https:// for public hosts"
                    )
                }
            }
            else -> return ValidationResult.Invalid("Endpoint URL must use https://")
        }
        if (hmacSecret.trim().isEmpty() && bearerToken.trim().isEmpty()) {
            return ValidationResult.Invalid("Provide an HMAC secret, a Bearer token, or both")
        }
        if (intervalMinutes !in WebhookConfigStore.MIN_INTERVAL_MINUTES..WebhookConfigStore.MAX_INTERVAL_MINUTES) {
            return ValidationResult.Invalid(
                "Sync interval must be between ${WebhookConfigStore.MIN_INTERVAL_MINUTES} minute and " +
                    "${WebhookConfigStore.MAX_INTERVAL_MINUTES} minutes (7 days)"
            )
        }
        return ValidationResult.Valid
    }

    override fun toString(): String {
        val redactedHmac = if (hmacSecret.isEmpty()) "" else "[REDACTED]"
        val redactedBearer = if (bearerToken.isEmpty()) "" else "[REDACTED]"
        return "WebhookConfig(enabled=$enabled, endpointUrl='$endpointUrl', " +
            "hmacSecret='$redactedHmac', bearerToken='$redactedBearer', " +
            "deviceId='$deviceId', intervalMinutes=$intervalMinutes, wifiOnly=$wifiOnly, " +
            "includeAppMetadata=$includeAppMetadata, includeAppIcons=$includeAppIcons, " +
            "excludedPackagesCount=${excludedPackages.size}, hiddenPackagesCount=${hiddenPackages.size})"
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
class WebhookConfigStore(
    private val prefs: SharedPreferences,
    private val random: SecureRandom = SecureRandom(),
    private val legacyDeviceIdProvider: () -> String = { legacyModelDeviceId() }
) {

    fun hasSyncedHistory(): Boolean {
        val cursor = loadCursor()
        return cursor.intervalEndTime >= 0L ||
            cursor.screenEventTimestamp >= 0L ||
            prefs.getLong(PREF_LAST_SYNC_TIME, 0L) > 0L
    }

    /**
     * Returns the persisted device ID, initializing it once if absent.
     *
     * Soft migration from v0.10.0: if prior synced history already exists without a persisted
     * `device_id`, preserve the sanitized `Build.MODEL` identifier so existing server history
     * is not split into two devices. New setups receive an opaque `dev_<12 hex>` identifier.
     */
    fun ensureDeviceId(): String {
        val existing = prefs.getString(PREF_DEVICE_ID, "")?.trim().orEmpty()
        if (existing.isNotEmpty()) return existing

        val assigned = if (hasSyncedHistory()) {
            legacyDeviceIdProvider().trim().ifEmpty { "android-device" }
        } else {
            generateOpaqueDeviceId(random)
        }
        prefs.edit().putString(PREF_DEVICE_ID, assigned).apply()
        return assigned
    }

    /**
     * Generates and persists a fresh opaque `dev_<12 hex>` device identifier.
     */
    fun regenerateDeviceId(): String {
        val fresh = generateOpaqueDeviceId(random)
        prefs.edit().putString(PREF_DEVICE_ID, fresh).apply()
        return fresh
    }

    private fun loadIntervalMinutes(): Long {
        if (prefs.contains(PREF_INTERVAL_MINUTES)) {
            return prefs.getLong(PREF_INTERVAL_MINUTES, DEFAULT_INTERVAL_MINUTES)
        }
        if (prefs.contains(PREF_INTERVAL_HOURS)) {
            val legacyHours = prefs.getLong(PREF_INTERVAL_HOURS, -1L)
            val migrated = if (legacyHours > 0L) {
                (legacyHours * 60L).coerceIn(MIN_INTERVAL_MINUTES, MAX_INTERVAL_MINUTES)
            } else {
                DEFAULT_INTERVAL_MINUTES
            }
            prefs.edit().putLong(PREF_INTERVAL_MINUTES, migrated).apply()
            return migrated
        }
        return DEFAULT_INTERVAL_MINUTES
    }

    fun loadConfig(): WebhookConfig = WebhookConfig(
        enabled = prefs.getBoolean(PREF_ENABLED, false),
        endpointUrl = prefs.getString(PREF_ENDPOINT_URL, "") ?: "",
        hmacSecret = prefs.getString(PREF_HMAC_SECRET, "") ?: "",
        bearerToken = prefs.getString(PREF_BEARER_TOKEN, "") ?: "",
        deviceId = ensureDeviceId(),
        intervalMinutes = loadIntervalMinutes(),
        wifiOnly = prefs.getBoolean(PREF_WIFI_ONLY, false),
        includeAppMetadata = prefs.getBoolean(PREF_INCLUDE_APP_METADATA, true),
        includeAppIcons = prefs.getBoolean(PREF_INCLUDE_APP_ICONS, true),
        excludedPackages = prefs.getStringSet(PREF_EXCLUDED_PACKAGES, null)?.toSet().orEmpty(),
        hiddenPackages = prefs.getStringSet(PREF_HIDDEN_PACKAGES, null)?.toSet().orEmpty()
    )

    fun saveConfig(config: WebhookConfig) {
        val previousUrl = prefs.getString(PREF_ENDPOINT_URL, "")?.trim().orEmpty()
        val newUrl = config.endpointUrl.trim()
        val effectiveId = config.deviceId.trim().ifEmpty { ensureDeviceId() }
        val excludedCopy = sanitizePackageSet(config.excludedPackages)
        val hiddenCopy = sanitizePackageSet(config.hiddenPackages)

        val editor = prefs.edit()
            .putBoolean(PREF_ENABLED, config.enabled)
            .putString(PREF_ENDPOINT_URL, newUrl)
            .putString(PREF_HMAC_SECRET, config.hmacSecret.trim())
            .putString(PREF_BEARER_TOKEN, config.bearerToken.trim())
            .putString(PREF_DEVICE_ID, effectiveId)
            .putLong(PREF_INTERVAL_MINUTES, config.intervalMinutes)
            .putBoolean(PREF_WIFI_ONLY, config.wifiOnly)
            .putBoolean(PREF_INCLUDE_APP_METADATA, config.includeAppMetadata)
            .putBoolean(PREF_INCLUDE_APP_ICONS, config.includeAppIcons)
            .putStringSet(PREF_EXCLUDED_PACKAGES, excludedCopy)
            .putStringSet(PREF_HIDDEN_PACKAGES, hiddenCopy)

        if (excludedCopy.isNotEmpty()) {
            val currentPending = loadPendingMetadataPackages()
            val remainingPending = currentPending - excludedCopy
            if (remainingPending.size != currentPending.size) {
                if (remainingPending.isEmpty()) {
                    editor.remove(PREF_PENDING_METADATA_PACKAGES)
                } else {
                    editor.putStringSet(PREF_PENDING_METADATA_PACKAGES, HashSet(remainingPending))
                }
            }
        }

        if (previousUrl != newUrl) {
            editor.remove(PREF_ICON_CACHE_URL)
                .remove(PREF_ICON_HASHES_JSON)
        }
        editor.apply()
    }

    fun loadPendingMetadataPackages(): Set<String> =
        sanitizePackageSet(prefs.getStringSet(PREF_PENDING_METADATA_PACKAGES, null).orEmpty())

    fun addPendingMetadataPackages(packages: Collection<String>) {
        val toAdd = sanitizePackageSet(packages)
        if (toAdd.isEmpty()) return
        val updated = HashSet(loadPendingMetadataPackages())
        updated.addAll(toAdd)
        prefs.edit().putStringSet(PREF_PENDING_METADATA_PACKAGES, updated).apply()
    }

    fun removePendingMetadataPackages(packages: Collection<String>) {
        val toRemove = sanitizePackageSet(packages)
        if (toRemove.isEmpty()) return
        val current = loadPendingMetadataPackages()
        if (current.isEmpty()) return
        val updated = HashSet(current)
        if (!updated.removeAll(toRemove)) return
        val editor = prefs.edit()
        if (updated.isEmpty()) {
            editor.remove(PREF_PENDING_METADATA_PACKAGES)
        } else {
            editor.putStringSet(PREF_PENDING_METADATA_PACKAGES, updated)
        }
        editor.apply()
    }

    fun clearPendingMetadataPackages() {
        prefs.edit().remove(PREF_PENDING_METADATA_PACKAGES).apply()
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
            .remove(PREF_ICON_CACHE_URL)
            .remove(PREF_ICON_HASHES_JSON)
            .remove(PREF_PENDING_METADATA_PACKAGES)
            .putString(PREF_LAST_SYNC_STATUS, "Cursor reset (full re-sync pending)")
            .putInt(PREF_CONSECUTIVE_FAILURES, 0)
            .apply()
    }

    /**
     * Loads the `package -> iconHash` map acknowledged (`2xx`) by [endpointUrl].
     * Returns an empty map when the cached URL differs or is corrupted.
     */
    fun loadSyncedIconHashes(endpointUrl: String): Map<String, String> {
        val normalizedUrl = endpointUrl.trim()
        if (normalizedUrl.isEmpty()) return emptyMap()
        val cachedUrl = prefs.getString(PREF_ICON_CACHE_URL, "")?.trim().orEmpty()
        if (cachedUrl != normalizedUrl) return emptyMap()
        val raw = prefs.getString(PREF_ICON_HASHES_JSON, null) ?: return emptyMap()
        return try {
            val json = JSONObject(raw)
            val result = LinkedHashMap<String, String>(json.length())
            val keys = json.keys()
            while (keys.hasNext()) {
                val pkg = keys.next()
                val hash = json.optString(pkg, "").trim()
                if (pkg.isNotEmpty() && hash.isNotEmpty()) {
                    result[pkg] = hash
                }
            }
            result
        } catch (_: JSONException) {
            emptyMap()
        }
    }

    /**
     * Merges [newHashes] into the acknowledged icon cache scoped to [endpointUrl].
     * Must only be called after a `2xx` response from the endpoint.
     */
    fun recordSyncedIconHashes(endpointUrl: String, newHashes: Map<String, String>) {
        val normalizedUrl = endpointUrl.trim()
        if (normalizedUrl.isEmpty()) return
        val cachedUrl = prefs.getString(PREF_ICON_CACHE_URL, "")?.trim().orEmpty()
        if (newHashes.isEmpty() && cachedUrl == normalizedUrl) return

        val merged = LinkedHashMap(loadSyncedIconHashes(normalizedUrl))
        for ((pkg, hash) in newHashes) {
            val cleanPkg = pkg.trim()
            val cleanHash = hash.trim()
            if (cleanPkg.isNotEmpty() && cleanHash.isNotEmpty()) {
                merged[cleanPkg] = cleanHash
            }
        }
        val json = JSONObject()
        for ((pkg, hash) in merged) {
            json.put(pkg, hash)
        }
        prefs.edit()
            .putString(PREF_ICON_CACHE_URL, normalizedUrl)
            .putString(PREF_ICON_HASHES_JSON, json.toString())
            .apply()
    }

    fun clearSyncedIconHashes() {
        prefs.edit()
            .remove(PREF_ICON_CACHE_URL)
            .remove(PREF_ICON_HASHES_JSON)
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

    private fun sanitizePackageSet(packages: Collection<String>): HashSet<String> {
        val copy = HashSet<String>(packages.size)
        for (pkg in packages) {
            val trimmed = pkg.trim()
            if (trimmed.isNotEmpty()) copy.add(trimmed)
        }
        return copy
    }

    companion object {
        const val PREFS_NAME = "webhook_sync"
        const val MIN_INTERVAL_MINUTES = 1L
        const val MAX_INTERVAL_MINUTES = 10_080L
        const val MIN_PERIODIC_INTERVAL_MINUTES = 15L
        const val DEFAULT_INTERVAL_MINUTES = 720L

        const val PREF_ENABLED = "enabled"
        const val PREF_ENDPOINT_URL = "endpoint_url"
        const val PREF_HMAC_SECRET = "hmac_secret"
        const val PREF_BEARER_TOKEN = "bearer_token"
        const val PREF_DEVICE_ID = "device_id"
        const val PREF_INTERVAL_HOURS = "interval_hours" // Kept solely for migration from v0.10.0 / v0.11.0
        const val PREF_INTERVAL_MINUTES = "interval_minutes"
        const val PREF_PENDING_METADATA_PACKAGES = "pending_metadata_packages"
        const val PREF_WIFI_ONLY = "wifi_only"
        const val PREF_INCLUDE_APP_METADATA = "include_app_metadata"
        const val PREF_INCLUDE_APP_ICONS = "include_app_icons"
        const val PREF_EXCLUDED_PACKAGES = "excluded_packages"
        const val PREF_HIDDEN_PACKAGES = "hidden_packages"
        const val PREF_ICON_CACHE_URL = "icon_cache_url"
        const val PREF_ICON_HASHES_JSON = "icon_hashes_json"

        const val PREF_CURSOR_INTERVAL_END_TIME = "cursor_interval_end_time"
        const val PREF_CURSOR_INTERVAL_BEGIN_TIME = "cursor_interval_begin_time"
        const val PREF_CURSOR_INTERVAL_APP_ID = "cursor_interval_app_id"
        const val PREF_CURSOR_SCREEN_TIMESTAMP = "cursor_screen_timestamp"
        const val PREF_CURSOR_SCREEN_EVENT_TYPE = "cursor_screen_event_type"

        const val PREF_LAST_SYNC_TIME = "last_sync_time"
        const val PREF_LAST_SYNC_STATUS = "last_sync_status"
        const val PREF_CONSECUTIVE_FAILURES = "consecutive_failures"

        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        @JvmStatic
        fun of(context: Context): WebhookConfigStore = WebhookConfigStore(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        )

        /**
         * Generates an opaque device identifier of the form `dev_<12 lowercase hex>`.
         */
        fun generateOpaqueDeviceId(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(6)
            random.nextBytes(bytes)
            val sb = StringBuilder(16)
            sb.append("dev_")
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        /**
         * Derives the legacy v0.10.0 URL-safe device identifier from [Build.MODEL].
         * Used solely for soft-migrating existing installations that already synced data.
         */
        fun legacyModelDeviceId(rawModel: String = Build.MODEL.orEmpty()): String {
            val raw = rawModel.trim().lowercase(Locale.US)
            if (raw.isEmpty()) return "android-device"
            val sanitized = raw
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
            return sanitized.ifEmpty { "android-device" }
        }

        /**
         * Returns packages whose `hiddenByUser` flag changed (added or removed),
         * strictly excluding privacy-excluded packages.
         */
        fun computeHiddenMetadataDiff(
            oldHidden: Set<String>,
            newHidden: Set<String>,
            excludedPackages: Set<String>
        ): Set<String> = ((oldHidden - newHidden) union (newHidden - oldHidden)) - excludedPackages

        /**
         * Generates a default opaque device identifier.
         */
        fun defaultDeviceId(): String = generateOpaqueDeviceId()
    }
}
