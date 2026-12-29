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
        bearerToken: String = "",
        endpointUrl: String = "https://example.com/webhook/ingest",
        includeAppMetadata: Boolean = true,
        includeAppIcons: Boolean = true,
        excludedPackages: Set<String> = emptySet(),
        hiddenPackages: Set<String> = emptySet()
    ) = WebhookConfig(
        enabled = enabled,
        endpointUrl = endpointUrl,
        hmacSecret = hmacSecret,
        bearerToken = bearerToken,
        deviceId = "dev_112233445566",
        intervalMinutes = 720L,
        wifiOnly = false,
        includeAppMetadata = includeAppMetadata,
        includeAppIcons = includeAppIcons,
        excludedPackages = excludedPackages,
        hiddenPackages = hiddenPackages
    )

    private fun coordinator(
        transport: WebhookTransport,
        clockMs: () -> Long = { 1_700_000_000_000L },
        batchSize: Int = 500,
        maxBatchesPerRun: Int = 20,
        appMetadataResolver: AppMetadataResolver? = null,
        allowLocalHttp: Boolean = false
    ) = WebhookSyncCoordinator(
        intervalDao = db.getUsageIntervalDao(),
        screenEventDao = db.getScreenEventDao(),
        configStore = store,
        transport = transport,
        labelResolver = AppLabelResolver { pkg -> "Label:$pkg" },
        appMetadataResolver = appMetadataResolver,
        deviceMetadataProvider = { DeviceMetadata("Google", "Pixel 8", "15", 35) },
        allowLocalHttp = allowLocalHttp,
        clientVersion = "0.11.0",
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
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_DEVICE_ID]).isEqualTo("dev_112233445566")
        assertThat(captured.headers[WebhookSyncCoordinator.HEADER_CLIENT_VERSION]).isEqualTo("0.11.0")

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
    fun excludedPackagesAreNeverSentAndCursorAdvancesAcrossExcludedBatches() {
        store.saveConfig(
            validConfig(
                excludedPackages = setOf("com.excluded.one", "com.excluded.two"),
                hiddenPackages = setOf("com.excluded.one", "com.hidden.app")
            )
        )
        db.getUsageIntervalDao().insertNonOverlapping(
            listOf(
                // Batch 1 (batchSize=2): 100% excluded
                UsageInterval(100L, 200L, "com.excluded.one"),
                UsageInterval(210L, 300L, "com.excluded.two"),
                // Batch 2 (batchSize=2): mixed excluded + hidden
                UsageInterval(310L, 400L, "com.excluded.one"),
                UsageInterval(410L, 500L, "com.hidden.app"),
                // Batch 3: 100% excluded tail
                UsageInterval(510L, 600L, "com.excluded.two")
            )
        )

        val capturedPayloads = mutableListOf<String>()
        val coord = coordinator(
            transport = WebhookTransport { req ->
                capturedPayloads += String(req.body, Charsets.UTF_8)
                WebhookResponse(200)
            },
            batchSize = 2,
            appMetadataResolver = AppMetadataResolver { pkgs, _, _, hidden ->
                pkgs.associateWith { pkg ->
                    AppMetadata(label = "Label:$pkg", hiddenByUser = pkg in hidden)
                }
            }
        )

        val outcome = coord.sync()
        assertThat(outcome).isEqualTo(WebhookSyncOutcome.Success(1, 0, 1, false))
        assertThat(capturedPayloads).hasSize(1)
        assertThat(capturedPayloads[0]).doesNotContain("com.excluded.one")
        assertThat(capturedPayloads[0]).doesNotContain("com.excluded.two")

        val json = JSONObject(capturedPayloads[0])
        assertThat(json.getJSONObject("appMetadata").getJSONObject("com.hidden.app").getBoolean("hiddenByUser"))
            .isTrue()
        // Cursor must have advanced all the way past the trailing excluded row.
        assertThat(store.loadCursor().intervalEndTime).isEqualTo(600L)
        assertThat(store.loadCursor().intervalAppId).isEqualTo("com.excluded.two")

        // Next run sends zero requests.
        assertThat(coord.sync()).isEqualTo(WebhookSyncOutcome.Success(0, 0, 0, false))
        assertThat(capturedPayloads).hasSize(1)
    }

    @Test
    fun singleExcludedOnlyBatchAdvancesCursorWithZeroNetworkRequests() {
        store.saveConfig(validConfig(excludedPackages = setOf("com.secret.app")))
        db.getUsageIntervalDao().insertNonOverlapping(
            listOf(UsageInterval(100L, 250L, "com.secret.app"))
        )

        var requests = 0
        val outcome = coordinator(WebhookTransport {
            requests++
            WebhookResponse(200)
        }).sync()

        assertThat(outcome).isEqualTo(WebhookSyncOutcome.Success(0, 0, 0, false))
        assertThat(requests).isEqualTo(0)
        assertThat(store.loadCursor().intervalEndTime).isEqualTo(250L)
        assertThat(store.loadStatus().lastSyncStatus).contains("up to date")
    }

    @Test
    fun iconHashCacheCommitsOnlyOn2xxAndInvalidatesOnUrlChangeOrReset() {
        val urlA = "https://a.example.com/ingest"
        val urlB = "https://b.example.com/ingest"
        store.saveConfig(validConfig(endpointUrl = urlA))
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(100L, 200L, "com.chat")))

        var currentHash = "aaaa1111bbbb2222"
        val resolver = AppMetadataResolver { pkgs, includeIcons, knownHashes, _ ->
            pkgs.associateWith { pkg ->
                AppMetadata(
                    label = "Chat",
                    category = "social",
                    iconHash = if (includeIcons) currentHash else null,
                    iconWebpBase64 = if (includeIcons && knownHashes[pkg] != currentHash) "UklGR-$currentHash" else null
                )
            }
        }

        val sentBodies = mutableListOf<JSONObject>()
        var nextStatus = 503
        val coord = coordinator(
            transport = WebhookTransport { req ->
                sentBodies += JSONObject(String(req.body, Charsets.UTF_8))
                WebhookResponse(nextStatus)
            },
            appMetadataResolver = resolver
        )

        // 1. 5xx failure must NOT cache iconHash.
        val failOutcome = coord.sync()
        assertThat(failOutcome).isInstanceOf(WebhookSyncOutcome.TransientFailure::class.java)
        assertThat(store.loadSyncedIconHashes(urlA)).isEmpty()
        assertThat(sentBodies.last().getJSONObject("appMetadata").getJSONObject("com.chat").has("iconWebpBase64"))
            .isTrue()

        // 2. 2xx commits iconHash for urlA.
        nextStatus = 200
        assertThat(coord.sync()).isEqualTo(WebhookSyncOutcome.Success(1, 0, 1, false))
        assertThat(store.loadSyncedIconHashes(urlA)).containsEntry("com.chat", "aaaa1111bbbb2222")

        // 3. New interval with SAME iconHash omits iconWebpBase64.
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(300L, 400L, "com.chat")))
        assertThat(coord.sync()).isEqualTo(WebhookSyncOutcome.Success(1, 0, 1, false))
        val secondMeta = sentBodies.last().getJSONObject("appMetadata").getJSONObject("com.chat")
        assertThat(secondMeta.getString("iconHash")).isEqualTo("aaaa1111bbbb2222")
        assertThat(secondMeta.has("iconWebpBase64")).isFalse()

        // 4. Icon hash CHANGE triggers re-sending iconWebpBase64.
        currentHash = "cccc3333dddd4444"
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(500L, 600L, "com.chat")))
        assertThat(coord.sync()).isEqualTo(WebhookSyncOutcome.Success(1, 0, 1, false))
        val thirdMeta = sentBodies.last().getJSONObject("appMetadata").getJSONObject("com.chat")
        assertThat(thirdMeta.getString("iconWebpBase64")).isEqualTo("UklGR-cccc3333dddd4444")
        assertThat(store.loadSyncedIconHashes(urlA)).containsEntry("com.chat", "cccc3333dddd4444")

        // 5. Changing endpointUrl clears the icon hash cache automatically.
        store.saveConfig(validConfig(endpointUrl = urlB))
        assertThat(store.loadSyncedIconHashes(urlA)).isEmpty()
        assertThat(store.loadSyncedIconHashes(urlB)).isEmpty()

        // 6. Resetting cursor also clears the icon hash cache.
        store.recordSyncedIconHashes(urlB, mapOf("com.chat" to "cccc3333dddd4444"))
        assertThat(store.loadSyncedIconHashes(urlB)).isNotEmpty()
        store.resetCursor()
        assertThat(store.loadSyncedIconHashes(urlB)).isEmpty()
    }

    @Test
    fun syncRespectsIncludeAppMetadataAndIncludeAppIconsSwitches() {
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(100L, 200L, "com.app")))
        val resolver = AppMetadataResolver { pkgs, includeIcons, _, _ ->
            pkgs.associateWith {
                AppMetadata(
                    label = "App",
                    category = "game",
                    iconHash = if (includeIcons) "1111222233334444" else null,
                    iconWebpBase64 = if (includeIcons) "UklGR-icon" else null
                )
            }
        }
        lateinit var lastJson: JSONObject
        val coord = coordinator(
            transport = WebhookTransport { req ->
                lastJson = JSONObject(String(req.body, Charsets.UTF_8))
                WebhookResponse(200)
            },
            appMetadataResolver = resolver
        )

        store.saveConfig(validConfig(includeAppMetadata = false, includeAppIcons = false))
        coord.sync()
        assertThat(lastJson.has("deviceMeta")).isFalse()
        assertThat(lastJson.has("appMetadata")).isFalse()

        store.resetCursor()
        store.saveConfig(validConfig(includeAppMetadata = true, includeAppIcons = false))
        coord.sync()
        assertThat(lastJson.has("deviceMeta")).isTrue()
        assertThat(lastJson.getJSONObject("appMetadata").getJSONObject("com.app").has("iconWebpBase64")).isFalse()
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
        assertThat(httpConfig.validate(allowLocalHttp = false)).isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)
        assertThat(httpConfig.validate(allowLocalHttp = true)).isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)

        val invalidUrl = validConfig().copy(endpointUrl = "not a url")
        assertThat(invalidUrl.validate(allowLocalHttp = false)).isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)

        val noAuth = validConfig(hmacSecret = " ", bearerToken = "")
        assertThat(noAuth.validate(allowLocalHttp = false)).isInstanceOf(WebhookConfig.ValidationResult.Invalid::class.java)

        val secretConfig = validConfig(
            hmacSecret = "super-secret-hmac",
            bearerToken = "super-secret-bearer",
            excludedPackages = setOf("com.a"),
            hiddenPackages = setOf("com.b", "com.c")
        )
        assertThat(secretConfig.validate(allowLocalHttp = false)).isEqualTo(WebhookConfig.ValidationResult.Valid)
        val rendered = secretConfig.toString()
        assertThat(rendered).doesNotContain("super-secret-hmac")
        assertThat(rendered).doesNotContain("super-secret-bearer")
        assertThat(rendered).contains("[REDACTED]")
        assertThat(rendered).contains("excludedPackagesCount=1")
        assertThat(rendered).contains("hiddenPackagesCount=2")
    }

    @Test
    fun pendingMetadataSendsLightweightBatchWhenIdleAndClearsOnlyAfter2xx() {
        store.saveConfig(validConfig(hiddenPackages = setOf("com.hidden.app")))
        store.addPendingMetadataPackages(listOf("com.hidden.app", "com.unhidden.app", "com.color.app"))

        val sentBodies = mutableListOf<JSONObject>()
        var nextStatus = 503
        var throwIo = false
        val coord = coordinator(
            transport = WebhookTransport { req ->
                sentBodies += JSONObject(String(req.body, Charsets.UTF_8))
                if (throwIo) throw IOException("timeout")
                WebhookResponse(nextStatus)
            },
            appMetadataResolver = AppMetadataResolver { pkgs, _, _, hidden ->
                pkgs.associateWith { pkg ->
                    AppMetadata(
                        label = "Label:$pkg",
                        hiddenByUser = pkg in hidden,
                        accentColor = if (pkg == "com.color.app") "#00AAFF" else null
                    )
                }
            }
        )

        // 1. 5xx retains pending metadata packages.
        assertThat(coord.sync()).isInstanceOf(WebhookSyncOutcome.TransientFailure::class.java)
        assertThat(store.loadPendingMetadataPackages())
            .containsExactly("com.hidden.app", "com.unhidden.app", "com.color.app")

        // 2. IOException retains pending metadata packages.
        throwIo = true
        assertThat(coord.sync()).isInstanceOf(WebhookSyncOutcome.TransientFailure::class.java)
        assertThat(store.loadPendingMetadataPackages())
            .containsExactly("com.hidden.app", "com.unhidden.app", "com.color.app")

        // 3. 401 PermanentFailure retains pending metadata packages.
        throwIo = false
        nextStatus = 401
        assertThat(coord.sync()).isInstanceOf(WebhookSyncOutcome.PermanentFailure::class.java)
        assertThat(store.loadPendingMetadataPackages())
            .containsExactly("com.hidden.app", "com.unhidden.app", "com.color.app")

        // 4. 200 sends single metadata-only batch and clears pending queue.
        nextStatus = 200
        val okOutcome = coord.sync()
        assertThat(okOutcome).isEqualTo(
            WebhookSyncOutcome.Success(
                intervalsSent = 0,
                screenEventsSent = 0,
                batchesSent = 1,
                hasMore = false,
                metadataPackagesSent = 3
            )
        )
        assertThat(store.loadPendingMetadataPackages()).isEmpty()
        assertThat(store.loadStatus().lastSyncStatus).contains("3 app metadata")

        val body = sentBodies.last()
        assertThat(body.getJSONArray("usageIntervals").length()).isEqualTo(0)
        assertThat(body.getJSONArray("screenEvents").length()).isEqualTo(0)
        val appMeta = body.getJSONObject("appMetadata")
        assertThat(appMeta.getJSONObject("com.hidden.app").getBoolean("hiddenByUser")).isTrue()
        assertThat(appMeta.getJSONObject("com.unhidden.app").getBoolean("hiddenByUser")).isFalse()
        assertThat(appMeta.getJSONObject("com.color.app").getString("accentColor")).isEqualTo("#00AAFF")

        // 5. Subsequent run sends zero requests.
        val countBefore = sentBodies.size
        assertThat(coord.sync()).isEqualTo(WebhookSyncOutcome.Success(0, 0, 0, false, 0))
        assertThat(sentBodies).hasSize(countBefore)
    }

    @Test
    fun pendingMetadataPiggybacksOnFirstIntervalBatchAndStrictlySkipsExcluded() {
        // Case A: piggyback onto first batch with new intervals.
        store.saveConfig(validConfig(hiddenPackages = setOf("com.old.hidden")))
        store.addPendingMetadataPackages(listOf("com.old.hidden"))
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(100L, 200L, "com.new.app")))

        val payloads = mutableListOf<String>()
        val coord = coordinator(
            transport = WebhookTransport { req ->
                payloads += String(req.body, Charsets.UTF_8)
                WebhookResponse(200)
            },
            appMetadataResolver = AppMetadataResolver { pkgs, _, _, hidden ->
                pkgs.associateWith { AppMetadata(label = "Label:$it", hiddenByUser = it in hidden) }
            }
        )

        val outcome = coord.sync()
        assertThat(outcome).isEqualTo(WebhookSyncOutcome.Success(1, 0, 1, false, 1))
        assertThat(payloads).hasSize(1)
        val mergedJson = JSONObject(payloads[0])
        assertThat(mergedJson.getJSONArray("usageIntervals").length()).isEqualTo(1)
        assertThat(mergedJson.getJSONObject("appMetadata").has("com.new.app")).isTrue()
        assertThat(mergedJson.getJSONObject("appMetadata").getJSONObject("com.old.hidden").getBoolean("hiddenByUser"))
            .isTrue()
        assertThat(store.loadPendingMetadataPackages()).isEmpty()

        // Case B: only excluded package in pending queue -> zero network requests and purged.
        store.saveConfig(validConfig(excludedPackages = setOf("com.secret.app")))
        // Force it into prefs directly to simulate stale state before sync.
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(WebhookConfigStore.PREF_PENDING_METADATA_PACKAGES, setOf("com.secret.app"))
            .commit()
        val beforeExcluded = payloads.size
        assertThat(coord.sync()).isEqualTo(WebhookSyncOutcome.Success(0, 0, 0, false, 0))
        assertThat(payloads).hasSize(beforeExcluded)
        assertThat(store.loadPendingMetadataPackages()).isEmpty()

        // Case C: includeAppMetadata=false sends no metadata-only batch when idle.
        store.saveConfig(validConfig(includeAppMetadata = false))
        store.addPendingMetadataPackages(listOf("com.hidden.app"))
        assertThat(coord.sync()).isEqualTo(WebhookSyncOutcome.Success(0, 0, 0, false, 0))
        assertThat(payloads).hasSize(beforeExcluded)
    }
}
