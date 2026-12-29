package godau.fynn.usagedirectplus.webhook

import godau.fynn.usagedirectplus.BuildConfig
import godau.fynn.usagedirectplus.persistence.ScreenEvent
import godau.fynn.usagedirectplus.persistence.ScreenEventDao
import godau.fynn.usagedirectplus.persistence.UsageInterval
import godau.fynn.usagedirectplus.persistence.UsageIntervalDao
import java.io.IOException
import java.time.ZoneId

sealed class WebhookSyncOutcome {
    data class Success(
        val intervalsSent: Int,
        val screenEventsSent: Int,
        val batchesSent: Int,
        val hasMore: Boolean,
        val metadataPackagesSent: Int = 0
    ) : WebhookSyncOutcome()

    object Disabled : WebhookSyncOutcome()
    data class PermanentFailure(val reason: String) : WebhookSyncOutcome()
    data class TransientFailure(val reason: String, val consecutiveFailures: Int) : WebhookSyncOutcome()
}

/**
 * Coordinates incremental, cursor-based delivery of `usageIntervals` and `screenEvents` to a
 * configured HTTPS webhook endpoint (or local LAN HTTP in debug builds).
 *
 * Guarantees:
 * - Zero network requests when there are no new non-excluded rows past the stored cursor.
 * - Cursors and acknowledged `iconHash` entries advance strictly after each `2xx` batch.
 * - Excluded packages never leave the device while still advancing the cursor past them.
 * - Supports HMAC-SHA256 signing, Bearer token auth, or both simultaneously.
 * - Never logs or exposes credentials in status strings.
 */
class WebhookSyncCoordinator(
    private val intervalDao: UsageIntervalDao,
    private val screenEventDao: ScreenEventDao,
    private val configStore: WebhookConfigStore,
    private val transport: WebhookTransport,
    private val labelResolver: AppLabelResolver,
    private val appMetadataResolver: AppMetadataResolver? = null,
    private val deviceMetadataProvider: () -> DeviceMetadata = { DeviceMetadata.fromSystem() },
    private val allowLocalHttp: Boolean = BuildConfig.DEBUG,
    private val clientVersion: String = BuildConfig.VERSION_NAME,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val zoneIdProvider: () -> ZoneId = ZoneId::systemDefault,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val maxBatchesPerRun: Int = DEFAULT_MAX_BATCHES_PER_RUN
) {

    fun sync(ignoreEnabledFlag: Boolean = false): WebhookSyncOutcome {
        val config = configStore.loadConfig()
        if (!ignoreEnabledFlag && !config.enabled) {
            return WebhookSyncOutcome.Disabled
        }

        val validation = config.validate(allowLocalHttp = allowLocalHttp)
        if (validation is WebhookConfig.ValidationResult.Invalid) {
            val message = "Failed: ${validation.reason}"
            configStore.recordPermanentFailure(message)
            return WebhookSyncOutcome.PermanentFailure(validation.reason)
        }

        val endpointUrl = config.endpointUrl.trim()
        val hmacSecret = config.hmacSecret.trim()
        val bearerToken = config.bearerToken.trim()
        val deviceId = config.effectiveDeviceId(configStore.ensureDeviceId())
        val timezoneId = zoneIdProvider().id
        val excludedPackages = config.excludedPackages
        val effectiveHiddenPackages = config.hiddenPackages - excludedPackages
        val includeAppMetadata = config.includeAppMetadata
        val includeAppIcons = includeAppMetadata && config.includeAppIcons
        val deviceMeta = if (includeAppMetadata) deviceMetadataProvider() else null
        val syncedIconHashes = configStore.loadSyncedIconHashes(endpointUrl).toMutableMap()

        val rawPendingMetadata = configStore.loadPendingMetadataPackages()
        val excludedPending = rawPendingMetadata.intersect(excludedPackages)
        if (excludedPending.isNotEmpty()) {
            configStore.removePendingMetadataPackages(excludedPending)
        }
        var pendingMetadata: Set<String> = if (includeAppMetadata) {
            rawPendingMetadata - excludedPackages
        } else {
            emptySet()
        }

        var cursor = configStore.loadCursor()
        var totalIntervalsSent = 0
        var totalScreenEventsSent = 0
        var totalMetadataPackagesSent = 0
        var batchesSent = 0
        var pagesRead = 0
        val maxPages = maxBatchesPerRun * MAX_PAGES_PER_BATCH_MULTIPLIER

        while (batchesSent < maxBatchesPerRun && pagesRead < maxPages) {
            pagesRead++
            val rawIntervals = intervalDao.getAfterCursor(
                afterEndTime = cursor.intervalEndTime,
                afterBeginTime = cursor.intervalBeginTime,
                afterApplicationId = cursor.intervalAppId,
                limit = batchSize
            )
            val screenEvents = screenEventDao.getAfterCursor(
                afterTimestamp = cursor.screenEventTimestamp,
                afterEventType = cursor.screenEventType,
                limit = batchSize
            )

            var isMetadataOnlyBatch = false
            val batchIntervals: List<UsageInterval>
            val batchScreenEvents: List<ScreenEvent>

            if (rawIntervals.isEmpty() && screenEvents.isEmpty()) {
                if (pendingMetadata.isEmpty()) {
                    if (batchesSent == 0) {
                        configStore.recordSuccess(clockMs(), "OK (up to date)")
                    }
                    return WebhookSyncOutcome.Success(
                        intervalsSent = totalIntervalsSent,
                        screenEventsSent = totalScreenEventsSent,
                        batchesSent = batchesSent,
                        hasMore = false,
                        metadataPackagesSent = totalMetadataPackagesSent
                    )
                }
                isMetadataOnlyBatch = true
                batchIntervals = emptyList()
                batchScreenEvents = emptyList()
            } else {
                val filteredIntervals = if (excludedPackages.isEmpty()) {
                    rawIntervals
                } else {
                    rawIntervals.filterNot { it.applicationId in excludedPackages }
                }

                // If an entire batch only contained excluded intervals, advance cursor without hitting the network.
                if (filteredIntervals.isEmpty() && screenEvents.isEmpty()) {
                    cursor = advanceCursor(cursor, rawIntervals, screenEvents)
                    configStore.saveCursor(cursor)
                    if (rawIntervals.size < batchSize && screenEvents.size < batchSize) {
                        if (pendingMetadata.isEmpty()) {
                            if (batchesSent == 0) {
                                configStore.recordSuccess(clockMs(), "OK (up to date)")
                            }
                            return WebhookSyncOutcome.Success(
                                intervalsSent = totalIntervalsSent,
                                screenEventsSent = totalScreenEventsSent,
                                batchesSent = batchesSent,
                                hasMore = false,
                                metadataPackagesSent = totalMetadataPackagesSent
                            )
                        }
                        isMetadataOnlyBatch = true
                        batchIntervals = emptyList()
                        batchScreenEvents = emptyList()
                    } else {
                        continue
                    }
                } else {
                    batchIntervals = filteredIntervals
                    batchScreenEvents = screenEvents
                }
            }

            val batchPendingMetadata = pendingMetadata
            val sentAtMs = clockMs()
            val timestampSeconds = sentAtMs / 1000L
            val builtPayload = WebhookPayloadBuilder.buildPayload(
                deviceId = deviceId,
                sentAtMs = sentAtMs,
                timezoneId = timezoneId,
                intervals = batchIntervals,
                screenEvents = batchScreenEvents,
                labelResolver = labelResolver,
                deviceMeta = deviceMeta,
                appMetadataResolver = appMetadataResolver,
                includeAppMetadata = includeAppMetadata,
                includeAppIcons = includeAppIcons,
                knownIconHashes = syncedIconHashes,
                excludedPackages = excludedPackages,
                hiddenPackages = effectiveHiddenPackages,
                extraMetadataPackages = batchPendingMetadata
            )
            val headers = buildHeaders(
                timestampSeconds = timestampSeconds,
                body = builtPayload.body,
                deviceId = deviceId,
                hmacSecret = hmacSecret,
                bearerToken = bearerToken
            )

            val response = try {
                transport.post(WebhookRequest(endpointUrl, builtPayload.body, headers))
            } catch (e: IOException) {
                val reason = e.message?.ifBlank { null } ?: e.javaClass.simpleName
                val failures = configStore.recordTransientFailure("Retry: $reason")
                return WebhookSyncOutcome.TransientFailure(reason, failures)
            }

            when {
                response.statusCode in 200..299 -> {
                    if (!isMetadataOnlyBatch) {
                        // Always advance cursor using rawIntervals so excluded rows never stall sync.
                        cursor = advanceCursor(cursor, rawIntervals, screenEvents)
                        totalIntervalsSent += batchIntervals.size
                        totalScreenEventsSent += batchScreenEvents.size
                        configStore.saveCursor(cursor)
                    }
                    if (batchPendingMetadata.isNotEmpty()) {
                        configStore.removePendingMetadataPackages(batchPendingMetadata)
                        totalMetadataPackagesSent += batchPendingMetadata.size
                        pendingMetadata = emptySet()
                    }
                    batchesSent++
                    if (builtPayload.sentIconHashes.isNotEmpty()) {
                        syncedIconHashes.putAll(builtPayload.sentIconHashes)
                        configStore.recordSyncedIconHashes(endpointUrl, builtPayload.sentIconHashes)
                    }
                    val statusMessage = if (totalIntervalsSent == 0 && totalScreenEventsSent == 0 && totalMetadataPackagesSent > 0) {
                        "OK (+$totalMetadataPackagesSent app metadata)"
                    } else {
                        "OK (+$totalIntervalsSent intervals, +$totalScreenEventsSent events)"
                    }
                    configStore.recordSuccess(sentAtMs, statusMessage)
                    if (isMetadataOnlyBatch || (rawIntervals.size < batchSize && screenEvents.size < batchSize)) {
                        return WebhookSyncOutcome.Success(
                            intervalsSent = totalIntervalsSent,
                            screenEventsSent = totalScreenEventsSent,
                            batchesSent = batchesSent,
                            hasMore = false,
                            metadataPackagesSent = totalMetadataPackagesSent
                        )
                    }
                }

                response.statusCode == 429 || response.statusCode in 500..599 -> {
                    val reason = formatHttpError(response)
                    val failures = configStore.recordTransientFailure("Retry: $reason")
                    return WebhookSyncOutcome.TransientFailure(reason, failures)
                }

                else -> {
                    val reason = formatHttpError(response)
                    configStore.recordPermanentFailure("Failed: $reason")
                    return WebhookSyncOutcome.PermanentFailure(reason)
                }
            }
        }

        return WebhookSyncOutcome.Success(
            intervalsSent = totalIntervalsSent,
            screenEventsSent = totalScreenEventsSent,
            batchesSent = batchesSent,
            hasMore = true,
            metadataPackagesSent = totalMetadataPackagesSent
        )
    }

    private fun buildHeaders(
        timestampSeconds: Long,
        body: ByteArray,
        deviceId: String,
        hmacSecret: String,
        bearerToken: String
    ): Map<String, String> {
        val headers = LinkedHashMap<String, String>(6)
        headers[HEADER_CONTENT_TYPE] = JSON_CONTENT_TYPE
        headers[HEADER_TIMESTAMP] = timestampSeconds.toString()
        headers[HEADER_DEVICE_ID] = deviceId
        headers[HEADER_CLIENT_VERSION] = clientVersion
        if (hmacSecret.isNotEmpty()) {
            headers[HEADER_SIGNATURE] = HmacSigner.sign(hmacSecret, timestampSeconds, body)
        }
        if (bearerToken.isNotEmpty()) {
            headers[HEADER_AUTHORIZATION] = "Bearer $bearerToken"
        }
        return headers
    }

    private fun advanceCursor(
        current: WebhookSyncCursor,
        intervals: List<UsageInterval>,
        screenEvents: List<ScreenEvent>
    ): WebhookSyncCursor {
        val lastInterval = intervals.lastOrNull()
        val lastEvent = screenEvents.lastOrNull()
        return WebhookSyncCursor(
            intervalEndTime = lastInterval?.endTime ?: current.intervalEndTime,
            intervalBeginTime = lastInterval?.beginTime ?: current.intervalBeginTime,
            intervalAppId = lastInterval?.applicationId ?: current.intervalAppId,
            screenEventTimestamp = lastEvent?.timestamp ?: current.screenEventTimestamp,
            screenEventType = lastEvent?.eventType ?: current.screenEventType
        )
    }

    private fun formatHttpError(response: WebhookResponse): String =
        if (response.errorSnippet.isNullOrBlank()) {
            "HTTP ${response.statusCode}"
        } else {
            "HTTP ${response.statusCode}: ${response.errorSnippet}"
        }

    companion object {
        const val DEFAULT_BATCH_SIZE = 500
        const val DEFAULT_MAX_BATCHES_PER_RUN = 20
        private const val MAX_PAGES_PER_BATCH_MULTIPLIER = 5

        const val HEADER_CONTENT_TYPE = "Content-Type"
        const val HEADER_TIMESTAMP = "X-Timestamp"
        const val HEADER_SIGNATURE = "X-Signature"
        const val HEADER_AUTHORIZATION = "Authorization"
        const val HEADER_DEVICE_ID = "X-Device-Id"
        const val HEADER_CLIENT_VERSION = "X-Client-Version"

        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
    }
}
