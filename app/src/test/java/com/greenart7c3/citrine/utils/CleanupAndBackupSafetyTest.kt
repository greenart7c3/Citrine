package com.greenart7c3.citrine.utils

import android.app.Application
import android.content.Context
import androidx.documentfile.provider.DocumentFile
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.EventEntity
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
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
class CleanupAndBackupSafetyTest {
    private data class FakeFile(
        val name: String?,
        val isFile: Boolean = true,
        val lastModified: Long = 1_000L,
    )

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        tempDir = Files.createTempDirectory("citrine-backup-test").toFile()
    }

    @After
    fun tearDown() {
        db.close()
        tempDir.deleteRecursively()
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
        assertEquals(1710000000000L, ExportDatabaseUtils.parseBackupTimestamp("citrine-1710000000000.jsonl"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName("citrine-notes.txt"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName("family-photo.jpg"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName("other.jsonl"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName("citrine-backup.jsonl"))
        assertFalse(ExportDatabaseUtils.isCitrineBackupFileName(null))
        assertNull(ExportDatabaseUtils.parseBackupTimestamp("citrine-backup.jsonl"))
        assertNull(ExportDatabaseUtils.parseBackupTimestamp(null))
    }

    @Test
    fun selectBackupsToDeleteHonorsKeepCountTimestampOrderingAndIgnoresUnrelatedEntries() {
        val current = "citrine-600.jsonl"
        val entries = listOf(
            FakeFile("citrine-100.jsonl", lastModified = 5_000L),
            FakeFile("citrine-200.jsonl", lastModified = 5_000L),
            FakeFile("citrine-300.jsonl", lastModified = 5_000L),
            FakeFile("citrine-400.jsonl", lastModified = 5_000L),
            FakeFile("citrine-500.jsonl", lastModified = 5_000L),
            FakeFile(current, lastModified = 5_000L),
            FakeFile("citrine-999.jsonl", isFile = false, lastModified = 5_000L),
            FakeFile("notes.txt", lastModified = 5_000L),
            FakeFile(null, lastModified = 5_000L),
        )

        fun toDeleteNames(keepCount: Int): List<String?> = ExportDatabaseUtils.selectBackupsToDelete(
            files = entries,
            currentFileName = current,
            keepCount = keepCount,
            isFile = { it.isFile },
            nameOf = { it.name },
            lastModifiedOf = { it.lastModified },
        ).map { it.name }

        assertEquals(
            listOf("citrine-500.jsonl", "citrine-400.jsonl", "citrine-300.jsonl", "citrine-200.jsonl", "citrine-100.jsonl"),
            toDeleteNames(keepCount = 1),
        )
        assertEquals(
            listOf("citrine-500.jsonl", "citrine-400.jsonl", "citrine-300.jsonl", "citrine-200.jsonl", "citrine-100.jsonl"),
            toDeleteNames(keepCount = 0),
        )
        assertEquals(
            listOf("citrine-300.jsonl", "citrine-200.jsonl", "citrine-100.jsonl"),
            toDeleteNames(keepCount = 3),
        )
        assertEquals(
            listOf("citrine-100.jsonl"),
            toDeleteNames(keepCount = 5),
        )
        assertEquals(emptyList<String?>(), toDeleteNames(keepCount = 10))
    }

    @Test
    fun exportDatabasePreservesOldBackupsWhenDeleteOldFilesIsDisabled() = runBlocking {
        seedSingleEvent()
        seedBackupFiles(listOf("citrine-100.jsonl", "citrine-200.jsonl", "keep-me.txt"))

        ExportDatabaseUtils.exportDatabase(
            database = db,
            context = context,
            folder = DocumentFile.fromFile(tempDir),
            deleteOldFiles = false,
            keepCount = 1,
            onProgress = {},
        )

        val names = tempDir.listFiles().orEmpty().map { it.name }.toSet()
        assertTrue(names.contains("citrine-100.jsonl"))
        assertTrue(names.contains("citrine-200.jsonl"))
        assertTrue(names.contains("keep-me.txt"))
        assertEquals(3, names.count { ExportDatabaseUtils.isCitrineBackupFileName(it) })
    }

    @Test
    fun exportDatabasePrunesToExactKeepCountOneAndLeavesUnrelatedFiles() = runBlocking {
        seedSingleEvent()
        seedBackupFiles(listOf("citrine-100.jsonl", "citrine-200.jsonl", "citrine-300.jsonl", "keep-me.txt"))

        ExportDatabaseUtils.exportDatabase(
            database = db,
            context = context,
            folder = DocumentFile.fromFile(tempDir),
            deleteOldFiles = true,
            keepCount = 1,
            onProgress = {},
        )

        val names = tempDir.listFiles().orEmpty().map { it.name }.toSet()
        val citrineBackups = names.filter { ExportDatabaseUtils.isCitrineBackupFileName(it) }
        assertEquals(1, citrineBackups.size)
        assertFalse(names.contains("citrine-100.jsonl"))
        assertFalse(names.contains("citrine-200.jsonl"))
        assertFalse(names.contains("citrine-300.jsonl"))
        assertTrue(names.contains("keep-me.txt"))
    }

    @Test
    fun exportDatabasePrunesToExactKeepCountThreeKeepingNewestPriorBackups() = runBlocking {
        seedSingleEvent()
        seedBackupFiles(
            listOf(
                "citrine-100.jsonl",
                "citrine-200.jsonl",
                "citrine-300.jsonl",
                "citrine-400.jsonl",
                "keep-me.txt",
            ),
        )

        ExportDatabaseUtils.exportDatabase(
            database = db,
            context = context,
            folder = DocumentFile.fromFile(tempDir),
            deleteOldFiles = true,
            keepCount = 3,
            onProgress = {},
        )

        val names = tempDir.listFiles().orEmpty().map { it.name }.toSet()
        val citrineBackups = names.filter { ExportDatabaseUtils.isCitrineBackupFileName(it) }
        assertEquals(3, citrineBackups.size)
        assertFalse(names.contains("citrine-100.jsonl"))
        assertFalse(names.contains("citrine-200.jsonl"))
        assertTrue(names.contains("citrine-300.jsonl"))
        assertTrue(names.contains("citrine-400.jsonl"))
        assertTrue(names.contains("keep-me.txt"))
    }

    @Test
    fun exportDatabaseDoesNotWriteOrDeleteWhenDatabaseIsEmpty() = runBlocking {
        seedBackupFiles(listOf("citrine-100.jsonl", "citrine-200.jsonl"))

        ExportDatabaseUtils.exportDatabase(
            database = db,
            context = context,
            folder = DocumentFile.fromFile(tempDir),
            deleteOldFiles = true,
            keepCount = 1,
            onProgress = {},
        )

        val names = tempDir.listFiles().orEmpty().map { it.name }.toSet()
        assertEquals(setOf("citrine-100.jsonl", "citrine-200.jsonl"), names)
    }

    @Test
    fun exportDatabaseLeavesExistingBackupsUntouchedWhenExportFails() = runBlocking {
        seedSingleEvent()
        val existing = listOf("citrine-100.jsonl", "citrine-200.jsonl", "citrine-300.jsonl", "keep-me.txt")
        seedBackupFiles(existing)

        val failedMidWrite = runCatching {
            ExportDatabaseUtils.exportDatabase(
                database = db,
                context = context,
                folder = DocumentFile.fromFile(tempDir),
                deleteOldFiles = true,
                keepCount = 1,
                onProgress = { throw IOException("simulated write failure") },
            )
        }
        assertTrue(failedMidWrite.isFailure)

        val namesAfterMidWriteFailure = tempDir.listFiles().orEmpty().map { it.name }.toSet()
        existing.forEach { fileName ->
            assertTrue(namesAfterMidWriteFailure.contains(fileName))
        }

        val readOnlyDir = Files.createTempDirectory("citrine-readonly-backup-test").toFile()
        try {
            existing.forEach { name -> File(readOnlyDir, name).writeText("{}\n") }
            if (readOnlyDir.setWritable(false) && !readOnlyDir.canWrite()) {
                runCatching {
                    ExportDatabaseUtils.exportDatabase(
                        database = db,
                        context = context,
                        folder = DocumentFile.fromFile(readOnlyDir),
                        deleteOldFiles = true,
                        keepCount = 1,
                        onProgress = {},
                    )
                }
                val namesAfterReadOnlyFailure = readOnlyDir.listFiles().orEmpty().map { it.name }.toSet()
                assertEquals(existing.toSet(), namesAfterReadOnlyFailure)
            }
        } finally {
            readOnlyDir.setWritable(true)
            readOnlyDir.deleteRecursively()
        }
    }

    private suspend fun seedSingleEvent() {
        db.eventDao().insertEvents(
            listOf(
                EventEntity(
                    id = "a".repeat(64),
                    pubkey = "b".repeat(64),
                    createdAt = 1_700_000_000L,
                    kind = 1,
                    content = "hello",
                    sig = "0".repeat(128),
                    expiresAt = null,
                ),
            ),
        )
    }

    private fun seedBackupFiles(names: List<String>) {
        names.forEach { name ->
            File(tempDir, name).writeText("{}\n")
        }
    }
}
