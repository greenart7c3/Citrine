package com.greenart7c3.citrine.service

import com.greenart7c3.citrine.server.BackupInterval

internal object BackupSchedule {
    fun isDue(
        autoBackupEnabled: Boolean,
        autoBackupFolder: String,
        lastBackupSeconds: Long,
        interval: BackupInterval,
        nowSeconds: Long,
        isImportingEvents: Boolean,
    ): Boolean {
        if (!autoBackupEnabled || isImportingEvents) return false
        if (autoBackupFolder.isBlank()) return false
        if (lastBackupSeconds <= 0L) return true
        return (nowSeconds - lastBackupSeconds) >= interval.intervalSeconds
    }
}
