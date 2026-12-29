package godau.fynn.usagedirectplus.webhook

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import godau.fynn.usagedirectplus.persistence.HistoryDatabase
import godau.fynn.usagedirectplus.persistence.ScreenEvent
import godau.fynn.usagedirectplus.persistence.UsageInterval
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class WebhookSyncCoordinatorTest {

    private lateinit var context: Context
    private lateinit var db: HistoryDatabase
    private lateinit var store: WebhookConfigStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HistoryDatabase.resetInstanceForTesting()
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()

        db = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        HistoryDatabase.setInstanceForTesting(db)
        store = WebhookConfigStore.of(context)
    }

    @After
    fun tearDown() {
        HistoryDatabase.resetInstanceForTesting()
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun validConfig(
        enabled: Boolean = true,
        hmacSecret: String = "my-hmac-secret",
        bearerToken: String = ""
    ) = WebhookConfig(
        enabled = enabled,
        endpointUrl = "https://example.com/api/mobile-usage/ingest",
        hmacSecret = hmacSecret,
        bearerToken = bearerToken,
        deviceId = "galaxy-test",
        intervalHours = 12L,
        wifiOnly = false
    )

    private fun coordinator(
        transport: WebhookTransport,
        clockMs: () -> Long = { 1_700_000_000_000L },
        batchSize: Int = 500,
        maxBatchesPerRun: Int = 20
    ) = WebhookSyncCoordinator(
        intervalDao = db.getUsageIntervalDao(),
        screenEventDao = db.getScreenEventDao(),
        configStore = store,
        transport = transport,
        labelResolver = AppLabelResolver { pkg -> "Label:$pkg" },
        clientVersion = "0.9.3",
        clockMs = clockMs,
        zoneIdProvider = { ZoneOffset.UTC },
        batchSize = batchSize,
        maxBatchesPerRun = maxBatchesPerRun
    )

    @Test
    fun syncShortCircuitsWithoutNetworkCallWhenNoNewRowsExist() {
        store.saveConfig(validConfig())
        var requests = 0
        val outcome = coordinator(WebhookTransport {
            requests++
            WebhookResponse(200)
        }).sync()

        assertThat(outcome).isEqualTo(WebhookSyncOutcome.Success(0, 0, 0, false))
        assertThat(requests).isEqualTo(0)
        assertThat(store.loadStatus().lastSyncStatus).contains("up to date")
    }

    @Test
    fun syncPaginatesWithCompositeCursorIncludingTiesAndIsIdempotent() {
        store.saveConfig(validConfig())
        // Include ties on endTime and beginTime+endTime to verify deterministic composite cursor ordering.
        db.getUsageIntervalDao().insertNonOverlapping(
            listOf(
                UsageInterval(100L, 500L, "com.a"),
                UsageInterval(100L, 500L, "com.b"),
                UsageInterval(200L, 500L, "com.c"),
                UsageInterval(600L, 900L, "com.d"),
                UsageInterval(950L, 1_200L, "com.e")
            )
        )
        // Include tie on timestamp with distinct eventTypes.
        db.getScreenEventDao().insert(
            listOf(
                ScreenEvent(1_000L, ScreenEvent.SCREEN_ON),
                ScreenEvent(1_000L, ScreenEvent.KEYGUARD_HIDDEN),
                ScreenEvent(2_000L, ScreenEvent.SCREEN_OFF)
            )
        )

        val deliveredIntervals = mutableListOf<String>()
        val deliveredEvents = mutableListOf<String>()
        var requestCount = 0

        val coord = coordinator(
            transport = WebhookTransport { req ->
                requestCount++
                val json = JSONObject(String(req.body, Charsets.UTF_8))
                val arrI = json.getJSONArray("usageIntervals")
                for (i in 0 until arrI.length()) {
                    val o = arrI.getJSONObject(i)
                    deliveredIntervals += "${o.getLong("beginTime")}-${o.getLong("endTime")}-${o.getString("applicationId")}"
                }
                val arrE = json.getJSONArray("screenEvents")
                for (i in 0 until arrE.length()) {
                    val o = arrE.getJSONObject(i)
                    deliveredEvents += "${o.getLong("timestamp")}-${o.getInt("eventType")}"
                }
                WebhookResponse(200)
            },
            batchSize = 2
        )

        val firstOutcome = coord.sync()
        assertThat(firstOutcome).isEqualTo(WebhookSyncOutcome.Success(5, 3, 3, false))
        assertThat(requestCount).isEqualTo(3)
        assertThat(deliveredIntervals).containsExactly(
            "100-500-com.a",
            "100-500-com.b",
            "200-500-com.c",
            "600-900-com.d",
            "950-1200-com.e"
        ).inOrder()
        assertThat(deliveredEvents).containsExactly(
            "1000-15",
            "1000-18",
            "2000-16"
        ).inOrder()

        // Second run must send zero requests.
        val secondOutcome = coord.sync()
        assertThat(secondOutcome).isEqualTo(WebhookSyncOutcome.Success(0, 0, 0, false))
        assertThat(requestCount).isEqualTo(3)
    }

    @Test
    fun syncSupportsHmacOnlyBearerOnlyAndCombinedAuthModes() {
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(1_000L, 2_000L, "com.test")))

        // 1. HMAC only
        store.resetCursor()
        store.saveConfig(validConfig(hmacSecret = "secret-only", bearerToken = ""))
        lateinit var captured: WebhookRequest
        coordinator(WebhookTransport { req -> captured = req; WebhookResponse(200) }).sync()
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_SIGNATURE])
            .isEqualTo(HmacSigner.sign("secret-only", 1_700_000_000L, captured.body))
        assertThat(captured.headers).doesNotContainKey(WebhookSyncCoordinator.HEADER_AUTHORIZATION)
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_TIMESTAMP]).isEqualTo("1700000000")
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_DEVICE_ID]).isEqualTo("galaxy-test")
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_CLIENT_VERSION]).isEqualTo("0.9.3")

        // 2. Bearer only
        store.resetCursor()
        store.saveConfig(validConfig(hmacSecret = "", bearerToken = "bearer-only"))
        coordinator(WebhookTransport { req -> captured = req; WebhookResponse(200) }).sync()
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_AUTHORIZATION]).isEqualTo("Bearer bearer-only")
        assertThat(captured.headers).doesNotContainKey(WebhookSyncCoordinator.HEADER_SIGNATURE)

        // 3. Both HMAC and Bearer
        store.resetCursor()
        store.saveConfig(validConfig(hmacSecret = "both-secret", bearerToken = "both-bearer"))
        coordinator(WebhookTransport { req -> captured = req; WebhookResponse(200) }).sync()
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_SIGNATURE])
            .isEqualTo(HmacSigner.sign("both-secret", 1_700_000_000L, captured.body))
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_AUTHORIZATION]).isEqualTo("Bearer both-bearer")
    }

    @Test
    fun transientFailuresPreserveCursorAndRecoverOnNextRun() {
        store.saveConfig(validConfig())
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(100L, 200L, "com.retry")))

        val outcomes = listOf(
            { _: WebhookRequest -> WebhookResponse(503, "Service Unavailable") },
            { _: WebhookRequest -> WebhookResponse(429, "Too Many Requests") },
            { _: WebhookRequest -> throw IOException("network timeout") },
            { _: WebhookRequest -> WebhookResponse(200) }
        )
        var idx = 0
        val coord = coordinator(WebhookTransport { req -> outcomes[idx++](req) })

        val r1 = coord.sync()
        val r2 = coord.sync()
        val r3 = coord.sync()
        assertThat(r1).isInstanceOf(WebhookSyncOutcome.TransientFailure::class.java)
        assertThat(r2).isInstanceOf(WebhookSyncOutcome.TransientFailure::class.java)
        assertThat(r3).isInstanceOf(WebhookSyncOutcome.TransientFailure::class.java)
        assertThat((r3 as WebhookSyncOutcome.TransientFailure).consecutiveFailures).isEqualTo(3)
        // Cursor must NOT advance after failures.
        assertThat(store.loadCursor()).isEqualTo(WebhookSyncCursor())

        val recovered = coord.sync()
        assertThat(recovered).isEqualTo(WebhookSyncOutcome.Success(1, 0, 1, false))
        assertThat(store.loadStatus().consecutiveFailures).isEqualTo(0)
        assertThat(store.loadCursor().intervalEndTime).isEqualTo(200L)
    }

    @Test
    fun permanentHttpErrorsPreserveCursorAndReturnPermanentFailure() {
        store.saveConfig(validConfig())
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(100L, 200L, "com.auth")))

        for (code in listOf(400, 401, 403)) {
            val outcome = coordinator(WebhookTransport { WebhookResponse(code, "Rejected") }).sync()
            assertThat(outcome).isInstanceOf(WebhookSyncOutcome.PermanentFailure::class.java)
            assertThat((outcome as WebhookSyncOutcome.PermanentFailure).reason).contains("HTTP $code")
            assertThat(store.loadCursor()).isEqualTo(WebhookSyncCursor())
        }
    }

    @Test
    fun validationRejectsHttpMissingCredentialsAndRedactsToString() {
        val httpConfig = validConfig().copy(endpointUrl = "http://example.com/ingest")
        assertThat(httpConfig.validate()).isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)

        val invalidUrl = validConfig().copy(endpointUrl = "not a url")
        assertThat(invalidUrl.validate()).isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)

        val noAuth = validConfig(hmacSecret = " ", bearerToken = "")
        assertThat(noAuth.validate()).isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)

        val secretConfig = validConfig(hmacSecret = "super-secret-hmac", bearerToken = "super-secret-bearer")
        assertThat(secretConfig.validate()).isEqualTo(WebhookConfig.ValidationResult.Valid)
        val rendered = secretConfig.toString()
        assertThat(rendered).doesNotContain("super-secret-hmac")
        assertThat(rendered).doesNotContain("super-secret-bearer")
        assertThat(rendered).contains("[REDACTED]")
    }
}
