package godau.fynn.usagedirectplus.webhook

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import godau.fynn.usagedirectplus.persistence.AppColor
import godau.fynn.usagedirectplus.persistence.HistoryDatabase
import godau.fynn.usagedirectplus.thread.AppInfoCache
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
class WebhookConfigAndTransportTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        AppInfoCache.nameMap.clear()
        AppInfoCache.iconMap.clear()
    }

    @After
    fun tearDown() {
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        AppInfoCache.nameMap.clear()
        AppInfoCache.iconMap.clear()
    }

    @Test
    fun freshInstallGeneratesStableOpaqueDeviceIdAndCanRegenerate() {
        val prefs = context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE)
        val store = WebhookConfigStore(prefs, legacyDeviceIdProvider = { "legacy-model" })

        val firstId = store.loadConfig().deviceId
        assertThat(firstId).matches("^dev_[0-9a-f]{12}$")

        // Subsequent reads return the exact same persisted ID.
        assertThat(store.loadConfig().deviceId).isEqualTo(firstId)
        assertThat(store.ensureDeviceId()).isEqualTo(firstId)

        // Regeneration persists a new opaque ID.
        val regenerated = store.regenerateDeviceId()
        assertThat(regenerated).matches("^dev_[0-9a-f]{12}$")
        assertThat(store.loadConfig().deviceId).isEqualTo(regenerated)
    }

    @Test
    fun upgradeFromV010PreservesLegacyModelDeviceIdWhenHistoryExists() {
        val prefs = context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE)

        // Case 1: existing cursor without PREF_DEVICE_ID
        prefs.edit()
            .putLong(WebhookConfigStore.PREF_CURSOR_INTERVAL_END_TIME, 1_700_000_000_000L)
            .commit()
        val storeFromCursor = WebhookConfigStore(prefs, legacyDeviceIdProvider = { "pixel-8" })
        assertThat(storeFromCursor.loadConfig().deviceId).isEqualTo("pixel-8")

        // Case 2: existing lastSyncTime without PREF_DEVICE_ID
        prefs.edit().clear().putLong(WebhookConfigStore.PREF_LAST_SYNC_TIME, 1_700_000_000_000L).commit()
        val storeFromSyncTime = WebhookConfigStore(prefs, legacyDeviceIdProvider = { "pixel-8-pro" })
        assertThat(storeFromSyncTime.loadConfig().deviceId).isEqualTo("pixel-8-pro")

        assertThat(WebhookConfigStore.legacyModelDeviceId("Pixel 8!")).isEqualTo("pixel-8")
        assertThat(WebhookConfigStore.legacyModelDeviceId("")).isEqualTo("android-device")
    }

    @Test
    fun configValidationBlocksAllHttpInReleaseAndAllowsOnlyLocalHttpInDebug() {
        val localUrls = listOf(
            "http://localhost:3000/ingest",
            "http://127.0.0.1:8080/ingest",
            "http://10.0.2.2:3000/ingest",
            "http://192.168.1.42:3000/ingest",
            "http://172.16.0.1:3000/ingest",
            "http://172.31.255.254:3000/ingest",
            "http://dev-laptop.local:3000/ingest",
            "http://[::1]:3000/ingest",
            "http://[fe80::1]:3000/ingest",
            "http://[fd12:3456::1]:3000/ingest"
        )
        val publicHttpUrls = listOf(
            "http://example.com/ingest",
            "http://8.8.8.8/ingest",
            "http://172.15.0.1/ingest",
            "http://172.32.0.1/ingest",
            "http://0.0.0.0/ingest",
            "http://.local/ingest",
            "http://[2001:4860:4860::8888]/ingest"
        )

        for (url in localUrls) {
            val cfg = WebhookConfig(endpointUrl = url, hmacSecret = "secret")
            assertThat(cfg.validate(allowLocalHttp = false))
                .isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)
            assertThat(cfg.validate(allowLocalHttp = true))
                .isEqualTo(WebhookConfig.ValidationResult.Valid)
        }

        for (url in publicHttpUrls) {
            val cfg = WebhookConfig(endpointUrl = url, hmacSecret = "secret")
            assertThat(cfg.validate(allowLocalHttp = false))
                .isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)
            assertThat(cfg.validate(allowLocalHttp = true))
                .isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)
        }

        val httpsCfg = WebhookConfig(endpointUrl = "https://example.com/ingest", bearerToken = "tok")
        assertThat(httpsCfg.validate(allowLocalHttp = false)).isEqualTo(WebhookConfig.ValidationResult.Valid)
        assertThat(httpsCfg.validate(allowLocalHttp = true)).isEqualTo(WebhookConfig.ValidationResult.Valid)
    }

    @Test
    fun transportEnforcesHttpsInReleaseAndVerifiesResolvedAddressesInDebug() {
        val request = WebhookRequest(
            endpointUrl = "http://127.0.0.1:9999/ingest",
            body = "{}".toByteArray(Charsets.UTF_8),
            headers = mapOf("Content-Type" to "application/json")
        )

        // Release mode rejects loopback HTTP.
        val releaseTransport = HttpsWebhookTransport(allowLocalHttp = false)
        expectIoException { releaseTransport.post(request) }

        // Debug mode rejects public domain HTTP.
        val debugTransport = HttpsWebhookTransport(allowLocalHttp = true)
        expectIoException {
            debugTransport.post(request.copy(endpointUrl = "http://example.com/ingest"))
        }

        // Debug mode rejects .local hostname that resolves to a public IP.
        val dnsSpoofTransport = HttpsWebhookTransport(
            allowLocalHttp = true,
            dnsResolver = { arrayOf(InetAddress.getByName("8.8.8.8")) }
        )
        expectIoException {
            dnsSpoofTransport.post(request.copy(endpointUrl = "http://evil.local:3000/ingest"))
        }
    }

    private fun expectIoException(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IOException to be thrown")
        } catch (_: IOException) {
            // Expected
        }
    }

    @Test
    fun debugTransportDeliversPostToEphemeralLoopbackServer() {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 5_000
        var receivedRequestLine = ""
        var receivedBody = ""

        val worker = thread(start = true) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                    receivedRequestLine = reader.readLine().orEmpty()
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toInt()
                        }
                    }
                    if (contentLength > 0) {
                        val chars = CharArray(contentLength)
                        var offset = 0
                        while (offset < contentLength) {
                            val read = reader.read(chars, offset, contentLength - offset)
                            if (read <= 0) break
                            offset += read
                        }
                        receivedBody = String(chars, 0, offset)
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK"
                    socket.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                    socket.getOutputStream().flush()
                }
            } finally {
                server.close()
            }
        }

        val payload = """{"hello":"lan"}"""
        val response = HttpsWebhookTransport(allowLocalHttp = true).post(
            WebhookRequest(
                endpointUrl = "http://127.0.0.1:${server.localPort}/ingest",
                body = payload.toByteArray(Charsets.UTF_8),
                headers = mapOf("Content-Type" to "application/json; charset=utf-8")
            )
        )
        worker.join(5_000)

        assertThat(response.statusCode).isEqualTo(200)
        assertThat(receivedRequestLine).startsWith("POST /ingest")
        assertThat(receivedBody).isEqualTo(payload)
    }

    @Test
    fun packageManagerMetadataResolverQueriesLauncherOnceAndPrioritizesCustomColor() {
        val db = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            db.getAppColorDao().insert(arrayOf(AppColor("com.example.chat", Color.parseColor("#25D366"), 1)))

            val chatInfo = ApplicationInfo().apply {
                packageName = "com.example.chat"
                flags = 0
                category = ApplicationInfo.CATEGORY_SOCIAL
            }
            val launcherInfo = ApplicationInfo().apply {
                packageName = "com.example.launcher"
                flags = ApplicationInfo.FLAG_SYSTEM
                category = ApplicationInfo.CATEGORY_UNDEFINED
            }
            val launcherResolve = ResolveInfo().apply {
                activityInfo = ActivityInfo().apply { packageName = "com.example.launcher" }
            }

            val pm = mockk<PackageManager>(relaxed = true)
            every { pm.queryIntentActivities(any(), PackageManager.MATCH_DEFAULT_ONLY) } returns listOf(launcherResolve)
            every { pm.getApplicationInfo("com.example.chat", 0) } returns chatInfo
            every { pm.getApplicationInfo("com.example.launcher", 0) } returns launcherInfo
            every { pm.getApplicationLabel(chatInfo) } returns "Chat App"
            every { pm.getApplicationLabel(launcherInfo) } returns "Home Launcher"
            every { pm.getLaunchIntentForPackage("com.example.chat") } returns mockk(relaxed = true)
            every { pm.getLaunchIntentForPackage("com.example.launcher") } returns null
            every { pm.getApplicationIcon(any<ApplicationInfo>()) } returns ColorDrawable(Color.BLUE)

            val mockCtx = mockk<Context>(relaxed = true)
            every { mockCtx.applicationContext } returns mockCtx
            every { mockCtx.packageManager } returns pm

            val resolver = PackageManagerAppMetadataResolver(mockCtx, db.getAppColorDao())
            val resolved = resolver.resolveBatch(
                packageNames = linkedSetOf("com.example.chat", "com.example.launcher"),
                includeIcons = false,
                knownIconHashes = emptyMap(),
                hiddenPackages = setOf("com.example.chat")
            )

            // Launcher intent is queried strictly once per batch.
            verify(exactly = 1) { pm.queryIntentActivities(any(), PackageManager.MATCH_DEFAULT_ONLY) }

            val chat = resolved.getValue("com.example.chat")
            assertThat(chat.label).isEqualTo("Chat App")
            assertThat(chat.isLauncher).isFalse()
            assertThat(chat.hasLaunchIntent).isTrue()
            assertThat(chat.isSystemApp).isFalse()
            assertThat(chat.hiddenByUser).isTrue()
            assertThat(chat.category).isEqualTo("social")
            assertThat(chat.accentColor).isEqualTo("#25D366")

            val launcher = resolved.getValue("com.example.launcher")
            assertThat(launcher.label).isEqualTo("Home Launcher")
            assertThat(launcher.isLauncher).isTrue()
            assertThat(launcher.hasLaunchIntent).isFalse()
            assertThat(launcher.isSystemApp).isTrue()
            assertThat(launcher.hiddenByUser).isFalse()
            assertThat(launcher.category).isEqualTo("undefined")
        } finally {
            db.close()
        }
    }

    @Test
    fun intervalMinutesMigratesFromLegacyIntervalHoursAndRespectsPrecedence() {
        val prefs = context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE)

        // Fresh install defaults to 720 minutes (12h).
        val freshStore = WebhookConfigStore(prefs)
        assertThat(freshStore.loadConfig().intervalMinutes).isEqualTo(720L)

        // Legacy interval_hours migrates automatically to interval_minutes (* 60).
        for (hours in listOf(6L, 12L, 24L)) {
            prefs.edit().clear().putLong(WebhookConfigStore.PREF_INTERVAL_HOURS, hours).commit()
            val store = WebhookConfigStore(prefs)
            assertThat(store.loadConfig().intervalMinutes).isEqualTo(hours * 60L)
            assertThat(prefs.contains(WebhookConfigStore.PREF_INTERVAL_MINUTES)).isTrue()
            assertThat(prefs.getLong(WebhookConfigStore.PREF_INTERVAL_MINUTES, -1L)).isEqualTo(hours * 60L)
        }

        // Existing interval_minutes takes strict precedence over legacy interval_hours.
        prefs.edit()
            .clear()
            .putLong(WebhookConfigStore.PREF_INTERVAL_HOURS, 24L)
            .putLong(WebhookConfigStore.PREF_INTERVAL_MINUTES, 5L)
            .commit()
        assertThat(WebhookConfigStore(prefs).loadConfig().intervalMinutes).isEqualTo(5L)

        // Out-of-range legacy hours clamp or fall back safely.
        prefs.edit().clear().putLong(WebhookConfigStore.PREF_INTERVAL_HOURS, 0L).commit()
        assertThat(WebhookConfigStore(prefs).loadConfig().intervalMinutes).isEqualTo(720L)
    }

    @Test
    fun intervalMinutesValidationEnforcesBounds() {
        val base = WebhookConfig(endpointUrl = "https://example.com/ingest", hmacSecret = "secret")
        assertThat(base.copy(intervalMinutes = -1L).validate(false))
            .isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)
        assertThat(base.copy(intervalMinutes = 0L).validate(false))
            .isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)
        assertThat(base.copy(intervalMinutes = 1L).validate(false))
            .isEqualTo(WebhookConfig.ValidationResult.Valid)
        assertThat(base.copy(intervalMinutes = 14L).validate(false))
            .isEqualTo(WebhookConfig.ValidationResult.Valid)
        assertThat(base.copy(intervalMinutes = 15L).validate(false))
            .isEqualTo(WebhookConfig.ValidationResult.Valid)
        assertThat(base.copy(intervalMinutes = 720L).validate(false))
            .isEqualTo(WebhookConfig.ValidationResult.Valid)
        assertThat(base.copy(intervalMinutes = 10_080L).validate(false))
            .isEqualTo(WebhookConfig.ValidationResult.Valid)
        assertThat(base.copy(intervalMinutes = 10_081L).validate(false))
            .isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)

        assertThat(base.copy(intervalMinutes = 5L).toString()).contains("intervalMinutes=5")
    }

    @Test
    fun pendingMetadataQueuePersistsPurgesExcludedAndClearsOnReset() {
        val store = WebhookConfigStore.of(context)
        assertThat(store.loadPendingMetadataPackages()).isEmpty()

        store.addPendingMetadataPackages(listOf("com.app.a", " com.app.b ", "", "com.app.c"))
        assertThat(store.loadPendingMetadataPackages())
            .containsExactly("com.app.a", "com.app.b", "com.app.c")

        store.removePendingMetadataPackages(listOf("com.app.b"))
        assertThat(store.loadPendingMetadataPackages())
            .containsExactly("com.app.a", "com.app.c")

        // Saving excludedPackages immediately purges them from pending metadata queue.
        store.saveConfig(
            WebhookConfig(
                endpointUrl = "https://example.com/ingest",
                hmacSecret = "s",
                excludedPackages = setOf("com.app.a")
            )
        )
        assertThat(store.loadPendingMetadataPackages()).containsExactly("com.app.c")

        // resetCursor clears any remaining pending metadata packages.
        store.resetCursor()
        assertThat(store.loadPendingMetadataPackages()).isEmpty()

        // Symmetric diff for hiddenPackages excludes privacy-excluded packages.
        val diff = WebhookConfigStore.computeHiddenMetadataDiff(
            oldHidden = setOf("com.keep", "com.unhide", "com.excluded.old"),
            newHidden = setOf("com.keep", "com.hide", "com.excluded.new"),
            excludedPackages = setOf("com.excluded.old", "com.excluded.new")
        )
        assertThat(diff).containsExactly("com.unhide", "com.hide")
    }
}
