package com.greenart7c3.citrine.utils

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.EventEntity
import kotlinx.coroutines.runBlocking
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
class CleanupAndBackupSafetyTest {
    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun chunkedCleanupDeletesMoreThanOneThousandExpiredAndEphemeralEvents() = runBlocking {
        val pub = "a".repeat(64)
        val expired = (1..1_100).map { i ->
            EventEntity(
                id = "e%063d".format(i),
                pubkey = pub,
                createdAt = 100L,
                kind = 1,
                content = "exp",
                sig = "0".repeat(128),
                expiresAt = 500L,
            )
        }
        val ephemeral = (1..1_100).map { i ->
            EventEntity(
                id = "f%063d".format(i),
                pubkey = pub,
                createdAt = 100L,
                kind = 20_001,
                content = "eph",
                sig = "0".repeat(128),
                expiresAt = null,
            )
        }
        db.eventDao().insertEvents(expired + ephemeral)
        assertEquals(2_200, db.eventDao().countAll())

        db.eventDao().deleteEventsWithExpirations(now = 1_000L)
        assertEquals(1_100, db.eventDao().countAll())

        db.eventDao().deleteEphemeralEvents(oneMinuteAgo = 1_000L)
        assertEquals(0, db.eventDao().countAll())
    }

    @Test
    fun backupPrunerMatchesOnlyCitrineTimestampedJsonlFiles() {
        assertTrue(ExportDatabaseUtils.isCitrineBackupFileName("citrine-1710000000000.jsonl"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName("citrine-notes.txt"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName("family-photo.jpg"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName("other.jsonl"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName("citrine-backup.jsonl"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName(null))
    }
}
