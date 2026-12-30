package com.greenart7c3.citrine.service

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.server.BackupInterval
import com.greenart7c3.citrine.server.Settings
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AutoBackupScheduleTest {
    private lateinit var db: AppDatabase
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        Settings.defaultValues()
        Citrine.isImportingEvents = false
        Citrine.job = null
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        Citrine.isImportingEvents = false
        Citrine.job = null
        Settings.defaultValues()
    }

    @Test
    fun isDueRespectsExactIntervalBoundariesForAllIntervals() {
        val lastBackup = 1_700_000_000L
        val expectedSeconds = mapOf(
            BackupInterval.DAILY to 86_400L,
            BackupInterval.WEEKLY to 604_800L,
            BackupInterval.MONTHLY to 2_592_000L,
        )

        expectedSeconds.forEach { (interval, seconds) ->
            assertEquals(seconds, interval.intervalSeconds)
            assertFalse(
                BackupSchedule.isDue(
                    autoBackupEnabled = true,
                    autoBackupFolder = "content://backups",
                    lastBackupSeconds = lastBackup,
                    interval = interval,
                    nowSeconds = lastBackup + seconds - 1L,
                    isImportingEvents = false,
                ),
            )
            assertTrue(
                BackupSchedule.isDue(
                    autoBackupEnabled = true,
                    autoBackupFolder = "content://backups",
                    lastBackupSeconds = lastBackup,
                    interval = interval,
                    nowSeconds = lastBackup + seconds,
                    isImportingEvents = false,
                ),
            )
        }
    }

    @Test
    fun isDueHandlesNeverBackedUpClockSkewAndPreconditions() {
        val now = 1_700_000_000L

        assertTrue(
            BackupSchedule.isDue(
                autoBackupEnabled = true,
                autoBackupFolder = "content://backups",
                lastBackupSeconds = 0L,
                interval = BackupInterval.WEEKLY,
                nowSeconds = now,
                isImportingEvents = false,
            ),
        )
        assertFalse(
            BackupSchedule.isDue(
                autoBackupEnabled = true,
                autoBackupFolder = "content://backups",
                lastBackupSeconds = now + 3_600L,
                interval = BackupInterval.DAILY,
                nowSeconds = now,
                isImportingEvents = false,
            ),
        )
        assertFalse(
            BackupSchedule.isDue(
                autoBackupEnabled = false,
                autoBackupFolder = "content://backups",
                lastBackupSeconds = 0L,
                interval = BackupInterval.DAILY,
                nowSeconds = now,
                isImportingEvents = false,
            ),
        )
        assertFalse(
            BackupSchedule.isDue(
                autoBackupEnabled = true,
                autoBackupFolder = "   ",
                lastBackupSeconds = 0L,
                interval = BackupInterval.DAILY,
                nowSeconds = now,
                isImportingEvents = false,
            ),
        )
        assertFalse(
            BackupSchedule.isDue(
                autoBackupEnabled = true,
                autoBackupFolder = "content://backups",
                lastBackupSeconds = 0L,
                interval = BackupInterval.DAILY,
                nowSeconds = now,
                isImportingEvents = true,
            ),
        )
    }

    @Test
    fun maintenanceCoordinatorPassesCurrentEpochSecondsToBackupDueCheck() = runBlocking {
        val coordinator = MaintenanceCoordinator(scope, EventCleanup(scope))
        val lastBackupSec = 1_700_000_000L
        val observedNowSeconds = AtomicLong(-1L)
        val startedBackups = AtomicInteger(0)

        val beforeDueMs = (lastBackupSec + BackupInterval.DAILY.intervalSeconds - 1L) * 1000L
        val firstJob = coordinator.scheduleCleanupAndBackup(
            database = db,
            historyDatabaseProvider = { null },
            nowMs = beforeDueMs,
            isAutoBackupDue = { nowSec ->
                observedNowSeconds.set(nowSec)
                BackupSchedule.isDue(
                    autoBackupEnabled = true,
                    autoBackupFolder = "content://backups",
                    lastBackupSeconds = lastBackupSec,
                    interval = BackupInterval.DAILY,
                    nowSeconds = nowSec,
                    isImportingEvents = false,
                )
            },
            isBackupIdle = { true },
            startAutoBackup = { startedBackups.incrementAndGet() },
        )
        assertNotNull(firstJob)
        firstJob?.join()
        assertEquals(beforeDueMs / 1000L, observedNowSeconds.get())
        assertEquals(0, startedBackups.get())

        val atDueMs = (lastBackupSec + BackupInterval.DAILY.intervalSeconds) * 1000L
        val secondJob = coordinator.scheduleCleanupAndBackup(
            database = db,
            historyDatabaseProvider = { null },
            nowMs = atDueMs,
            isAutoBackupDue = { nowSec ->
                observedNowSeconds.set(nowSec)
                BackupSchedule.isDue(
                    autoBackupEnabled = true,
                    autoBackupFolder = "content://backups",
                    lastBackupSeconds = lastBackupSec,
                    interval = BackupInterval.DAILY,
                    nowSeconds = nowSec,
                    isImportingEvents = false,
                )
            },
            isBackupIdle = { true },
            startAutoBackup = { startedBackups.incrementAndGet() },
        )
        assertNotNull(secondJob)
        secondJob?.join()
        assertEquals(atDueMs / 1000L, observedNowSeconds.get())
        assertEquals(1, startedBackups.get())
    }
}
