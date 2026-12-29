package godau.fynn.usagedirectplus.webhook

import android.app.AppOpsManager
import android.content.Context
import android.os.Looper
import android.os.Process
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.google.common.truth.Truth.assertThat
import godau.fynn.usagedirectplus.persistence.HistoryDatabase
import godau.fynn.usagedirectplus.persistence.UsageInterval
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class WebhookSyncWorkerTest {

    private lateinit var context: Context
    private lateinit var db: HistoryDatabase
    private lateinit var store: WebhookConfigStore
    private lateinit var defaultTransportFactory: () -> WebhookTransport

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        defaultTransportFactory = WebhookSyncWorker.transportFactory
        WebhookSyncWorker.transportFactory = { WebhookTransport { WebhookResponse(200) } }
        HistoryDatabase.resetInstanceForTesting()
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()

        db = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        HistoryDatabase.setInstanceForTesting(db)
        store = WebhookConfigStore.of(context)

        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)

        // Deny Usage Access so pre-webhook UsageSyncWorker.sync returns immediately in unit tests.
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        Shadows.shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            AppOpsManager.MODE_IGNORED
        )
    }

    @After
    fun tearDown() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        WebhookSyncWorker.transportFactory = defaultTransportFactory
        HistoryDatabase.resetInstanceForTesting()
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun seedValidConfig(
        enabled: Boolean = true,
        intervalMinutes: Long = 720L,
        includeAppMetadata: Boolean = true
    ) {
        store.saveConfig(
            WebhookConfig(
                enabled = enabled,
                endpointUrl = "https://example.com/ingest",
                hmacSecret = "worker-secret",
                deviceId = "worker-device",
                intervalMinutes = intervalMinutes,
                wifiOnly = true,
                includeAppMetadata = includeAppMetadata
            )
        )
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(1_000L, 5_000L, "com.worker.pkg")))
    }

    @Test
    fun doWorkMapsCoordinatorOutcomesAndHonorsForceRun() = runBlocking {
        seedValidConfig(enabled = true)
        var calls = 0

        // Success -> Result.success()
        WebhookSyncWorker.transportFactory = { WebhookTransport { calls++; WebhookResponse(200) } }
        val successResult = TestListenableWorkerBuilder<WebhookSyncWorker>(context).build().doWork()
        assertThat(successResult).isEqualTo(ListenableWorker.Result.success())
        assertThat(calls).isEqualTo(1)

        // Transient failure -> Result.retry()
        store.resetCursor()
        WebhookSyncWorker.transportFactory = { WebhookTransport { WebhookResponse(503, "down") } }
        val retryResult = TestListenableWorkerBuilder<WebhookSyncWorker>(context).build().doWork()
        assertThat(retryResult).isEqualTo(ListenableWorker.Result.retry())

        // Permanent failure -> Result.failure()
        WebhookSyncWorker.transportFactory = { WebhookTransport { WebhookResponse(401, "unauthorized") } }
        val failResult = TestListenableWorkerBuilder<WebhookSyncWorker>(context).build().doWork()
        assertThat(failResult).isEqualTo(ListenableWorker.Result.failure())

        // Disabled with force_run=true still executes delivery
        seedValidConfig(enabled = false)
        store.resetCursor()
        calls = 0
        WebhookSyncWorker.transportFactory = { WebhookTransport { calls++; WebhookResponse(200) } }
        val forcedResult = TestListenableWorkerBuilder<WebhookSyncWorker>(context)
            .setInputData(workDataOf(WebhookSyncWorker.INPUT_FORCE_RUN to true))
            .build()
            .doWork()
        assertThat(forcedResult).isEqualTo(ListenableWorker.Result.success())
        assertThat(calls).isEqualTo(1)
    }

    @Test
    fun scheduleAndCancelManagePeriodicAndFastOneTimeWork() {
        val wm = WorkManager.getInstance(context)

        // >= 15 min -> periodic work on WORK_NAME, fast work absent/cancelled
        WebhookSyncWorker.schedule(context, intervalMinutes = 720L, wifiOnly = true)
        val wifiInfos = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME).get()
        assertThat(wifiInfos).hasSize(1)
        assertThat(wifiInfos[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        assertThat(wifiInfos[0].constraints.requiredNetworkType).isEqualTo(NetworkType.UNMETERED)
        assertThat(wifiInfos[0].constraints.requiresBatteryNotLow()).isTrue()

        // Switch to < 15 min -> cancels periodic WORK_NAME and enqueues fast one-time work on WORK_NAME_FAST
        WebhookSyncWorker.schedule(context, intervalMinutes = 5L, wifiOnly = false)
        val periodicAfterFast = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME).get()
        assertThat(periodicAfterFast[0].state).isEqualTo(WorkInfo.State.CANCELLED)

        val fastInfos = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()
        assertThat(fastInfos).hasSize(1)
        assertThat(fastInfos[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        assertThat(fastInfos[0].constraints.requiredNetworkType).isEqualTo(NetworkType.CONNECTED)
        assertThat(fastInfos[0].constraints.requiresBatteryNotLow()).isTrue()

        // Switch back to >= 15 min -> cancels WORK_NAME_FAST and restores periodic WORK_NAME
        WebhookSyncWorker.schedule(context, intervalMinutes = 15L, wifiOnly = false)
        val fastAfterPeriodic = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()
        assertThat(fastAfterPeriodic[0].state).isEqualTo(WorkInfo.State.CANCELLED)
        val connectedInfos = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME).get()
        assertThat(connectedInfos).hasSize(1)
        assertThat(connectedInfos[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        assertThat(connectedInfos[0].constraints.requiredNetworkType).isEqualTo(NetworkType.CONNECTED)
        assertThat(connectedInfos[0].constraints.requiresBatteryNotLow()).isTrue()

        // Cancel clears periodic, fast, and metadata flush queues
        seedValidConfig(enabled = true, intervalMinutes = 1L)
        WebhookSyncWorker.schedule(context, intervalMinutes = 1L, wifiOnly = false)
        WebhookSyncWorker.enqueueMetadataSync(context)
        WebhookSyncWorker.cancel(context)
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME).get()[0].state)
            .isEqualTo(WorkInfo.State.CANCELLED)
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()[0].state)
            .isEqualTo(WorkInfo.State.CANCELLED)
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_METADATA_FLUSH).get()[0].state)
            .isIn(listOf(WorkInfo.State.CANCELLED, WorkInfo.State.SUCCEEDED))
    }

    @Test
    fun doWorkReschedulesFastChainOnSuccessAndTransientFailureButStopsOnPermanentFailureOrDisabled() = runBlocking {
        val wm = WorkManager.getInstance(context)

        // 1. Success with intervalMinutes < 15 queues next fast job
        seedValidConfig(enabled = true, intervalMinutes = 5L)
        WebhookSyncWorker.transportFactory = { WebhookTransport { WebhookResponse(200) } }
        val okResult = TestListenableWorkerBuilder<WebhookSyncWorker>(context).build().doWork()
        assertThat(okResult).isEqualTo(ListenableWorker.Result.success())
        val afterOk = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()
        assertThat(afterOk).hasSize(1)
        assertThat(afterOk[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED))

        // Running again while ENQUEUED does not duplicate the queued fast job
        store.resetCursor()
        TestListenableWorkerBuilder<WebhookSyncWorker>(context).build().doWork()
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()).hasSize(1)

        // 2. Transient failure also preserves fast chain
        WebhookSyncWorker.cancel(context)
        store.resetCursor()
        WebhookSyncWorker.transportFactory = { WebhookTransport { WebhookResponse(503, "busy") } }
        val retryResult = TestListenableWorkerBuilder<WebhookSyncWorker>(context).build().doWork()
        assertThat(retryResult).isEqualTo(ListenableWorker.Result.retry())
        val afterRetry = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()
        assertThat(afterRetry.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }).isTrue()

        // 3. Permanent failure does NOT enqueue a new fast job
        WebhookSyncWorker.cancel(context)
        WebhookSyncWorker.transportFactory = { WebhookTransport { WebhookResponse(401, "unauthorized") } }
        val failResult = TestListenableWorkerBuilder<WebhookSyncWorker>(context).build().doWork()
        assertThat(failResult).isEqualTo(ListenableWorker.Result.failure())
        val afterFail = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()
        assertThat(afterFail.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }).isTrue()

        // 4. Disabled does NOT enqueue a new fast job
        WebhookSyncWorker.cancel(context)
        seedValidConfig(enabled = false, intervalMinutes = 5L)
        val disabledResult = TestListenableWorkerBuilder<WebhookSyncWorker>(context).build().doWork()
        assertThat(disabledResult).isEqualTo(ListenableWorker.Result.success())
        val afterDisabled = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()
        assertThat(afterDisabled.none { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }).isTrue()
    }

    @Test
    fun enqueueMetadataSyncRunsOnlyWhenEnabledMetadataOnAndValid() {
        val wm = WorkManager.getInstance(context)

        seedValidConfig(enabled = false, includeAppMetadata = true)
        WebhookSyncWorker.enqueueMetadataSync(context)
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_METADATA_FLUSH).get()).isEmpty()

        seedValidConfig(enabled = true, includeAppMetadata = false)
        WebhookSyncWorker.enqueueMetadataSync(context)
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_METADATA_FLUSH).get()).isEmpty()

        seedValidConfig(enabled = true, includeAppMetadata = true)
        WebhookSyncWorker.enqueueMetadataSync(context)
        val queued = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_METADATA_FLUSH).get()
        assertThat(queued).hasSize(1)
        assertThat(queued[0].state).isIn(
            listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING, WorkInfo.State.SUCCEEDED)
        )
    }
}
