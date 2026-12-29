package godau.fynn.usagedirectplus.persistence

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.os.Process
import android.os.UserManager
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.truth.Truth.assertThat
import godau.fynn.usagedirectplus.webhook.WebhookConfig
import godau.fynn.usagedirectplus.webhook.WebhookConfigStore
import godau.fynn.usagedirectplus.webhook.WebhookSyncWorker
import godau.fynn.usagedirectplus.wrapper.EventLogWrapper
import godau.fynn.usagedirectplus.wrapper.UsageStatsManagerWrapper
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class UsageSyncAndColorOsHardeningTest {

    private lateinit var context: Context
    private lateinit var db: HistoryDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        HistoryDatabase.resetInstanceForTesting()
        context.getSharedPreferences(HistoryDatabase.DATABASE_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()

        db = Room.inMemoryDatabaseBuilder(context, HistoryDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        HistoryDatabase.setInstanceForTesting(db)

        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)

        setUsageAccessGranted(true)
        setUserUnlocked(true)
    }

    @After
    fun tearDown() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        HistoryDatabase.resetInstanceForTesting()
        context.getSharedPreferences(HistoryDatabase.DATABASE_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(WebhookConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun setUsageAccessGranted(granted: Boolean) {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (granted) AppOpsManager.MODE_ALLOWED else AppOpsManager.MODE_IGNORED
        Shadows.shadowOf(appOps).setMode(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName,
            mode
        )
    }

    private fun setUserUnlocked(unlocked: Boolean) {
        val um = context.getSystemService(Context.USER_SERVICE) as UserManager
        Shadows.shadowOf(um).setUserUnlocked(unlocked)
    }

    private fun prefs() = context.getSharedPreferences(HistoryDatabase.DATABASE_NAME, Context.MODE_PRIVATE)

    @Test
    fun missingUsageStatsPermissionReturnsPermissionDeniedWithoutAdvancingLastWrite() {
        val previousLastWrite = 1_800_000_000_000L
        prefs().edit().putLong(UsageSyncWorker.PREF_LAST_WRITE, previousLastWrite).commit()
        setUsageAccessGranted(false)

        assertThat(UsageStatsManagerWrapper.isPermissionGranted(context)).isFalse()

        val result = UsageSyncWorker.sync(context, mockk(relaxed = true), nowMs = previousLastWrite + 3_600_000L)

        assertThat(result).isEqualTo(SyncResult.PermissionDenied)
        assertThat(prefs().getLong(UsageSyncWorker.PREF_LAST_WRITE, 0L)).isEqualTo(previousLastWrite)
        assertThat(prefs().getString(UsageSyncWorker.PREF_LAST_SYNC_STATUS, "")).contains("revoked")
    }

    @Test
    fun directBootLockedUserSkipsSyncWithoutAdvancingLastWriteAndWorkerRetries() = runBlocking {
        val previousLastWrite = 1_800_000_000_000L
        prefs().edit().putLong(UsageSyncWorker.PREF_LAST_WRITE, previousLastWrite).commit()
        setUserUnlocked(false)

        val outcome = UsageSyncWorker.sync(context, mockk(relaxed = true), nowMs = previousLastWrite + 60_000L)
        assertThat(outcome).isInstanceOf(SyncResult.Skipped::class.java)
        assertThat(prefs().getLong(UsageSyncWorker.PREF_LAST_WRITE, 0L)).isEqualTo(previousLastWrite)

        val worker = TestListenableWorkerBuilder<UsageSyncWorker>(context).build()
        val workResult = worker.doWork()
        assertThat(workResult).isEqualTo(ListenableWorker.Result.retry())
    }

    @Test
    fun firstRunClampsLookbackToTenDaysNeverQuerying1970() {
        val utc = ZoneOffset.UTC
        val today = LocalDate.of(2027, 4, 15)
        val nowMs = today.atTime(12, 0).atZone(utc).toInstant().toEpochMilli()
        val expectedMinStart = today.minusDays(UsageSyncWorker.MAX_LOOKBACK_DAYS)
            .atStartOfDay(utc).toInstant().toEpochMilli()

        val queriedRanges = mutableListOf<Pair<Long, Long>>()
        val wrapper = mockk<EventLogWrapper>()
        every { wrapper.getForegroundStatsByTimestamps(any(), any()) } answers {
            val s = firstArg<Long>()
            val e = secondArg<Long>()
            queriedRanges += s to e
            emptyList()
        }

        val result = UsageSyncWorker.sync(context, wrapper, nowMs = nowMs, zone = utc)

        assertThat(result).isInstanceOf(SyncResult.Success::class.java)
        assertThat(queriedRanges).isNotEmpty()
        assertThat(queriedRanges.first().first).isEqualTo(expectedMinStart)
        assertThat(queriedRanges.last().second).isEqualTo(nowMs)
        // 11 day windows: [today-10 .. today]
        assertThat(queriedRanges).hasSize(11)
        assertThat(prefs().getLong(UsageSyncWorker.PREF_LAST_WRITE, 0L)).isEqualTo(nowMs)
    }

    @Test
    fun multiDayGapAfterColorOsKillRecoversFullWindowWithoutDuplicatesOrHiddenReset() {
        val utc = ZoneOffset.UTC
        val day1 = LocalDate.of(2027, 6, 1)
        val day30 = LocalDate.of(2027, 7, 1) // 30-day gap after ColorOS kill
        val day1Noon = day1.atTime(12, 0).atZone(utc).toInstant().toEpochMilli()
        val day30Noon = day30.atTime(12, 0).atZone(utc).toInstant().toEpochMilli()

        // Seed existing old day1 data + a hidden app on day25
        val day25 = day30.minusDays(5)
        val day25Start = day25.atStartOfDay(utc).toInstant().toEpochMilli()
        db.getUsageStatsDao().insert(
            listOf(
                SimpleUsageStat(day1.toEpochDay(), 120_000L, "com.old", false),
                SimpleUsageStat(day25.toEpochDay(), 10_000L, "com.hidden.app", true)
            )
        )
        prefs().edit().putLong(UsageSyncWorker.PREF_LAST_WRITE, day1Noon).commit()

        val wrapper = mockk<EventLogWrapper>()
        every { wrapper.getForegroundStatsByTimestamps(any(), any()) } answers {
            val s = firstArg<Long>()
            val e = secondArg<Long>()
            if (day25Start in s until e) {
                listOf(
                    ComponentForegroundStat(day25Start + 1_000L, day25Start + 61_000L, "com.hidden.app"),
                    ComponentForegroundStat(day25Start + 70_000L, day25Start + 130_000L, "com.visible.app")
                )
            } else emptyList()
        }

        val res1 = UsageSyncWorker.sync(context, wrapper, nowMs = day30Noon, zone = utc)
        assertThat(res1).isInstanceOf(SyncResult.Success::class.java)

        // Old day1 data must NEVER be deleted
        assertThat(db.getUsageStatsDao().getTotalTimeUsed(day1.toEpochDay())).isEqualTo(120_000L)
        // Day25 hidden app MUST stay hidden while visible app is counted
        assertThat(db.getUsageStatsDao().getHiddenAmount()).isEqualTo(1)
        assertThat(db.getUsageStatsDao().getTotalTimeUsed(day25.toEpochDay())).isEqualTo(60_000L)

        // Re-sync 1 minute later (5-minute overlap lookback re-queries same window) -> 100% idempotent
        val res2 = UsageSyncWorker.sync(context, wrapper, nowMs = day30Noon + 60_000L, zone = utc)
        assertThat(res2).isInstanceOf(SyncResult.Success::class.java)
        assertThat(db.getUsageIntervalDao().getCount()).isEqualTo(2)
        assertThat(db.getUsageStatsDao().getTotalTimeUsed(day25.toEpochDay())).isEqualTo(60_000L)
    }

    @Test
    fun syncCrossMidnightAndDstDaysAttributesExactDurationsWithoutDoubleCount() {
        val ny = ZoneId.of("America/New_York")
        // DST spring-forward weekend: 2027-03-13 -> 2027-03-14 (23h day)
        val day1 = LocalDate.of(2027, 3, 13)
        val day2 = LocalDate.of(2027, 3, 14)
        val d1Start = day1.atStartOfDay(ny).toInstant().toEpochMilli()
        val d2Start = day2.atStartOfDay(ny).toInstant().toEpochMilli()
        val nowMs = day2.atTime(10, 0).atZone(ny).toInstant().toEpochMilli()

        prefs().edit().putLong(UsageSyncWorker.PREF_LAST_WRITE, d1Start + 1_000L).commit()

        val crossMidnight = ComponentForegroundStat(d2Start - 10L * 60_000L, d2Start + 20L * 60_000L, "com.midnight")
        val wrapper = mockk<EventLogWrapper>()
        every { wrapper.getForegroundStatsByTimestamps(any(), any()) } answers {
            val s = firstArg<Long>()
            val e = secondArg<Long>()
            if (crossMidnight.beginTime < e && crossMidnight.endTime > s) listOf(crossMidnight) else emptyList()
        }

        val outcome = UsageSyncWorker.sync(context, wrapper, nowMs = nowMs, zone = ny)

        assertThat(outcome).isInstanceOf(SyncResult.Success::class.java)
        assertThat(db.getUsageIntervalDao().getCount()).isEqualTo(1)
        assertThat(db.getUsageStatsDao().getTotalTimeUsed(day1.toEpochDay())).isEqualTo(10L * 60_000L)
        assertThat(db.getUsageStatsDao().getTotalTimeUsed(day2.toEpochDay())).isEqualTo(20L * 60_000L)
        assertThat(db.getUsageStatsDao().getTotalTimeUsed()).isEqualTo(30L * 60_000L)
    }

    @Test
    fun syncFailurePreservesLastWriteWithoutDataLoss() {
        val prev = 1_800_000_000_000L
        prefs().edit().putLong(UsageSyncWorker.PREF_LAST_WRITE, prev).commit()

        val failingWrapper = mockk<EventLogWrapper>()
        every { failingWrapper.getForegroundStatsByTimestamps(any(), any()) } throws RuntimeException("binder died")

        val result = UsageSyncWorker.sync(context, failingWrapper, nowMs = prev + 120_000L)

        assertThat(result).isInstanceOf(SyncResult.Failure::class.java)
        assertThat(prefs().getLong(UsageSyncWorker.PREF_LAST_WRITE, 0L)).isEqualTo(prev)
        assertThat(prefs().getString(UsageSyncWorker.PREF_LAST_SYNC_STATUS, "")).contains("binder died")
    }

    @Test
    fun bootReceiverReschedulesSyncAndExportOnlyWhenEnabledAndConfigured() {
        val receiver = BootReceiver()
        val wm = WorkManager.getInstance(context)

        // 1. Unrelated action -> nothing scheduled
        receiver.onReceive(context, Intent("com.example.UNRELATED"))
        assertThat(wm.getWorkInfosForUniqueWork(UsageSyncWorker.WORK_NAME).get()).isEmpty()
        assertThat(wm.getWorkInfosForUniqueWork(DatabaseExportWorker.WORK_NAME).get()).isEmpty()

        // 2. BOOT_COMPLETED with export disabled -> schedules ONLY UsageSyncWorker
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val syncInfos = wm.getWorkInfosForUniqueWork(UsageSyncWorker.WORK_NAME).get()
        assertThat(syncInfos).hasSize(1)
        assertThat(syncInfos[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        assertThat(wm.getWorkInfosForUniqueWork(DatabaseExportWorker.WORK_NAME).get()).isEmpty()

        // 3. MY_PACKAGE_REPLACED / TIMEZONE_CHANGED / TIME_SET with export enabled + URI -> schedules BOTH
        prefs().edit()
            .putBoolean(DatabaseExportWorker.PREF_EXPORT_ENABLED, true)
            .putString(DatabaseExportWorker.PREF_EXPORT_URI, "content://tree/backup")
            .putLong(DatabaseExportWorker.PREF_EXPORT_INTERVAL_HOURS, 12L)
            .commit()

        for (action in listOf(Intent.ACTION_MY_PACKAGE_REPLACED, Intent.ACTION_TIMEZONE_CHANGED, Intent.ACTION_TIME_CHANGED)) {
            receiver.onReceive(context, Intent(action))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val exportInfos = wm.getWorkInfosForUniqueWork(DatabaseExportWorker.WORK_NAME).get()
            assertThat(exportInfos).hasSize(1)
            assertThat(exportInfos[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        }
    }

    @Test
    fun bootReceiverReschedulesWebhookOnlyWhenEnabledAndValid() {
        val receiver = BootReceiver()
        val wm = WorkManager.getInstance(context)
        val webhookStore = WebhookConfigStore.of(context)

        // 1. Disabled -> not scheduled
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME).get()).isEmpty()

        // 2. Enabled but invalid (http:// and missing credentials) -> not scheduled
        webhookStore.saveConfig(
            WebhookConfig(enabled = true, endpointUrl = "http://example.com/ingest")
        )
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME).get()).isEmpty()

        // 3. Enabled and valid (>= 15 min) -> periodic work scheduled
        webhookStore.saveConfig(
            WebhookConfig(
                enabled = true,
                endpointUrl = "https://example.com/ingest",
                hmacSecret = "boot-secret",
                intervalMinutes = 720L,
                wifiOnly = true
            )
        )
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val webhookInfos = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME).get()
        assertThat(webhookInfos).hasSize(1)
        assertThat(webhookInfos[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))

        // 4. Enabled and valid (< 15 min) -> fast chained one-time work scheduled
        webhookStore.saveConfig(
            WebhookConfig(
                enabled = true,
                endpointUrl = "https://example.com/ingest",
                hmacSecret = "boot-secret",
                intervalMinutes = 5L,
                wifiOnly = false
            )
        )
        receiver.onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val fastInfos = wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME_FAST).get()
        assertThat(fastInfos).hasSize(1)
        assertThat(fastInfos[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))
        assertThat(wm.getWorkInfosForUniqueWork(WebhookSyncWorker.WORK_NAME).get()[0].state)
            .isEqualTo(WorkInfo.State.CANCELLED)
    }
}
