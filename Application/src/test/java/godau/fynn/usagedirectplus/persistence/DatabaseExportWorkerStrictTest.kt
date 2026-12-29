package godau.fynn.usagedirectplus.persistence

import android.app.AppOpsManager
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Looper
import android.os.Process
import androidx.documentfile.provider.DocumentFile
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import java.io.File
import java.io.IOException
import java.util.zip.GZIPInputStream

@RunWith(RobolectricTestRunner::class)
class DatabaseExportWorkerStrictTest {

    private lateinit var context: Context
    private lateinit var exportDir: File
    private lateinit var defaultResolver: (Context, Uri) -> DocumentFile?

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        defaultResolver = DatabaseExportWorker.directoryResolver
        HistoryDatabase.resetInstanceForTesting()
        deleteDbFiles()
        prefs().edit().clear().commit()
        exportDir = File(System.getProperty("java.io.tmpdir"), "udp_wrk_${System.nanoTime()}").apply { mkdirs() }

        val config = Configuration.Builder()
            .setExecutor(SynchronousExecutor())
            .build()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, config)

        // Deny Usage Access during export worker tests so pre-export sync doesn't hit empty shadow UsageStatsManager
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
        DatabaseExportWorker.directoryResolver = defaultResolver
        HistoryDatabase.resetInstanceForTesting()
        deleteDbFiles()
        prefs().edit().clear().commit()
        exportDir.deleteRecursively()
    }

    private fun prefs() = context.getSharedPreferences(HistoryDatabase.DATABASE_NAME, Context.MODE_PRIVATE)

    private fun deleteDbFiles() {
        val base = context.getDatabasePath(HistoryDatabase.DATABASE_NAME)
        base.delete()
        File("${base.path}-wal").delete()
        File("${base.path}-shm").delete()
        File("${base.path}-journal").delete()
    }

    private fun seedWalDb() {
        val db = Room.databaseBuilder(context, HistoryDatabase::class.java, HistoryDatabase.DATABASE_NAME)
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .allowMainThreadQueries()
            .build()
        HistoryDatabase.setInstanceForTesting(db)
        db.getUsageIntervalDao().insertNonOverlapping(listOf(UsageInterval(10_000L, 70_000L, "com.worker.app")))
        db.getScreenEventDao().insert(listOf(ScreenEvent(10_000L, ScreenEvent.KEYGUARD_HIDDEN)))
    }

    @Test
    fun doWork_allFourModesExportValidSqlite() = runBlocking {
        seedWalDb()
        val combos = listOf(
            false to false,
            false to true,
            true to false,
            true to true
        )

        for ((fixed, compress) in combos) {
            exportDir.listFiles()?.forEach { it.delete() }
            prefs().edit()
                .putString(DatabaseExportWorker.PREF_EXPORT_URI, Uri.fromFile(exportDir).toString())
                .putBoolean(DatabaseExportWorker.PREF_EXPORT_FIXED_FILENAME, fixed)
                .putBoolean(DatabaseExportWorker.PREF_EXPORT_COMPRESS, compress)
                .putBoolean(DatabaseExportWorker.PREF_EXPORT_REMOVE_OLD, false)
                .commit()

            val worker = TestListenableWorkerBuilder<DatabaseExportWorker>(context).build()
            val result = worker.doWork()

            assertThat(result).isEqualTo(ListenableWorker.Result.success())
            assertThat(prefs().getString(DatabaseExportWorker.PREF_LAST_EXPORT_STATUS, null)).isEqualTo("OK")
            assertThat(prefs().getLong(DatabaseExportWorker.PREF_LAST_EXPORT_BYTES, 0L)).isGreaterThan(0L)
            assertThat(prefs().getInt(DatabaseExportWorker.PREF_EXPORT_FAILURES, -1)).isEqualTo(0)

            val exportedFiles = exportDir.listFiles().orEmpty()
            assertThat(exportedFiles).hasLength(1)
            val exported = exportedFiles[0]
            if (compress) assertThat(exported.name).endsWith(".sqlite3.gz")
            else assertThat(exported.name).endsWith(".sqlite3")

            val sqliteFile = if (compress) {
                File(exportDir, "check_${fixed}_${compress}.sqlite3").also { out ->
                    GZIPInputStream(exported.inputStream()).use { gz ->
                        out.outputStream().use { gz.copyTo(it) }
                    }
                }
            } else exported

            SQLiteDatabase.openDatabase(sqliteFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { ro ->
                ro.rawQuery("PRAGMA integrity_check", null).use { c ->
                    c.moveToFirst(); assertThat(c.getString(0)).isEqualTo("ok")
                }
                ro.rawQuery("SELECT COUNT(*) FROM usageIntervals", null).use { c ->
                    c.moveToFirst(); assertThat(c.getLong(0)).isEqualTo(1L)
                }
                ro.rawQuery("SELECT COUNT(*) FROM screenEvents", null).use { c ->
                    c.moveToFirst(); assertThat(c.getLong(0)).isEqualTo(1L)
                }
            }
        }
    }

    @Test
    fun doWork_removeOldKeepsCurrentFixedAndUnrelated() = runBlocking {
        seedWalDb()
        val oldRaw = File(exportDir, "usageDirectPlus-2026-12-01_120000.sqlite3").apply { writeText("old1") }
        val oldGz = File(exportDir, "usageDirectPlus-2026-12-02_120000.sqlite3.gz").apply { writeText("old2") }
        val fixedFile = File(exportDir, "usageDirectPlus.sqlite3").apply { writeText("fixed") }
        val unrelated = File(exportDir, "notes.txt").apply { writeText("keep") }

        prefs().edit()
            .putString(DatabaseExportWorker.PREF_EXPORT_URI, Uri.fromFile(exportDir).toString())
            .putBoolean(DatabaseExportWorker.PREF_EXPORT_FIXED_FILENAME, false)
            .putBoolean(DatabaseExportWorker.PREF_EXPORT_COMPRESS, true)
            .putBoolean(DatabaseExportWorker.PREF_EXPORT_REMOVE_OLD, true)
            .commit()

        val result = TestListenableWorkerBuilder<DatabaseExportWorker>(context).build().doWork()

        assertThat(prefs().getString(DatabaseExportWorker.PREF_LAST_EXPORT_STATUS, null)).isEqualTo("OK")
        assertThat(result).isEqualTo(ListenableWorker.Result.success())
        assertThat(oldRaw.exists()).isFalse()
        assertThat(oldGz.exists()).isFalse()
        assertThat(fixedFile.exists()).isTrue()
        assertThat(unrelated.exists()).isTrue()
        val remaining = exportDir.listFiles().orEmpty().map { it.name }
        assertThat(remaining).hasSize(3) // new timestamped gz + fixedFile + unrelated
    }

    @Test
    fun doWork_missingOrRevokedSafUriFailsCleanly() = runBlocking {
        // 1. Missing URI pref
        val r1 = TestListenableWorkerBuilder<DatabaseExportWorker>(context).build().doWork()
        assertThat(r1).isEqualTo(ListenableWorker.Result.failure())

        // 2. Resolver throws SecurityException (SAF permission revoked)
        prefs().edit().putString(DatabaseExportWorker.PREF_EXPORT_URI, "content://revoked/tree").commit()
        DatabaseExportWorker.directoryResolver = { _, _ -> throw SecurityException("Permission revoked") }
        val r2 = TestListenableWorkerBuilder<DatabaseExportWorker>(context).build().doWork()
        assertThat(r2).isEqualTo(ListenableWorker.Result.failure())
        assertThat(prefs().getString(DatabaseExportWorker.PREF_LAST_EXPORT_STATUS, "")).contains("revoked")

        // 3. Directory exists()==false or canWrite()==false
        val unWritable = mockk<DocumentFile> {
            every { exists() } returns true
            every { canWrite() } returns false
        }
        DatabaseExportWorker.directoryResolver = { _, _ -> unWritable }
        val r3 = TestListenableWorkerBuilder<DatabaseExportWorker>(context).build().doWork()
        assertThat(r3).isEqualTo(ListenableWorker.Result.failure())
    }

    @Test
    fun doWork_transientIoRetriesAndKeepsOldExports() = runBlocking {
        seedWalDb()
        val oldDoc = mockk<DocumentFile>(relaxed = true) {
            every { name } returns "usageDirectPlus-2026-12-01_120000.sqlite3"
            every { uri } returns Uri.parse("content://mock/old")
        }
        val failingDir = mockk<DocumentFile> {
            every { exists() } returns true
            every { canWrite() } returns true
            every { findFile(any()) } returns null
            every { createFile(any(), any()) } returns null // triggers IOException inside exportToDirectory
            every { listFiles() } returns arrayOf(oldDoc)
        }
        DatabaseExportWorker.directoryResolver = { _, _ -> failingDir }

        prefs().edit()
            .putString(DatabaseExportWorker.PREF_EXPORT_URI, "content://mock/dir")
            .putBoolean(DatabaseExportWorker.PREF_EXPORT_REMOVE_OLD, true)
            .commit()

        val r1 = TestListenableWorkerBuilder<DatabaseExportWorker>(context).build().doWork()
        val r2 = TestListenableWorkerBuilder<DatabaseExportWorker>(context).build().doWork()

        assertThat(r1).isEqualTo(ListenableWorker.Result.retry())
        assertThat(r2).isEqualTo(ListenableWorker.Result.retry())
        assertThat(prefs().getInt(DatabaseExportWorker.PREF_EXPORT_FAILURES, 0)).isEqualTo(2)
        verify(exactly = 0) { oldDoc.delete() }
    }

    @Test
    fun scheduleAndCancelManageUniquePeriodicWorkCleanly() {
        val wm = WorkManager.getInstance(context)

        DatabaseExportWorker.schedule(context, 12L)
        val enqueued = wm.getWorkInfosForUniqueWork(DatabaseExportWorker.WORK_NAME).get()
        assertThat(enqueued).hasSize(1)
        assertThat(enqueued[0].state).isIn(listOf(WorkInfo.State.ENQUEUED, WorkInfo.State.RUNNING))

        DatabaseExportWorker.cancel(context)
        val cancelled = wm.getWorkInfosForUniqueWork(DatabaseExportWorker.WORK_NAME).get()
        assertThat(cancelled[0].state).isEqualTo(WorkInfo.State.CANCELLED)
    }
}
