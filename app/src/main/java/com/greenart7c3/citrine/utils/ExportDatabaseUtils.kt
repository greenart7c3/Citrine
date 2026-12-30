package com.greenart7c3.citrine.utils

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.anggrayudi.storage.file.CreateMode
import com.anggrayudi.storage.file.makeFile
import com.anggrayudi.storage.file.openOutputStream
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.database.AppDatabase
import com.greenart7c3.citrine.database.toEvent
import com.greenart7c3.citrine.logs.Log
import com.greenart7c3.citrine.server.DEFAULT_AUTO_BACKUP_KEEP_COUNT
import com.greenart7c3.citrine.server.EventRepository
import java.io.Writer
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val EXPORT_PAGE_SIZE = 500
private val CITRINE_BACKUP_FILE_REGEX = Regex("^citrine-\\d+\\.jsonl$")

object ExportDatabaseUtils {
    internal fun isCitrineBackupFileName(name: String?): Boolean = name != null && CITRINE_BACKUP_FILE_REGEX.matches(name)

    internal fun parseBackupTimestamp(name: String?): Long? {
        if (name == null || !CITRINE_BACKUP_FILE_REGEX.matches(name)) return null
        return name.removePrefix("citrine-").removeSuffix(".jsonl").toLongOrNull()
    }

    internal fun <T> selectBackupsToDelete(
        files: List<T>,
        currentFileName: String,
        keepCount: Int,
        isFile: (T) -> Boolean,
        nameOf: (T) -> String?,
        lastModifiedOf: (T) -> Long,
    ): List<T> {
        val previousToKeep = (keepCount - 1).coerceAtLeast(0)
        return files
            .filter { candidate ->
                val name = nameOf(candidate)
                isFile(candidate) && isCitrineBackupFileName(name) && name != currentFileName
            }
            .sortedWith(
                compareByDescending<T> { candidate ->
                    parseBackupTimestamp(nameOf(candidate)) ?: lastModifiedOf(candidate)
                }
                    .thenByDescending { lastModifiedOf(it) }
                    .thenByDescending { nameOf(it).orEmpty() },
            )
            .drop(previousToKeep)
    }

    /**
     * Writes every event to a new JSONL file in [folder]. Events are read in keyset pages over
     * the primary key, with tags attached in bounded chunks by the same helper the REQ path uses;
     * each page is streamed out and dropped before the next one is read, so a large database's
     * tag rows are never held in the heap all at once.
     */
    suspend fun exportDatabase(
        database: AppDatabase,
        context: Context,
        folder: DocumentFile,
        deleteOldFiles: Boolean = false,
        keepCount: Int = DEFAULT_AUTO_BACKUP_KEEP_COUNT,
        onProgress: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val dao = database.eventDao()
        val total = dao.countAll()
        if (total > 0) {
            val fileName = "citrine-${Date().time}.jsonl"
            val file = folder.makeFile(
                context,
                fileName,
                mode = CreateMode.CREATE_NEW,
            )
            val op = file?.openOutputStream(context)
            op?.let { stream ->
                stream.writer().use { writer ->
                    writeAllEvents(database, total, writer, onProgress)
                }
                if (deleteOldFiles) {
                    deleteOldBackups(folder, file.name ?: fileName, keepCount)
                }
                delay(1000)
                onProgress("Backup complete")
            }
        }
    }

    private suspend fun writeAllEvents(
        database: AppDatabase,
        total: Int,
        writer: Writer,
        onProgress: (String) -> Unit,
    ) {
        val dao = database.eventDao()
        var exported = 0
        var lastId = ""
        while (true) {
            currentCoroutineContext().ensureActive()
            val page = dao.getEventRowsAfter(lastId, EXPORT_PAGE_SIZE)
            if (page.isEmpty()) break
            EventRepository.emitWithTags(database, page) { batch ->
                for (event in batch) {
                    writer.write(event.toEvent().toJson())
                    writer.write("\n")
                }
            }
            exported += page.size
            lastId = page.last().id
            onProgress("Exported $exported/$total")
        }
    }

    private fun deleteOldBackups(
        folder: DocumentFile,
        currentFileName: String,
        keepCount: Int,
    ) {
        Log.d(Citrine.TAG, "Deleting old backups")
        val filesToDelete = selectBackupsToDelete(
            files = folder.listFiles().toList(),
            currentFileName = currentFileName,
            keepCount = keepCount,
            isFile = { it.isFile },
            nameOf = { it.name },
            lastModifiedOf = { it.lastModified() },
        )
        filesToDelete.forEach { oldBackup ->
            oldBackup.delete()
        }
    }
}
