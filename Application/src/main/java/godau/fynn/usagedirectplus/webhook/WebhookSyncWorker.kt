package godau.fynn.usagedirectplus.webhook

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import godau.fynn.usagedirectplus.persistence.DatabaseExporter
import godau.fynn.usagedirectplus.persistence.HistoryDatabase
import godau.fynn.usagedirectplus.persistence.UsageSyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Battery-friendly [CoroutineWorker] that collects fresh usage data and delegates incremental
 * HTTPS delivery to [WebhookSyncCoordinator].
 */
class WebhookSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val forceRun = inputData.getBoolean(INPUT_FORCE_RUN, false)
        val isMetadataFlush = inputData.getBoolean(INPUT_METADATA_FLUSH, false)

        if (!isMetadataFlush) {
            try {
                UsageSyncWorker.sync(ctx)
            } catch (e: Exception) {
                Log.w(TAG, "Pre-webhook usage sync failed", e)
            }
        }

        val configStore = WebhookConfigStore.of(ctx)
        val db = HistoryDatabase.get(ctx)
        val coordinator = WebhookSyncCoordinator(
            intervalDao = db.getUsageIntervalDao(),
            screenEventDao = db.getScreenEventDao(),
            configStore = configStore,
            transport = transportFactory(),
            labelResolver = PackageManagerAppLabelResolver(ctx),
            appMetadataResolver = PackageManagerAppMetadataResolver(ctx, db.getAppColorDao())
        )

        val outcome = coordinator.sync(ignoreEnabledFlag = forceRun)

        fun rescheduleFastChainIfActive() {
            if (isMetadataFlush || forceRun) return
            val latestConfig = configStore.loadConfig()
            if (latestConfig.enabled &&
                latestConfig.intervalMinutes in WebhookConfigStore.MIN_INTERVAL_MINUTES until WebhookConfigStore.MIN_PERIODIC_INTERVAL_MINUTES &&
                latestConfig.validate() is WebhookConfig.ValidationResult.Valid
            ) {
                enqueueNextFastChainIfNeeded(ctx, latestConfig.intervalMinutes, latestConfig.wifiOnly)
            }
        }

        when (outcome) {
            is WebhookSyncOutcome.Success -> {
                rescheduleFastChainIfActive()
                Result.success()
            }

            WebhookSyncOutcome.Disabled -> Result.success()

            is WebhookSyncOutcome.PermanentFailure -> {
                DatabaseExporter.notifyHealthAlert(
                    ctx,
                    "UsageDirectPlus: Webhook Failed",
                    "Webhook sync stopped: ${outcome.reason}"
                )
                Result.failure()
            }

            is WebhookSyncOutcome.TransientFailure -> {
                if (outcome.consecutiveFailures >= ALERT_FAILURE_THRESHOLD) {
                    DatabaseExporter.notifyHealthAlert(
                        ctx,
                        "UsageDirectPlus: Webhook Retrying",
                        "Webhook sync failed ${outcome.consecutiveFailures} times: ${outcome.reason}"
                    )
                }
                rescheduleFastChainIfActive()
                Result.retry()
            }
        }
    }

    companion object {
        private const val TAG = "WebhookSyncWorker"
        private const val ALERT_FAILURE_THRESHOLD = 3
        const val WORK_NAME = "webhook_sync"
        const val WORK_NAME_FAST = "webhook_sync_fast"
        const val WORK_NAME_METADATA_FLUSH = "webhook_sync_metadata_flush"
        const val INPUT_FORCE_RUN = "force_run"
        const val INPUT_METADATA_FLUSH = "metadata_flush"

        internal var transportFactory: () -> WebhookTransport = { HttpsWebhookTransport() }

        private fun buildConstraints(wifiOnly: Boolean, requireBatteryNotLow: Boolean): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(requireBatteryNotLow)
                .build()

        @JvmStatic
        fun schedule(context: Context, intervalMinutes: Long, wifiOnly: Boolean) {
            val wm = WorkManager.getInstance(context)
            val constraints = buildConstraints(wifiOnly = wifiOnly, requireBatteryNotLow = true)

            if (intervalMinutes >= WebhookConfigStore.MIN_PERIODIC_INTERVAL_MINUTES) {
                wm.cancelUniqueWork(WORK_NAME_FAST)
                val request = PeriodicWorkRequestBuilder<WebhookSyncWorker>(intervalMinutes, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                    .build()

                wm.enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    request
                )
            } else if (intervalMinutes in WebhookConfigStore.MIN_INTERVAL_MINUTES until WebhookConfigStore.MIN_PERIODIC_INTERVAL_MINUTES) {
                wm.cancelUniqueWork(WORK_NAME)
                val request = OneTimeWorkRequestBuilder<WebhookSyncWorker>()
                    .setInitialDelay(intervalMinutes, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, intervalMinutes.coerceAtLeast(1L), TimeUnit.MINUTES)
                    .build()

                wm.enqueueUniqueWork(
                    WORK_NAME_FAST,
                    ExistingWorkPolicy.REPLACE,
                    request
                )
            }
        }

        private fun enqueueNextFastChainIfNeeded(context: Context, intervalMinutes: Long, wifiOnly: Boolean) {
            val wm = WorkManager.getInstance(context)
            val existing = try {
                wm.getWorkInfosForUniqueWork(WORK_NAME_FAST).get()
            } catch (_: Exception) {
                emptyList()
            }
            val alreadyQueued = existing.any {
                it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
            }
            if (alreadyQueued) return

            val constraints = buildConstraints(wifiOnly = wifiOnly, requireBatteryNotLow = true)
            val request = OneTimeWorkRequestBuilder<WebhookSyncWorker>()
                .setInitialDelay(intervalMinutes, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, intervalMinutes.coerceAtLeast(1L), TimeUnit.MINUTES)
                .build()

            wm.enqueueUniqueWork(
                WORK_NAME_FAST,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }

        @JvmStatic
        fun enqueueMetadataSync(context: Context) {
            val config = WebhookConfigStore.of(context).loadConfig()
            if (!config.enabled ||
                !config.includeAppMetadata ||
                config.validate() !is WebhookConfig.ValidationResult.Valid
            ) {
                return
            }
            val constraints = buildConstraints(wifiOnly = config.wifiOnly, requireBatteryNotLow = false)
            val request = OneTimeWorkRequestBuilder<WebhookSyncWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(INPUT_METADATA_FLUSH to true))
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                WORK_NAME_METADATA_FLUSH,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        @JvmStatic
        fun cancel(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.cancelUniqueWork(WORK_NAME)
            wm.cancelUniqueWork(WORK_NAME_FAST)
            wm.cancelUniqueWork(WORK_NAME_METADATA_FLUSH)
        }
    }
}
