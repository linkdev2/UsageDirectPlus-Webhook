package godau.fynn.usagedirectplus.webhook

import android.content.pm.ApplicationInfo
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
            deviceId = "dev_0123456789ab",
            sentAtMs = 1_700_000_123_000L,
            timezoneId = "UTC",
            intervals = intervals,
            screenEvents = screenEvents,
            labelResolver = resolver
        )

        val json = JSONObject(String(bytes, Charsets.UTF_8))
        assertThat(json.getInt("schemaVersion")).isEqualTo(WebhookPayloadBuilder.SCHEMA_VERSION)
        assertThat(json.getString("deviceId")).isEqualTo("dev_0123456789ab")
        assertThat(json.getLong("sentAt")).isEqualTo(1_700_000_123_000L)
        assertThat(json.getString("timezone")).isEqualTo("UTC")
        assertThat(json.has("deviceMeta")).isFalse()
        assertThat(json.has("appMetadata")).isFalse()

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

    @Test
    fun buildPayloadIncludesDeviceMetaAppMetadataAndIncrementalIcons() {
        val intervals = listOf(
            UsageInterval(1_000L, 5_000L, "com.whatsapp"),
            UsageInterval(6_000L, 9_000L, "com.google.android.apps.nexuslauncher")
        )
        val metadataResolver = AppMetadataResolver { pkgs, includeIcons, knownHashes, hiddenPkgs ->
            assertThat(includeIcons).isTrue()
            assertThat(knownHashes).containsEntry("com.google.android.apps.nexuslauncher", "hashlauncher0001")
            assertThat(hiddenPkgs).containsExactly("com.whatsapp")
            pkgs.associateWith { pkg ->
                when (pkg) {
                    "com.whatsapp" -> AppMetadata(
                        label = "WhatsApp",
                        isLauncher = false,
                        hasLaunchIntent = true,
                        isSystemApp = false,
                        hiddenByUser = pkg in hiddenPkgs,
                        category = WebhookPayloadBuilder.CATEGORY_SOCIAL,
                        accentColor = "#25D366",
                        iconHash = "9f3c2a1b4d5e6f70",
                        iconWebpBase64 = "UklGR-whatsapp"
                    )
                    else -> AppMetadata(
                        label = "Pixel Launcher",
                        isLauncher = true,
                        hasLaunchIntent = false,
                        isSystemApp = true,
                        hiddenByUser = pkg in hiddenPkgs,
                        category = WebhookPayloadBuilder.CATEGORY_UNDEFINED,
                        iconHash = "hashlauncher0001",
                        iconWebpBase64 = "UklGR-should-be-omitted"
                    )
                }
            }
        }

        val built = WebhookPayloadBuilder.buildPayload(
            deviceId = "dev_9f3c2a1b4d5e",
            sentAtMs = 1_766_960_000_000L,
            timezoneId = "America/Argentina/Buenos_Aires",
            intervals = intervals,
            screenEvents = emptyList(),
            labelResolver = AppLabelResolver { error("Should reuse label from appMetadata") },
            deviceMeta = DeviceMetadata("Google", "Pixel 8", "15", 35),
            appMetadataResolver = metadataResolver,
            includeAppMetadata = true,
            includeAppIcons = true,
            knownIconHashes = mapOf("com.google.android.apps.nexuslauncher" to "hashlauncher0001"),
            hiddenPackages = setOf("com.whatsapp")
        )

        val json = JSONObject(String(built.body, Charsets.UTF_8))
        val deviceMeta = json.getJSONObject("deviceMeta")
        assertThat(deviceMeta.getString("manufacturer")).isEqualTo("Google")
        assertThat(deviceMeta.getString("model")).isEqualTo("Pixel 8")
        assertThat(deviceMeta.getString("androidVersion")).isEqualTo("15")
        assertThat(deviceMeta.getInt("sdkInt")).isEqualTo(35)

        val appLabels = json.getJSONObject("appLabels")
        assertThat(appLabels.getString("com.whatsapp")).isEqualTo("WhatsApp")
        assertThat(appLabels.getString("com.google.android.apps.nexuslauncher")).isEqualTo("Pixel Launcher")

        val appMeta = json.getJSONObject("appMetadata")
        val wa = appMeta.getJSONObject("com.whatsapp")
        assertThat(wa.getString("label")).isEqualTo("WhatsApp")
        assertThat(wa.getBoolean("isLauncher")).isFalse()
        assertThat(wa.getBoolean("hasLaunchIntent")).isTrue()
        assertThat(wa.getBoolean("isSystemApp")).isFalse()
        assertThat(wa.getBoolean("hiddenByUser")).isTrue()
        assertThat(wa.getString("category")).isEqualTo("social")
        assertThat(wa.getString("accentColor")).isEqualTo("#25D366")
        assertThat(wa.getString("iconHash")).isEqualTo("9f3c2a1b4d5e6f70")
        assertThat(wa.getString("iconWebpBase64")).isEqualTo("UklGR-whatsapp")

        val launcher = appMeta.getJSONObject("com.google.android.apps.nexuslauncher")
        assertThat(launcher.getBoolean("isLauncher")).isTrue()
        assertThat(launcher.getBoolean("hasLaunchIntent")).isFalse()
        assertThat(launcher.getBoolean("isSystemApp")).isTrue()
        assertThat(launcher.getBoolean("hiddenByUser")).isFalse()
        assertThat(launcher.getString("category")).isEqualTo("undefined")
        assertThat(launcher.getString("iconHash")).isEqualTo("hashlauncher0001")
        assertThat(launcher.has("iconWebpBase64")).isFalse()

        // Only the icon actually embedded in the payload is reported for caching after 2xx.
        assertThat(built.sentIconHashes).containsExactly("com.whatsapp", "9f3c2a1b4d5e6f70")
    }

    @Test
    fun buildPayloadExcludesPrivatePackagesWithPriorityOverHidden() {
        val intervals = listOf(
            UsageInterval(1_000L, 2_000L, "com.private.bank"),
            UsageInterval(2_000L, 3_000L, "com.visible.app")
        )
        var capturedPkgs: Set<String> = emptySet()
        var capturedHidden: Set<String> = emptySet()

        val built = WebhookPayloadBuilder.buildPayload(
            deviceId = "dev_aabbccddeeff",
            sentAtMs = 1_700_000_000_000L,
            timezoneId = "UTC",
            intervals = intervals,
            screenEvents = emptyList(),
            labelResolver = AppLabelResolver { "Label:$it" },
            deviceMeta = DeviceMetadata("Google", "Pixel 8", "15", 35),
            appMetadataResolver = AppMetadataResolver { pkgs, _, _, hidden ->
                capturedPkgs = pkgs
                capturedHidden = hidden
                pkgs.associateWith { AppMetadata(label = "Label:$it", hiddenByUser = it in hidden) }
            },
            excludedPackages = setOf("com.private.bank"),
            hiddenPackages = setOf("com.private.bank", "com.visible.app")
        )

        assertThat(capturedPkgs).containsExactly("com.visible.app")
        assertThat(capturedHidden).containsExactly("com.visible.app")

        val raw = String(built.body, Charsets.UTF_8)
        assertThat(raw).doesNotContain("com.private.bank")

        val json = JSONObject(raw)
        assertThat(json.getJSONArray("usageIntervals").length()).isEqualTo(1)
        assertThat(json.getJSONObject("appLabels").has("com.private.bank")).isFalse()
        assertThat(json.getJSONObject("appMetadata").has("com.private.bank")).isFalse()
        assertThat(json.getJSONObject("appMetadata").getJSONObject("com.visible.app").getBoolean("hiddenByUser"))
            .isTrue()
    }

    @Test
    fun buildPayloadHonorsMetadataAndIconSwitches() {
        val intervals = listOf(UsageInterval(1_000L, 2_000L, "com.app"))
        var resolverCalled = false
        val metadataResolver = AppMetadataResolver { pkgs, includeIcons, _, _ ->
            resolverCalled = true
            pkgs.associateWith {
                AppMetadata(
                    label = "App",
                    category = "productivity",
                    accentColor = "#123456",
                    iconHash = "0123456789abcdef",
                    iconWebpBase64 = "UklGR-should-not-appear"
                ).also { assertThat(includeIcons).isFalse() }
            }
        }

        // 1. Metadata OFF -> no deviceMeta, no appMetadata, no resolver call.
        val minimal = WebhookPayloadBuilder.buildPayload(
            deviceId = "dev_111122223333",
            sentAtMs = 1_700_000_000_000L,
            timezoneId = "UTC",
            intervals = intervals,
            screenEvents = emptyList(),
            labelResolver = AppLabelResolver { "App" },
            deviceMeta = DeviceMetadata("Google", "Pixel", "14", 34),
            appMetadataResolver = metadataResolver,
            includeAppMetadata = false,
            includeAppIcons = true
        )
        assertThat(resolverCalled).isFalse()
        val minimalJson = JSONObject(String(minimal.body, Charsets.UTF_8))
        assertThat(minimalJson.has("deviceMeta")).isFalse()
        assertThat(minimalJson.has("appMetadata")).isFalse()
        assertThat(minimalJson.getJSONObject("appLabels").getString("com.app")).isEqualTo("App")
        assertThat(minimal.sentIconHashes).isEmpty()

        // 2. Metadata ON, Icons OFF -> omits iconHash and iconWebpBase64 even if resolver returns them.
        val noIcons = WebhookPayloadBuilder.buildPayload(
            deviceId = "dev_111122223333",
            sentAtMs = 1_700_000_000_000L,
            timezoneId = "UTC",
            intervals = intervals,
            screenEvents = emptyList(),
            labelResolver = AppLabelResolver { "App" },
            deviceMeta = DeviceMetadata("Google", "Pixel", "14", 34),
            appMetadataResolver = metadataResolver,
            includeAppMetadata = true,
            includeAppIcons = false
        )
        assertThat(resolverCalled).isTrue()
        val noIconsJson = JSONObject(String(noIcons.body, Charsets.UTF_8))
        assertThat(noIconsJson.has("deviceMeta")).isTrue()
        val appMeta = noIconsJson.getJSONObject("appMetadata").getJSONObject("com.app")
        assertThat(appMeta.getString("category")).isEqualTo("productivity")
        assertThat(appMeta.has("iconHash")).isFalse()
        assertThat(appMeta.has("iconWebpBase64")).isFalse()
        assertThat(noIcons.sentIconHashes).isEmpty()
    }

    @Test
    fun helperFunctionsMapCategoriesFormatHexAndHashDeterministically() {
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_SOCIAL)).isEqualTo("social")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_VIDEO)).isEqualTo("video")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_AUDIO)).isEqualTo("audio")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_GAME)).isEqualTo("game")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_PRODUCTIVITY)).isEqualTo("productivity")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_NEWS)).isEqualTo("news")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_MAPS)).isEqualTo("maps")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_IMAGE)).isEqualTo("image")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_ACCESSIBILITY)).isEqualTo("accessibility")
        assertThat(WebhookPayloadBuilder.mapAppCategory(ApplicationInfo.CATEGORY_UNDEFINED)).isEqualTo("undefined")
        assertThat(WebhookPayloadBuilder.mapAppCategory(999)).isEqualTo("undefined")

        assertThat(WebhookPayloadBuilder.formatHexColor(0xFF25D366.toInt())).isEqualTo("#25D366")
        assertThat(WebhookPayloadBuilder.formatHexColor(0x80000A1B.toInt())).isEqualTo("#000A1B")

        val hash1 = WebhookPayloadBuilder.computeIconHash("webp-bytes".toByteArray(Charsets.UTF_8))
        val hash2 = WebhookPayloadBuilder.computeIconHash("webp-bytes".toByteArray(Charsets.UTF_8))
        val hash3 = WebhookPayloadBuilder.computeIconHash("other-bytes".toByteArray(Charsets.UTF_8))
        assertThat(hash1).matches("^[0-9a-f]{16}$")
        assertThat(hash1).isEqualTo(hash2)
        assertThat(hash1).isNotEqualTo(hash3)
    }

    @Test
    fun buildPayloadIncludesExtraMetadataPackagesFiltersExcludedAndDeduplicates() {
        val intervals = listOf(UsageInterval(1_000L, 2_000L, "com.interval.app"))
        var capturedPkgs: Set<String> = emptySet()

        val metadataOnly = WebhookPayloadBuilder.buildPayload(
            deviceId = "dev_112233445566",
            sentAtMs = 1_700_000_000_000L,
            timezoneId = "UTC",
            intervals = emptyList(),
            screenEvents = emptyList(),
            labelResolver = AppLabelResolver { "Label:$it" },
            deviceMeta = DeviceMetadata("Google", "Pixel 8", "15", 35),
            appMetadataResolver = AppMetadataResolver { pkgs, _, _, hidden ->
                capturedPkgs = pkgs
                pkgs.associateWith { pkg ->
                    AppMetadata(
                        label = "Label:$pkg",
                        hiddenByUser = pkg in hidden,
                        accentColor = if (pkg == "com.color.app") "#FF5500" else null
                    )
                }
            },
            excludedPackages = setOf("com.private.app"),
            hiddenPackages = setOf("com.hidden.app", "com.private.app"),
            extraMetadataPackages = setOf("com.hidden.app", "com.unhidden.app", "com.color.app", "com.private.app", "  ")
        )

        assertThat(capturedPkgs).containsExactly("com.hidden.app", "com.unhidden.app", "com.color.app")
        val raw = String(metadataOnly.body, Charsets.UTF_8)
        assertThat(raw).doesNotContain("com.private.app")

        val json = JSONObject(raw)
        assertThat(json.getJSONArray("usageIntervals").length()).isEqualTo(0)
        assertThat(json.getJSONArray("screenEvents").length()).isEqualTo(0)
        val appLabels = json.getJSONObject("appLabels")
        assertThat(appLabels.length()).isEqualTo(3)
        val appMeta = json.getJSONObject("appMetadata")
        assertThat(appMeta.getJSONObject("com.hidden.app").getBoolean("hiddenByUser")).isTrue()
        assertThat(appMeta.getJSONObject("com.unhidden.app").getBoolean("hiddenByUser")).isFalse()
        assertThat(appMeta.getJSONObject("com.color.app").getString("accentColor")).isEqualTo("#FF5500")

        // Deduplicates when extraMetadataPackages overlaps with interval packages.
        val merged = WebhookPayloadBuilder.buildPayload(
            deviceId = "dev_112233445566",
            sentAtMs = 1_700_000_000_000L,
            timezoneId = "UTC",
            intervals = intervals,
            screenEvents = emptyList(),
            labelResolver = AppLabelResolver { "Label:$it" },
            appMetadataResolver = AppMetadataResolver { pkgs, _, _, _ ->
                capturedPkgs = pkgs
                pkgs.associateWith { AppMetadata(label = "Label:$it") }
            },
            extraMetadataPackages = setOf("com.interval.app", "com.extra.app")
        )
        assertThat(capturedPkgs).containsExactly("com.interval.app", "com.extra.app").inOrder()
        assertThat(JSONObject(String(merged.body, Charsets.UTF_8)).getJSONArray("usageIntervals").length()).isEqualTo(1)
    }
}
