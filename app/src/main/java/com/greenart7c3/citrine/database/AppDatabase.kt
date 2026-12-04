package com.greenart7c3.citrine.database

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.greenart7c3.citrine.Citrine
import com.greenart7c3.citrine.logs.Log
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@Database(
    entities = [EventEntity::class, TagEntity::class, EventFTS::class, GroupEntity::class, GroupMemberEntity::class, GroupInviteEntity::class],
    version = 14,
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun eventDao(): EventDao

    abstract fun groupDao(): GroupDao

    companion object {
        @Volatile
        private var database: AppDatabase? = null

        private val _isDatabaseUpgrading = MutableStateFlow(false)
        val isDatabaseUpgrading: StateFlow<Boolean> = _isDatabaseUpgrading

        private const val TARGET_VERSION = 14

        private fun checkNeedsMigration(context: Context): Boolean {
            val dbFile = context.getDatabasePath("citrine_database")
            if (!dbFile.exists()) return false
            return try {
                SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.version > 0 && db.version < TARGET_VERSION
                }
            } catch (e: Exception) {
                Log.w(Citrine.TAG, "Could not check database version", e)
                false
            }
        }

        fun getDatabase(context: Context): AppDatabase = database ?: synchronized(this) {
            if (database != null) return database!!

            if (checkNeedsMigration(context)) {
                _isDatabaseUpgrading.value = true
            }

            val executor = Executors.newCachedThreadPool()
            val transactionExecutor = Executors.newCachedThreadPool()

            val instance = Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                "citrine_database",
            )
                .setQueryExecutor(executor)
                .setTransactionExecutor(transactionExecutor)
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(MIGRATION_1_2)
                .addMigrations(MIGRATION_2_3)
                .addMigrations(MIGRATION_3_4)
                .addMigrations(MIGRATION_4_5)
                .addMigrations(MIGRATION_5_6)
                .addMigrations(MIGRATION_6_7)
                .addMigrations(MIGRATION_7_8)
                .addMigrations(MIGRATION_8_9)
                .addMigrations(MIGRATION_9_10)
                .addMigrations(MIGRATION_10_11)
                .addMigrations(MIGRATION_11_12)
                .addMigrations(MIGRATION_12_13)
                .addMigrations(MIGRATION_13_14)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        db.execSQL("PRAGMA cache_size=-32000;")
                        db.execSQL("PRAGMA synchronous=NORMAL;")
                        db.execSQL("PRAGMA temp_store=MEMORY;")
                        _isDatabaseUpgrading.value = false
                    }
                })
                .build()

            database = instance
            instance
        }
    }
}

@Database(
    entities = [EventEntity::class, TagEntity::class],
    version = 14,
)
@TypeConverters(Converters::class)
abstract class HistoryDatabase : RoomDatabase() {
    abstract fun eventDao(): EventDao

    companion object {
        @Volatile
        private var database: AppDatabase? = null

        fun getDatabase(context: Context): AppDatabase = database ?: synchronized(this) {
            val instance = Room.databaseBuilder(
                context,
                AppDatabase::class.java,
                "citrine_history_database",
            )
                .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(MIGRATION_1_2)
                .addMigrations(MIGRATION_2_3)
                .addMigrations(MIGRATION_3_4)
                .addMigrations(MIGRATION_4_5)
                .addMigrations(MIGRATION_5_6)
                .addMigrations(MIGRATION_6_7)
                .addMigrations(MIGRATION_7_8)
                .addMigrations(MIGRATION_8_9)
                .addMigrations(MIGRATION_9_10)
                .addMigrations(MIGRATION_10_11)
                .addMigrations(MIGRATION_11_12)
                .addMigrations(MIGRATION_12_13)
                .addMigrations(MIGRATION_13_14)
                .addCallback(object : Callback() {
                    override fun onOpen(db: SupportSQLiteDatabase) {
                        super.onOpen(db)
                        db.execSQL("PRAGMA cache_size=-32000;")
                        db.execSQL("PRAGMA synchronous=NORMAL;")
                        db.execSQL("PRAGMA temp_store=MEMORY;")
                    }
                })
                .build()

            database = instance
            instance
        }
    }
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `most_common_search_is_kind` ON `EventEntity` (`kind` ASC)")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `TagEntity` ADD COLUMN `kind` INTEGER NOT NULL DEFAULT ''")
        db.execSQL("UPDATE `TagEntity` SET `kind` = (SELECT e.kind from EventEntity e WHERE e.`id` = `pkEvent`)")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("UPDATE `TagEntity` SET `kind` = (SELECT e.kind from EventEntity e WHERE e.`id` = `pkEvent`)")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `event_by_kind_created_at_id` ON `EventEntity` (`kind`, `createdAt`, `id`)")
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.query(
            "SELECT 'DROP INDEX ' || name || ';'\n" +
                "FROM sqlite_master\n" +
                "WHERE type = 'index'\n" +
                "  AND name NOT LIKE 'sqlite_%';",
        ).use {
            while (it.moveToNext()) {
                db.execSQL(it.getString(0))
            }
        }

        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_event_pubkey_created_id` ON `EventEntity` (`pubkey` ASC, `createdAt` DESC, `id` ASC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_event_kind_created_id` ON `EventEntity` (`kind` ASC, `createdAt` DESC, `id` ASC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `tags_by_pk_event` ON `TagEntity` (`pkEvent`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `tags_by_tags_on_person_or_events` ON `TagEntity` (`col0Name`, `col1Value`)")
    }
}

val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_event_created_id` ON `EventEntity` (`createdAt` DESC, `id` ASC)")
    }
}

val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `tags_by_kind_tags_on_person_or_events` ON `TagEntity` (`kind`, `col0Name`, `col1Value`, `pkEvent`)")
    }
}

val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_event_pubkey_kind_created_id` ON `EventEntity` (`pubkey` ASC, `kind` ASC, `createdAt` DESC, `id` ASC)")
    }
}

val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `event_fts` USING FTS4(content, content=`EventEntity`)")
        db.execSQL("INSERT INTO `event_fts` (`event_fts`) VALUES ('rebuild')")
    }
}

val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS `event_fts` ")
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS `event_fts` USING FTS4(content, content=`EventEntity`)")
        db.execSQL("INSERT INTO `event_fts` (`event_fts`) VALUES ('rebuild')")
    }
}

val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `GroupEntity` (" +
                "`id` TEXT NOT NULL, `name` TEXT NOT NULL, `about` TEXT NOT NULL, `picture` TEXT NOT NULL, " +
                "`isPrivate` INTEGER NOT NULL, `isClosed` INTEGER NOT NULL, `isRestricted` INTEGER NOT NULL, " +
                "`isHidden` INTEGER NOT NULL, `isDeleted` INTEGER NOT NULL, " +
                "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `GroupMemberEntity` (" +
                "`groupId` TEXT NOT NULL, `pubkey` TEXT NOT NULL, `roles` TEXT NOT NULL, " +
                "PRIMARY KEY(`groupId`, `pubkey`))",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_GroupMemberEntity_groupId` ON `GroupMemberEntity` (`groupId`)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `GroupInviteEntity` (" +
                "`code` TEXT NOT NULL, `groupId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`code`))",
        )
    }
}

val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `EventEntity` ADD COLUMN `expiresAt` INTEGER")
        db.execSQL(
            """
            UPDATE `EventEntity`
               SET `expiresAt` = (
                   SELECT CAST(`TagEntity`.`col1Value` AS INTEGER)
                     FROM `TagEntity`
                    WHERE `TagEntity`.`pkEvent` = `EventEntity`.`id`
                      AND `TagEntity`.`col0Name` = 'expiration'
                    LIMIT 1
               )
             WHERE EXISTS (
                   SELECT 1
                     FROM `TagEntity`
                    WHERE `TagEntity`.`pkEvent` = `EventEntity`.`id`
                      AND `TagEntity`.`col0Name` = 'expiration'
               )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `idx_event_expires_at` ON `EventEntity` (`expiresAt`)")
    }
}

val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `GroupInviteEntity_new` (" +
                "`code` TEXT NOT NULL, `groupId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                "PRIMARY KEY(`groupId`, `code`))",
        )
        db.execSQL(
            "INSERT OR IGNORE INTO `GroupInviteEntity_new` (`code`, `groupId`, `createdAt`) " +
                "SELECT `code`, `groupId`, `createdAt` FROM `GroupInviteEntity`",
        )
        db.execSQL("DROP TABLE IF EXISTS `GroupInviteEntity`")
        db.execSQL("ALTER TABLE `GroupInviteEntity_new` RENAME TO `GroupInviteEntity`")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_GroupInviteEntity_groupId` ON `GroupInviteEntity` (`groupId`)")
    }
}
