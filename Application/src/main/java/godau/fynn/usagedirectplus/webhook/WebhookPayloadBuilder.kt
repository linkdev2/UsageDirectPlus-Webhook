package godau.fynn.usagedirectplus.webhook

import android.content.Context
import android.content.pm.PackageManager
import godau.fynn.usagedirectplus.persistence.ScreenEvent
import godau.fynn.usagedirectplus.persistence.UsageInterval
import godau.fynn.usagedirectplus.thread.AppInfoCache
import org.json.JSONArray
import org.json.JSONObject

/**
 * Resolves a human-readable app label for an Android package name, or `null` if unavailable.
 */
fun interface AppLabelResolver {
    fun resolveLabel(applicationId: String): String?
}

/**
 * [AppLabelResolver] backed by [AppInfoCache] and Android's [PackageManager].
 */
class PackageManagerAppLabelResolver(context: Context) : AppLabelResolver {
    private val packageManager: PackageManager = context.applicationContext.packageManager

    override fun resolveLabel(applicationId: String): String? {
        AppInfoCache.nameMap[applicationId]?.let { return it }
        return try {
            val info = packageManager.getApplicationInfo(applicationId, 0)
            val label = packageManager.getApplicationLabel(info).toString().trim()
            if (label.isNotEmpty()) {
                AppInfoCache.nameMap[applicationId] = label
                label
            } else {
                null
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }
}

/**
 * Serializes usage intervals and screen events into the versioned webhook JSON payload.
 */
object WebhookPayloadBuilder {
    const val SCHEMA_VERSION = 1

    fun buildJsonBytes(
        deviceId: String,
        sentAtMs: Long,
        timezoneId: String,
        intervals: List<UsageInterval>,
        screenEvents: List<ScreenEvent>,
        labelResolver: AppLabelResolver
    ): ByteArray {
        val root = JSONObject().apply {
            put("schemaVersion", SCHEMA_VERSION)
            put("deviceId", deviceId)
            put("sentAt", sentAtMs)
            put("timezone", timezoneId)
            put("appLabels", buildAppLabels(intervals, labelResolver))
            put("usageIntervals", buildIntervalsArray(intervals))
            put("screenEvents", buildScreenEventsArray(screenEvents))
        }
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    private fun buildAppLabels(
        intervals: List<UsageInterval>,
        labelResolver: AppLabelResolver
    ): JSONObject {
        val labels = JSONObject()
        val seen = HashSet<String>()
        for (interval in intervals) {
            val pkg = interval.applicationId
            if (!seen.add(pkg)) continue
            val resolved = labelResolver.resolveLabel(pkg)?.trim()
            if (!resolved.isNullOrEmpty()) {
                labels.put(pkg, resolved)
            }
        }
        return labels
    }

    private fun buildIntervalsArray(intervals: List<UsageInterval>): JSONArray {
        val array = JSONArray()
        for (interval in intervals) {
            array.put(
                JSONObject().apply {
                    put("beginTime", interval.beginTime)
                    put("endTime", interval.endTime)
                    put("applicationId", interval.applicationId)
                }
            )
        }
        return array
    }

    private fun buildScreenEventsArray(screenEvents: List<ScreenEvent>): JSONArray {
        val array = JSONArray()
        for (event in screenEvents) {
            array.put(
                JSONObject().apply {
                    put("timestamp", event.timestamp)
                    put("eventType", event.eventType)
                }
            )
        }
        return array
    }
}
