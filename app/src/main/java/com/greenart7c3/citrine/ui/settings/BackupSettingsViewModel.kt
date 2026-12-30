package com.greenart7c3.citrine.ui.settings

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.R
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.server.BackupInterval
import com.greenart7c3.citrine.server.Settings
import com.greenart7c3.citrine.service.LocalPreferences
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BackupSettingsViewModel internal constructor(
    private val saveSettings: (Settings) -> Unit,
    private val applyDelayMs: Long = DEFAULT_APPLY_DELAY_MS,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ViewModel() {
    var isLoading by mutableStateOf(false)
        private set
    var autoBackup by mutableStateOf(Settings.autoBackup)
        private set
    var autoBackupFolder by mutableStateOf(Settings.autoBackupFolder)
        private set
    var autoBackupInterval by mutableStateOf(Settings.autoBackupInterval)
        private set
    var deleteOldBackups by mutableStateOf(Settings.autoBackupDeleteOldFiles)
    var backupsToKeep by mutableStateOf(TextFieldValue(Settings.autoBackupKeepCount.toString()))

    /** Turns auto backup on into the picked folder. */
    fun enableAutoBackup(folderUri: String) {
        autoBackup = true
        autoBackupFolder = folderUri
    }

    /** Re-enables auto backup when a folder is already configured; returns false when the caller must open the picker. */
    fun enableWithExistingFolder(): Boolean {
        if (autoBackupFolder.isBlank()) return false
        autoBackup = true
        return true
    }

    fun disableAutoBackup() {
        autoBackup = false
    }

    /** Selects the backup frequency by index into [BackupInterval.entries]. */
    fun selectInterval(index: Int) {
        BackupInterval.entries.getOrNull(index)?.let {
            autoBackupInterval = it
        }
    }

    /** Validates the backup setup and persists it when valid; returns the first validation error resource or null. */
    @StringRes
    fun applyChanges(onApplyChanges: () -> Unit): Int? {
        if (isLoading) return null
        val parsedKeepCount = parseKeepCount()
        val error = when {
            autoBackup && autoBackupFolder.isBlank() -> R.string.backup_folder_required
            autoBackup && deleteOldBackups && parsedKeepCount == null -> R.string.invalid_backups_to_keep
            else -> null
        }
        if (error == null) {
            save(parsedKeepCount, onApplyChanges)
        }
        return error
    }

    private fun parseKeepCount(): Int? {
        val trimmed = backupsToKeep.text.trim()
        if (trimmed.isEmpty() || !trimmed.all { it in '0'..'9' }) return null
        return trimmed.toIntOrNull()?.takeIf { it >= 1 }
    }

    private fun save(parsedKeepCount: Int?, onApplyChanges: () -> Unit) {
        isLoading = true
        if (parsedKeepCount != null) {
            backupsToKeep = TextFieldValue(parsedKeepCount.toString())
        }
        viewModelScope.launch(ioDispatcher) {
            try {
                Settings.autoBackup = autoBackup
                Settings.autoBackupFolder = autoBackupFolder
                Settings.autoBackupInterval = autoBackupInterval
                Settings.autoBackupDeleteOldFiles = deleteOldBackups
                if (parsedKeepCount != null) {
                    Settings.autoBackupKeepCount = parsedKeepCount
                }
                saveSettings(Settings)
                onApplyChanges()
                if (applyDelayMs > 0L) {
                    delay(applyDelayMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(Citrine.TAG, "Error saving backup settings", e)
            } finally {
                isLoading = false
            }
        }
    }

    companion object {
        private const val DEFAULT_APPLY_DELAY_MS = 1500L

        fun factory(appContext: Context): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                BackupSettingsViewModel(
                    saveSettings = { settings ->
                        LocalPreferences.saveSettingsToEncryptedStorage(settings, appContext)
                    },
                )
            }
        }
    }
}
