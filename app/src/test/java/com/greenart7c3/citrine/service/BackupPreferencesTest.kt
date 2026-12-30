package com.greenart7c3.citrine.service

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.server.BackupInterval
import com.greenart7c3.citrine.server.DEFAULT_AUTO_BACKUP_KEEP_COUNT
import com.greenart7c3.citrine.server.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupPreferencesTest {
    private lateinit var prefs: SharedPreferences

    @Before
    fun setUp() {
        Settings.defaultValues()
        val context = ApplicationProvider.getApplicationContext<Context>()
        prefs = context.getSharedPreferences("backup_prefs_test", Context.MODE_PRIVATE)
        prefs.edit { clear() }
    }

    @After
    fun tearDown() {
        prefs.edit { clear() }
        Settings.defaultValues()
    }

    @Test
    fun backupSettingsRoundTripThroughSharedPreferences() {
        Settings.autoBackup = true
        Settings.autoBackupFolder = "content://tree/backups"
        Settings.lastBackup = 1_710_000_000L
        Settings.autoBackupInterval = BackupInterval.MONTHLY
        Settings.autoBackupDeleteOldFiles = false
        Settings.autoBackupKeepCount = 12

        prefs.edit {
            with(LocalPreferences) {
                putBackupSettings(Settings)
            }
        }

        Settings.defaultValues()
        LocalPreferences.readBackupSettings(prefs)

        assertTrue(Settings.autoBackup)
        assertEquals("content://tree/backups", Settings.autoBackupFolder)
        assertEquals(1_710_000_000L, Settings.lastBackup)
        assertEquals(BackupInterval.MONTHLY, Settings.autoBackupInterval)
        assertFalse(Settings.autoBackupDeleteOldFiles)
        assertEquals(12, Settings.autoBackupKeepCount)
    }

    @Test
    fun upgradeFromLegacyPreferencesUsesBackwardsCompatibleDefaults() {
        prefs.edit {
            putBoolean(PrefKeys.AUTO_BACKUP, true)
            putString(PrefKeys.AUTO_BACKUP_FOLDER, "content://tree/legacy")
            putLong(PrefKeys.LAST_BACKUP, 1_700_000_000L)
        }

        Settings.autoBackupInterval = BackupInterval.DAILY
        Settings.autoBackupDeleteOldFiles = false
        Settings.autoBackupKeepCount = 2

        LocalPreferences.readBackupSettings(prefs)

        assertTrue(Settings.autoBackup)
        assertEquals("content://tree/legacy", Settings.autoBackupFolder)
        assertEquals(1_700_000_000L, Settings.lastBackup)
        assertEquals(BackupInterval.WEEKLY, Settings.autoBackupInterval)
        assertTrue(Settings.autoBackupDeleteOldFiles)
        assertEquals(DEFAULT_AUTO_BACKUP_KEEP_COUNT, Settings.autoBackupKeepCount)
    }

    @Test
    fun corruptedIntervalAndNonPositiveKeepCountAreSanitizedOnRead() {
        prefs.edit {
            putString(PrefKeys.AUTO_BACKUP_INTERVAL, "HOURLY_UNKNOWN")
            putInt(PrefKeys.AUTO_BACKUP_KEEP_COUNT, 0)
        }

        LocalPreferences.readBackupSettings(prefs)

        assertEquals(BackupInterval.WEEKLY, Settings.autoBackupInterval)
        assertEquals(1, Settings.autoBackupKeepCount)

        prefs.edit {
            putInt(PrefKeys.AUTO_BACKUP_KEEP_COUNT, -7)
        }

        LocalPreferences.readBackupSettings(prefs)
        assertEquals(1, Settings.autoBackupKeepCount)
    }

    @Test
    fun defaultValuesRestoresAllBackupSettings() {
        Settings.autoBackup = true
        Settings.autoBackupFolder = "content://tree/custom"
        Settings.lastBackup = 999L
        Settings.autoBackupInterval = BackupInterval.DAILY
        Settings.autoBackupDeleteOldFiles = false
        Settings.autoBackupKeepCount = 14

        Settings.defaultValues()

        assertFalse(Settings.autoBackup)
        assertEquals("", Settings.autoBackupFolder)
        assertEquals(0L, Settings.lastBackup)
        assertEquals(BackupInterval.WEEKLY, Settings.autoBackupInterval)
        assertTrue(Settings.autoBackupDeleteOldFiles)
        assertEquals(DEFAULT_AUTO_BACKUP_KEEP_COUNT, Settings.autoBackupKeepCount)
    }
}
