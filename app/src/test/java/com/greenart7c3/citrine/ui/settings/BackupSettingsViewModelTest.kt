package com.greenart7c3.citrine.ui.settings

import android.app.Application
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.viewModelScope
import com.greenart7c3.citrine.R
import com.greenart7c3.citrine.server.BackupInterval
import com.greenart7c3.citrine.server.Settings
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupSettingsViewModelTest {
    @Before
    fun setUp() {
        Settings.defaultValues()
    }

    @After
    fun tearDown() {
        Settings.defaultValues()
    }

    private fun createViewModel(saveCount: AtomicInteger = AtomicInteger(0)): BackupSettingsViewModel = BackupSettingsViewModel(
        saveSettings = { saveCount.incrementAndGet() },
        applyDelayMs = 0L,
        ioDispatcher = Dispatchers.Unconfined,
    )

    @Test
    fun initializesFromCurrentSettingsAndChecksExistingFolder() {
        Settings.autoBackup = true
        Settings.autoBackupFolder = "content://tree/existing"
        Settings.autoBackupInterval = BackupInterval.MONTHLY
        Settings.autoBackupDeleteOldFiles = false
        Settings.autoBackupKeepCount = 8

        val viewModel = createViewModel()

        assertTrue(viewModel.autoBackup)
        assertEquals("content://tree/existing", viewModel.autoBackupFolder)
        assertEquals(BackupInterval.MONTHLY, viewModel.autoBackupInterval)
        assertFalse(viewModel.deleteOldBackups)
        assertEquals("8", viewModel.backupsToKeep.text)

        viewModel.disableAutoBackup()
        assertFalse(viewModel.autoBackup)
        assertTrue(viewModel.enableWithExistingFolder())
        assertTrue(viewModel.autoBackup)

        Settings.defaultValues()
        val blankFolderVm = createViewModel()
        assertFalse(blankFolderVm.enableWithExistingFolder())
        assertFalse(blankFolderVm.autoBackup)
    }

    @Test
    fun validationRejectsBlankFolderAndInvalidKeepCountsWhenActive() {
        val saveCount = AtomicInteger(0)
        val applyCount = AtomicInteger(0)

        Settings.autoBackup = true
        Settings.autoBackupFolder = ""
        val blankFolderVm = createViewModel(saveCount)
        assertEquals(
            R.string.backup_folder_required,
            blankFolderVm.applyChanges { applyCount.incrementAndGet() },
        )

        val viewModel = createViewModel(saveCount)
        viewModel.enableAutoBackup("content://tree/backups")
        viewModel.deleteOldBackups = true

        listOf("", "   ", "0", "-1", "abc", "1.5").forEach { invalidInput ->
            viewModel.backupsToKeep = TextFieldValue(invalidInput)
            assertEquals(
                R.string.invalid_backups_to_keep,
                viewModel.applyChanges { applyCount.incrementAndGet() },
            )
        }

        assertEquals(0, saveCount.get())
        assertEquals(0, applyCount.get())
    }

    @Test
    fun allowsApplyingWhenAutoBackupOrDeleteOldBackupsIsOffWithoutClobberingKeepCount() {
        Settings.autoBackup = true
        Settings.autoBackupFolder = "content://tree/backups"
        Settings.autoBackupKeepCount = 7

        val saveCount = AtomicInteger(0)
        val applyCount = AtomicInteger(0)
        val viewModel = createViewModel(saveCount)

        viewModel.backupsToKeep = TextFieldValue("0")
        viewModel.deleteOldBackups = false
        assertNull(viewModel.applyChanges { applyCount.incrementAndGet() })
        assertFalse(Settings.autoBackupDeleteOldFiles)
        assertEquals(7, Settings.autoBackupKeepCount)
        assertEquals(1, saveCount.get())
        assertEquals(1, applyCount.get())

        viewModel.deleteOldBackups = true
        viewModel.disableAutoBackup()
        viewModel.backupsToKeep = TextFieldValue("bad")
        assertNull(viewModel.applyChanges { applyCount.incrementAndGet() })
        assertFalse(Settings.autoBackup)
        assertEquals(7, Settings.autoBackupKeepCount)
        assertEquals(2, saveCount.get())
        assertEquals(2, applyCount.get())
    }

    @Test
    fun validApplyPersistsAllSelectedBackupSettings() {
        val saveCount = AtomicInteger(0)
        val applyCount = AtomicInteger(0)
        val viewModel = createViewModel(saveCount)

        viewModel.enableAutoBackup("content://tree/daily-backups")
        viewModel.selectInterval(BackupInterval.entries.indexOf(BackupInterval.DAILY))
        viewModel.deleteOldBackups = true
        viewModel.backupsToKeep = TextFieldValue(" 14 ")

        assertNull(viewModel.applyChanges { applyCount.incrementAndGet() })

        assertTrue(Settings.autoBackup)
        assertEquals("content://tree/daily-backups", Settings.autoBackupFolder)
        assertEquals(BackupInterval.DAILY, Settings.autoBackupInterval)
        assertTrue(Settings.autoBackupDeleteOldFiles)
        assertEquals(14, Settings.autoBackupKeepCount)
        assertEquals("14", viewModel.backupsToKeep.text)
        assertEquals(1, saveCount.get())
        assertEquals(1, applyCount.get())
        assertFalse(viewModel.isLoading)
    }

    @Test
    fun saveFailureResetsIsLoadingAndSkipsOnApplyChanges() {
        val applyCount = AtomicInteger(0)
        val viewModel = BackupSettingsViewModel(
            saveSettings = { throw IllegalStateException("keystore unavailable") },
            applyDelayMs = 0L,
            ioDispatcher = Dispatchers.Unconfined,
        )

        viewModel.enableAutoBackup("content://tree/backups")
        viewModel.backupsToKeep = TextFieldValue(" 3 ")

        assertNull(viewModel.applyChanges { applyCount.incrementAndGet() })
        assertFalse(viewModel.isLoading)
        assertEquals(0, applyCount.get())
        assertEquals("3", viewModel.backupsToKeep.text)
    }

    @Test
    fun applyChangesIgnoresReentrantCallsWhileLoading() {
        val saveCount = AtomicInteger(0)
        val applyCount = AtomicInteger(0)
        val viewModel = BackupSettingsViewModel(
            saveSettings = { saveCount.incrementAndGet() },
            applyDelayMs = 60_000L,
            ioDispatcher = Dispatchers.Unconfined,
        )

        try {
            viewModel.enableAutoBackup("content://tree/backups")
            assertNull(viewModel.applyChanges { applyCount.incrementAndGet() })
            assertTrue(viewModel.isLoading)
            assertEquals(1, saveCount.get())
            assertEquals(1, applyCount.get())

            assertNull(viewModel.applyChanges { applyCount.incrementAndGet() })
            assertTrue(viewModel.isLoading)
            assertEquals(1, saveCount.get())
            assertEquals(1, applyCount.get())
        } finally {
            viewModel.viewModelScope.cancel()
        }
        assertFalse(viewModel.isLoading)
    }
}
