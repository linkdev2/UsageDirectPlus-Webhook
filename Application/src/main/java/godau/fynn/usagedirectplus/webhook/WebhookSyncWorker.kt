package godau.fynn.usagedirectplus.webhook

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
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
        try {
            UsageSyncWorker.sync(ctx)
        } catch (e: Exception) {
            Log.w(TAG, "Pre-webhook usage sync failed", e)
        }

        val db = HistoryDatabase.get(ctx)
        val coordinator = WebhookSyncCoordinator(
            intervalDao = db.getUsageIntervalDao(),
            screenEventDao = db.getScreenEventDao(),
            configStore = WebhookConfigStore.of(ctx),
            transport = transportFactory(),
            labelResolver = PackageManagerAppLabelResolver(ctx),
            appMetadataResolver = PackageManagerAppMetadataResolver(ctx, db.getAppColorDao())
        )

        val forceRun = inputData.getBoolean(INPUT_FORCE_RUN, false)
        when (val outcome = coordinator.sync(ignoreEnabledFlag = forceRun)) {
            is WebhookSyncOutcome.Success, WebhookSyncOutcome.Disabled -> Result.success()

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
                Result.retry()
            }
        }
    }

    companion object {
        private const val TAG = "WebhookSyncWorker"
        private const val ALERT_FAILURE_THRESHOLD = 3
        const val WORK_NAME = "webhook_sync"
        const val INPUT_FORCE_RUN = "force_run"

        internal var transportFactory: () -> WebhookTransport = { HttpsWebhookTransport() }

        @JvmStatic
        fun schedule(context: Context, intervalHours: Long, wifiOnly: Boolean) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<WebhookSyncWorker>(intervalHours, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        @JvmStatic
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
