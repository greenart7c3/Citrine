package com.greenart7c3.citrine.service

import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.database.AppDatabase
import com.vitorpamplona.quartz.utils.TimeUtils
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class MaintenanceCoordinator(
    private val scope: CoroutineScope,
    private val eventCleanup: EventCleanup,
    private val ageRetentionIntervalMs: Long = DEFAULT_AGE_RETENTION_INTERVAL_MS,
) {
    private val inFlight = AtomicBoolean(false)

    @Volatile
    private var lastAgeRetentionMs: Long = 0L

    fun scheduleCleanupAndBackup(
        database: AppDatabase,
        historyDatabaseProvider: () -> AppDatabase?,
        nowMs: Long,
        isAutoBackupDue: (Long) -> Boolean,
        isBackupIdle: () -> Boolean,
        startAutoBackup: (AppDatabase) -> Unit,
    ): Job? {
        if (Citrine.isImportingEvents || !inFlight.compareAndSet(false, true)) return null
        return scope.launch(Dispatchers.IO) {
            try {
                val runAgeRetention = lastAgeRetentionMs == 0L || (nowMs - lastAgeRetentionMs) >= ageRetentionIntervalMs
                val ranCleanup = eventCleanup.eventsToDelete(
                    database = database,
                    historyDatabase = historyDatabaseProvider(),
                    runAgeRetention = runAgeRetention,
                )
                if (ranCleanup && runAgeRetention) {
                    lastAgeRetentionMs = nowMs
                }
                if (ranCleanup && isAutoBackupDue(TimeUtils.oneWeekAgo()) && isBackupIdle()) {
                    startAutoBackup(database)
                }
            } finally {
                inFlight.set(false)
            }
        }
    }

    private companion object {
        const val DEFAULT_AGE_RETENTION_INTERVAL_MS = 60L * 60 * 1000
    }
}
