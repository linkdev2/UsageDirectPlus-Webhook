package godau.fynn.usagedirectplus.webhook

import com.google.common.truth.Truth.assertThat
import godau.fynn.usagedirectplus.persistence.ScreenEvent
import godau.fynn.usagedirectplus.persistence.UsageInterval
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WebhookPayloadBuilderTest {

    @Test
    fun buildJsonBytesSerializesVersionedPayloadAndAvailableLabels() {
        val intervals = listOf(
            UsageInterval(beginTime = 1_000L, endTime = 61_000L, applicationId = "com.example.chat"),
            UsageInterval(beginTime = 62_000L, endTime = 92_000L, applicationId = "com.example.chat"),
            UsageInterval(beginTime = 100_000L, endTime = 120_000L, applicationId = "com.example.uninstalled")
        )
        val screenEvents = listOf(
            ScreenEvent(timestamp = 1_000L, eventType = ScreenEvent.SCREEN_ON),
            ScreenEvent(timestamp = 1_500L, eventType = ScreenEvent.KEYGUARD_HIDDEN)
        )
        val resolvedPackages = mutableListOf<String>()
        val resolver = AppLabelResolver { pkg ->
            resolvedPackages += pkg
            when (pkg) {
                "com.example.chat" -> "Example Chat"
                else -> null
            }
        }

        val bytes = WebhookPayloadBuilder.buildJsonBytes(
            deviceId = "pixel-test",
            sentAtMs = 1_700_000_123_000L,
            timezoneId = "UTC",
            intervals = intervals,
            screenEvents = screenEvents,
            labelResolver = resolver
        )

        val json = JSONObject(String(bytes, Charsets.UTF_8))
        assertThat(json.getInt("schemaVersion")).isEqualTo(WebhookPayloadBuilder.SCHEMA_VERSION)
        assertThat(json.getString("deviceId")).isEqualTo("pixel-test")
        assertThat(json.getLong("sentAt")).isEqualTo(1_700_000_123_000L)
        assertThat(json.getString("timezone")).isEqualTo("UTC")

        // Each package is resolved once and missing labels are omitted cleanly.
        assertThat(resolvedPackages).containsExactly("com.example.chat", "com.example.uninstalled")
        val labels = json.getJSONObject("appLabels")
        assertThat(labels.length()).isEqualTo(1)
        assertThat(labels.getString("com.example.chat")).isEqualTo("Example Chat")

        val jsonIntervals = json.getJSONArray("usageIntervals")
        assertThat(jsonIntervals.length()).isEqualTo(3)
        val firstInterval = jsonIntervals.getJSONObject(0)
        assertThat(firstInterval.getLong("beginTime")).isEqualTo(1_000L)
        assertThat(firstInterval.getLong("endTime")).isEqualTo(61_000L)
        assertThat(firstInterval.getString("applicationId")).isEqualTo("com.example.chat")

        val jsonEvents = json.getJSONArray("screenEvents")
        assertThat(jsonEvents.length()).isEqualTo(2)
        assertThat(jsonEvents.getJSONObject(1).getLong("timestamp")).isEqualTo(1_500L)
        assertThat(jsonEvents.getJSONObject(1).getInt("eventType")).isEqualTo(ScreenEvent.KEYGUARD_HIDDEN)
    }
}
