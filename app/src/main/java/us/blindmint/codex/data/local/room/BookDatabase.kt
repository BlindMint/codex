/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.local.room

import android.app.Application
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import us.blindmint.codex.data.local.dto.BookEntity
import us.blindmint.codex.data.local.dto.BookmarkEntity
import us.blindmint.codex.data.local.dto.BookProgressHistoryEntity
import us.blindmint.codex.data.local.dto.ColorPresetEntity
import us.blindmint.codex.data.local.dto.HistoryEntity
import us.blindmint.codex.data.local.dto.OpdsSourceEntity
import java.io.File

@Database(
    entities = [
        BookEntity::class,
        HistoryEntity::class,
        ColorPresetEntity::class,
        BookProgressHistoryEntity::class,
        BookmarkEntity::class,
        OpdsSourceEntity::class,
    ],
    version = 28,
    exportSchema = true
)
abstract class BookDatabase : RoomDatabase() {
    abstract val dao: BookDao
    abstract val opdsSourceDao: OpdsSourceDao
}

@Suppress("ClassName")
object DatabaseHelper {

    private val EXPECTED_BOOK_COLUMNS = setOf(
        "id", "title", "authors", "description", "filePath", "contentHash", "fileSize",
        "scrollIndex", "scrollOffset", "progress",
        "speedReaderWordIndex", "speedReaderHasBeenOpened", "speedReaderTotalWords",
        "image", "category", "tags", "series", "publicationDate", "languages",
        "publisher", "uuid", "isbn", "source",
        "opdsSourceUrl", "opdsSourceId", "opdsCalibreId", "metadataLastRefreshTime",
        "isComic", "pageCount", "currentPage", "lastPageRead",
        "readingDirection", "comicReaderMode", "isFavorite"
    )

    private val EXPECTED_OPDS_SOURCE_COLUMNS = setOf(
        "id", "name", "url", "usernameEncrypted", "passwordEncrypted",
        "enabled", "lastSync", "status"
    )

    private fun SupportSQLiteDatabase.tableExists(tableName: String): Boolean {
        query("SELECT name FROM sqlite_master WHERE type='table' AND name=?", arrayOf(tableName)).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun SupportSQLiteDatabase.getTableColumns(tableName: String): Map<String, Boolean> {
        val columns = mutableMapOf<String, Boolean>()
        query("PRAGMA table_info(`$tableName`)").use { cursor ->
            val nameIdx = cursor.getColumnIndex("name")
            val notNullIdx = cursor.getColumnIndex("notnull")
            while (cursor.moveToNext()) {
                if (nameIdx >= 0) {
                    val name = cursor.getString(nameIdx)
                    val notNull = if (notNullIdx >= 0) cursor.getInt(notNullIdx) == 1 else false
                    columns[name] = notNull
                }
            }
        }
        return columns
    }

    private fun SupportSQLiteDatabase.addColumnIfMissing(
        tableName: String,
        columnName: String,
        definition: String
    ) {
        if (!tableExists(tableName)) return
        val existing = getTableColumns(tableName)
        if (columnName !in existing) {
            execSQL("ALTER TABLE `$tableName` ADD COLUMN `$columnName` $definition")
        }
    }

    /**
     * Rebuilds OpdsSourceEntity using SQLite table recreation (API 26+ / SQLite 3.22+ compatible,
     * never using ALTER TABLE DROP COLUMN) so it matches the exact v28 Room schema.
     */
    private fun SupportSQLiteDatabase.recreateOpdsSourceTableV28() {
        if (!tableExists("OpdsSourceEntity")) {
            execSQL(
                "CREATE TABLE IF NOT EXISTS `OpdsSourceEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`url` TEXT NOT NULL, " +
                    "`usernameEncrypted` TEXT, " +
                    "`passwordEncrypted` TEXT, " +
                    "`enabled` INTEGER NOT NULL, " +
                    "`lastSync` INTEGER NOT NULL, " +
                    "`status` TEXT NOT NULL)"
            )
            return
        }

        val cols = getTableColumns("OpdsSourceEntity")
        if (cols.keys == EXPECTED_OPDS_SOURCE_COLUMNS && cols["id"] == true) {
            return
        }

        execSQL("DROP TABLE IF EXISTS `OpdsSourceEntity_new`")
        execSQL(
            "CREATE TABLE `OpdsSourceEntity_new` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`name` TEXT NOT NULL, " +
                "`url` TEXT NOT NULL, " +
                "`usernameEncrypted` TEXT, " +
                "`passwordEncrypted` TEXT, " +
                "`enabled` INTEGER NOT NULL, " +
                "`lastSync` INTEGER NOT NULL, " +
                "`status` TEXT NOT NULL)"
        )

        val usernameEncExpr = if ("usernameEncrypted" in cols) "`usernameEncrypted`" else "NULL"
        val passwordEncExpr = if ("passwordEncrypted" in cols) "`passwordEncrypted`" else "NULL"
        val enabledExpr = if ("enabled" in cols) "COALESCE(`enabled`, 1)" else "1"
        val lastSyncExpr = if ("lastSync" in cols) "COALESCE(`lastSync`, 0)" else "0"
        val statusExpr = if ("status" in cols) "COALESCE(`status`, 'UNKNOWN')" else "'UNKNOWN'"

        execSQL(
            "INSERT INTO `OpdsSourceEntity_new` (" +
                "`id`, `name`, `url`, `usernameEncrypted`, `passwordEncrypted`, `enabled`, `lastSync`, `status`" +
                ") SELECT " +
                "`id`, COALESCE(`name`, ''), COALESCE(`url`, ''), " +
                "$usernameEncExpr, $passwordEncExpr, $enabledExpr, $lastSyncExpr, $statusExpr " +
                "FROM `OpdsSourceEntity`"
        )
        execSQL("DROP TABLE `OpdsSourceEntity`")
        execSQL("ALTER TABLE `OpdsSourceEntity_new` RENAME TO `OpdsSourceEntity`")
    }

    /**
     * Rebuilds BookEntity using SQLite table recreation when legacy columns remain or expected
     * v28 columns/nullability differ. Preserves author -> authors, seriesName -> series,
     * language -> languages, and deduplicates filePath before adding the UNIQUE index.
     */
    private fun SupportSQLiteDatabase.recreateBookEntityV28IfNeeded() {
        if (!tableExists("BookEntity")) return
        val cols = getTableColumns("BookEntity")
        if (cols.keys == EXPECTED_BOOK_COLUMNS && cols["id"] == true) {
            execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_contentHash` ON `BookEntity` (`contentHash`)")
            execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_BookEntity_filePath` ON `BookEntity` (`filePath`)")
            execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_opdsCalibreId` ON `BookEntity` (`opdsCalibreId`)")
            execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_opdsSourceId` ON `BookEntity` (`opdsSourceId`)")
            return
        }

        // Remove duplicate filePaths prior to copying into table with UNIQUE index on filePath
        if ("filePath" in cols && "id" in cols) {
            execSQL(
                "DELETE FROM `BookEntity` WHERE `id` NOT IN (" +
                    "SELECT MIN(`id`) FROM `BookEntity` GROUP BY `filePath`)"
            )
        }

        execSQL("DROP TABLE IF EXISTS `BookEntity_new`")
        execSQL(
            "CREATE TABLE `BookEntity_new` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`title` TEXT NOT NULL, " +
                "`authors` TEXT NOT NULL, " +
                "`description` TEXT, " +
                "`filePath` TEXT NOT NULL, " +
                "`contentHash` TEXT NOT NULL, " +
                "`fileSize` INTEGER NOT NULL, " +
                "`scrollIndex` INTEGER NOT NULL, " +
                "`scrollOffset` INTEGER NOT NULL, " +
                "`progress` REAL NOT NULL, " +
                "`speedReaderWordIndex` INTEGER NOT NULL, " +
                "`speedReaderHasBeenOpened` INTEGER NOT NULL, " +
                "`speedReaderTotalWords` INTEGER NOT NULL, " +
                "`image` TEXT, " +
                "`category` TEXT NOT NULL, " +
                "`tags` TEXT NOT NULL, " +
                "`series` TEXT NOT NULL, " +
                "`publicationDate` INTEGER, " +
                "`languages` TEXT NOT NULL, " +
                "`publisher` TEXT, " +
                "`uuid` TEXT, " +
                "`isbn` TEXT, " +
                "`source` TEXT NOT NULL, " +
                "`opdsSourceUrl` TEXT, " +
                "`opdsSourceId` INTEGER, " +
                "`opdsCalibreId` TEXT, " +
                "`metadataLastRefreshTime` INTEGER, " +
                "`isComic` INTEGER NOT NULL, " +
                "`pageCount` INTEGER, " +
                "`currentPage` INTEGER NOT NULL, " +
                "`lastPageRead` INTEGER NOT NULL, " +
                "`readingDirection` TEXT NOT NULL, " +
                "`comicReaderMode` TEXT NOT NULL, " +
                "`isFavorite` INTEGER NOT NULL)"
        )

        fun colOrDefault(name: String, defaultExpr: String): String =
            if (name in cols) "COALESCE(`$name`, $defaultExpr)" else defaultExpr

        fun nullableCol(name: String): String =
            if (name in cols) "`$name`" else "NULL"

        val authorsExpr = when {
            "authors" in cols -> "COALESCE(`authors`, '')"
            "author" in cols -> "COALESCE(`author`, '')"
            else -> "''"
        }
        val seriesExpr = when {
            "series" in cols -> "COALESCE(`series`, '')"
            "seriesName" in cols -> "COALESCE(`seriesName`, '')"
            else -> "''"
        }
        val languagesExpr = when {
            "languages" in cols -> "COALESCE(`languages`, '')"
            "language" in cols -> "COALESCE(`language`, '')"
            else -> "''"
        }

        execSQL(
            "INSERT INTO `BookEntity_new` (" +
                "`id`, `title`, `authors`, `description`, `filePath`, `contentHash`, `fileSize`, " +
                "`scrollIndex`, `scrollOffset`, `progress`, " +
                "`speedReaderWordIndex`, `speedReaderHasBeenOpened`, `speedReaderTotalWords`, " +
                "`image`, `category`, `tags`, `series`, `publicationDate`, `languages`, " +
                "`publisher`, `uuid`, `isbn`, `source`, " +
                "`opdsSourceUrl`, `opdsSourceId`, `opdsCalibreId`, `metadataLastRefreshTime`, " +
                "`isComic`, `pageCount`, `currentPage`, `lastPageRead`, " +
                "`readingDirection`, `comicReaderMode`, `isFavorite`" +
                ") SELECT " +
                "`id`, " +
                "${colOrDefault("title", "''")}, " +
                "$authorsExpr, " +
                "${nullableCol("description")}, " +
                "${colOrDefault("filePath", "''")}, " +
                "${colOrDefault("contentHash", "''")}, " +
                "${colOrDefault("fileSize", "0")}, " +
                "${colOrDefault("scrollIndex", "0")}, " +
                "${colOrDefault("scrollOffset", "0")}, " +
                "${colOrDefault("progress", "0.0")}, " +
                "${colOrDefault("speedReaderWordIndex", "0")}, " +
                "${colOrDefault("speedReaderHasBeenOpened", "0")}, " +
                "${colOrDefault("speedReaderTotalWords", "0")}, " +
                "${nullableCol("image")}, " +
                "${colOrDefault("category", "'PLANNING'")}, " +
                "${colOrDefault("tags", "''")}, " +
                "$seriesExpr, " +
                "${nullableCol("publicationDate")}, " +
                "$languagesExpr, " +
                "${nullableCol("publisher")}, " +
                "${nullableCol("uuid")}, " +
                "${nullableCol("isbn")}, " +
                "${colOrDefault("source", "'LOCAL'")}, " +
                "${nullableCol("opdsSourceUrl")}, " +
                "${nullableCol("opdsSourceId")}, " +
                "${nullableCol("opdsCalibreId")}, " +
                "${nullableCol("metadataLastRefreshTime")}, " +
                "${colOrDefault("isComic", "0")}, " +
                "${nullableCol("pageCount")}, " +
                "${colOrDefault("currentPage", "0")}, " +
                "${colOrDefault("lastPageRead", "0")}, " +
                "${colOrDefault("readingDirection", "'LTR'")}, " +
                "${colOrDefault("comicReaderMode", "'PAGED'")}, " +
                "${colOrDefault("isFavorite", "0")} " +
                "FROM `BookEntity`"
        )

        execSQL("DROP TABLE `BookEntity`")
        execSQL("ALTER TABLE `BookEntity_new` RENAME TO `BookEntity`")
        execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_contentHash` ON `BookEntity` (`contentHash`)")
        execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_BookEntity_filePath` ON `BookEntity` (`filePath`)")
        execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_opdsCalibreId` ON `BookEntity` (`opdsCalibreId`)")
        execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_opdsSourceId` ON `BookEntity` (`opdsSourceId`)")
    }

    private fun SupportSQLiteDatabase.ensureAuxiliaryTablesV28() {
        // Ensure BookProgressHistoryEntity exists with exact v28 DDL
        execSQL(
            "CREATE TABLE IF NOT EXISTS `BookProgressHistoryEntity` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`filePath` TEXT NOT NULL, " +
                "`title` TEXT NOT NULL, " +
                "`author` TEXT, " +
                "`scrollIndex` INTEGER NOT NULL, " +
                "`scrollOffset` INTEGER NOT NULL, " +
                "`progress` REAL NOT NULL, " +
                "`lastModified` INTEGER NOT NULL)"
        )
        execSQL("CREATE INDEX IF NOT EXISTS `index_BookProgressHistoryEntity_filePath` ON `BookProgressHistoryEntity` (`filePath`)")

        // Ensure HistoryEntity exists + index
        execSQL(
            "CREATE TABLE IF NOT EXISTS `HistoryEntity` (" +
                "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`bookId` INTEGER NOT NULL, " +
                "`time` INTEGER NOT NULL)"
        )
        execSQL("CREATE INDEX IF NOT EXISTS `index_HistoryEntity_bookId` ON `HistoryEntity` (`bookId`)")

        // Ensure BookmarkEntity has NOT NULL primary key and all columns
        if (!tableExists("BookmarkEntity")) {
            execSQL(
                "CREATE TABLE IF NOT EXISTS `BookmarkEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`bookId` INTEGER NOT NULL, " +
                    "`scrollIndex` INTEGER NOT NULL, " +
                    "`scrollOffset` INTEGER NOT NULL, " +
                    "`timestamp` INTEGER NOT NULL, " +
                    "`selectedText` TEXT NOT NULL, " +
                    "`customName` TEXT NOT NULL, " +
                    "`pageNumber` INTEGER NOT NULL)"
            )
        } else {
            val cols = getTableColumns("BookmarkEntity")
            if (cols["id"] != true || "selectedText" !in cols || "customName" !in cols || "pageNumber" !in cols) {
                execSQL("DROP TABLE IF EXISTS `BookmarkEntity_new`")
                execSQL(
                    "CREATE TABLE `BookmarkEntity_new` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`bookId` INTEGER NOT NULL, " +
                        "`scrollIndex` INTEGER NOT NULL, " +
                        "`scrollOffset` INTEGER NOT NULL, " +
                        "`timestamp` INTEGER NOT NULL, " +
                        "`selectedText` TEXT NOT NULL, " +
                        "`customName` TEXT NOT NULL, " +
                        "`pageNumber` INTEGER NOT NULL)"
                )
                val selectedTextExpr = if ("selectedText" in cols) "COALESCE(`selectedText`, '')" else "''"
                val customNameExpr = if ("customName" in cols) "COALESCE(`customName`, '')" else "''"
                val pageNumberExpr = if ("pageNumber" in cols) "COALESCE(`pageNumber`, 0)" else "0"
                execSQL(
                    "INSERT INTO `BookmarkEntity_new` " +
                        "(`id`, `bookId`, `scrollIndex`, `scrollOffset`, `timestamp`, `selectedText`, `customName`, `pageNumber`) " +
                        "SELECT `id`, `bookId`, `scrollIndex`, `scrollOffset`, `timestamp`, " +
                        "$selectedTextExpr, $customNameExpr, $pageNumberExpr FROM `BookmarkEntity`"
                )
                execSQL("DROP TABLE `BookmarkEntity`")
                execSQL("ALTER TABLE `BookmarkEntity_new` RENAME TO `BookmarkEntity`")
            }
        }
        execSQL("CREATE INDEX IF NOT EXISTS `index_BookmarkEntity_bookId` ON `BookmarkEntity` (`bookId`)")

        // Ensure ColorPresetEntity has NOT NULL primary key and isLocked column
        if (!tableExists("ColorPresetEntity")) {
            execSQL(
                "CREATE TABLE IF NOT EXISTS `ColorPresetEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT, " +
                    "`backgroundColor` INTEGER NOT NULL, " +
                    "`fontColor` INTEGER NOT NULL, " +
                    "`isSelected` INTEGER NOT NULL, " +
                    "`isLocked` INTEGER NOT NULL, " +
                    "`order` INTEGER NOT NULL)"
            )
        } else {
            val cols = getTableColumns("ColorPresetEntity")
            if (cols["id"] != true || "isLocked" !in cols) {
                execSQL("DROP TABLE IF EXISTS `ColorPresetEntity_new`")
                execSQL(
                    "CREATE TABLE `ColorPresetEntity_new` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT, " +
                        "`backgroundColor` INTEGER NOT NULL, " +
                        "`fontColor` INTEGER NOT NULL, " +
                        "`isSelected` INTEGER NOT NULL, " +
                        "`isLocked` INTEGER NOT NULL, " +
                        "`order` INTEGER NOT NULL)"
                )
                val isLockedExpr = if ("isLocked" in cols) "COALESCE(`isLocked`, 0)" else "0"
                execSQL(
                    "INSERT INTO `ColorPresetEntity_new` " +
                        "(`id`, `name`, `backgroundColor`, `fontColor`, `isSelected`, `isLocked`, `order`) " +
                        "SELECT `id`, `name`, `backgroundColor`, `fontColor`, `isSelected`, $isLockedExpr, `order` " +
                        "FROM `ColorPresetEntity`"
                )
                execSQL("DROP TABLE `ColorPresetEntity`")
                execSQL("ALTER TABLE `ColorPresetEntity_new` RENAME TO `ColorPresetEntity`")
            }
        }

        // Drop obsolete legacy tables if they still exist
        execSQL("DROP TABLE IF EXISTS `LanguageHistoryEntity`")
        execSQL("DROP TABLE IF EXISTS `FavoriteDirectoryEntity`")
    }

    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Historical gap closure
        }
    }

    val MIGRATION_2_3 = object : Migration(2, 3) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `LanguageHistoryEntity` (" +
                    "`languageCode` TEXT NOT NULL, " +
                    "`order` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`languageCode`))"
            )
        }
    }

    val MIGRATION_3_4 = object : Migration(3, 4) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `LanguageHistoryEntity`")
        }
    }

    val MIGRATION_4_5 = object : Migration(4, 5) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `ColorPresetEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT, " +
                    "`backgroundColor` INTEGER NOT NULL, " +
                    "`fontColor` INTEGER NOT NULL, " +
                    "`isSelected` INTEGER NOT NULL, " +
                    "`order` INTEGER NOT NULL)"
            )
        }
    }

    val MIGRATION_5_6 = object : Migration(5, 6) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `FavoriteDirectoryEntity` (" +
                    "`path` TEXT NOT NULL, " +
                    "PRIMARY KEY(`path`))"
            )
        }
    }

    val MIGRATION_6_7 = object : Migration(6, 7) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Historical gap closure
        }
    }

    val MIGRATION_7_8 = object : Migration(7, 8) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Legacy textPath/chapters columns removed safely in v28 table recreation
        }
    }

    fun removeLegacyBooksDir(application: Application) {
        val booksDir = File(application.filesDir, "books")
        if (booksDir.exists()) {
            booksDir.deleteRecursively()
        }
    }

    val MIGRATION_8_9 = object : Migration(8, 9) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL("DROP TABLE IF EXISTS `FavoriteDirectoryEntity`")
        }
    }

    val MIGRATION_9_10 = object : Migration(9, 10) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Historical gap closure
        }
    }

    val MIGRATION_10_11 = object : Migration(10, 11) {
        override fun migrate(db: SupportSQLiteDatabase) {
            if (db.tableExists("BookEntity")) {
                db.execSQL("UPDATE `BookEntity` SET `category` = 'PLANNING' WHERE `category` = 'DROPPED'")
            }
        }
    }

    val MIGRATION_11_12 = object : Migration(11, 12) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `BookmarkEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`bookId` INTEGER NOT NULL, " +
                    "`scrollIndex` INTEGER NOT NULL, " +
                    "`scrollOffset` INTEGER NOT NULL, " +
                    "`timestamp` INTEGER NOT NULL)"
            )
        }
    }

    val MIGRATION_12_13 = object : Migration(12, 13) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("BookmarkEntity", "selectedText", "TEXT NOT NULL DEFAULT ''")
            db.addColumnIfMissing("BookmarkEntity", "customName", "TEXT NOT NULL DEFAULT ''")
            db.addColumnIfMissing("BookmarkEntity", "pageNumber", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    val MIGRATION_13_14 = object : Migration(13, 14) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("ColorPresetEntity", "isLocked", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    val MIGRATION_14_15 = object : Migration(14, 15) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `OpdsSourceEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`name` TEXT NOT NULL, " +
                    "`url` TEXT NOT NULL, " +
                    "`username` TEXT, " +
                    "`password` TEXT, " +
                    "`enabled` INTEGER NOT NULL DEFAULT 1, " +
                    "`lastSync` INTEGER NOT NULL DEFAULT 0)"
            )

            db.addColumnIfMissing("BookEntity", "tags", "TEXT NOT NULL DEFAULT ''")
            db.addColumnIfMissing("BookEntity", "seriesName", "TEXT")
            db.addColumnIfMissing("BookEntity", "seriesIndex", "INTEGER")
            db.addColumnIfMissing("BookEntity", "publicationDate", "INTEGER")
            db.addColumnIfMissing("BookEntity", "language", "TEXT")
            db.addColumnIfMissing("BookEntity", "publisher", "TEXT")
            db.addColumnIfMissing("BookEntity", "summary", "TEXT")
            db.addColumnIfMissing("BookEntity", "uuid", "TEXT")
            db.addColumnIfMissing("BookEntity", "isbn", "TEXT")
            db.addColumnIfMissing("BookEntity", "source", "TEXT NOT NULL DEFAULT 'LOCAL'")
            db.addColumnIfMissing("BookEntity", "remoteUrl", "TEXT")
            db.addColumnIfMissing("BookEntity", "isComic", "INTEGER NOT NULL DEFAULT 0")
            db.addColumnIfMissing("BookEntity", "pageCount", "INTEGER")
            db.addColumnIfMissing("BookEntity", "currentPage", "INTEGER NOT NULL DEFAULT 0")
            db.addColumnIfMissing("BookEntity", "lastPageRead", "INTEGER NOT NULL DEFAULT 0")
            db.addColumnIfMissing("BookEntity", "readingDirection", "TEXT NOT NULL DEFAULT 'LTR'")
            db.addColumnIfMissing("BookEntity", "comicReaderMode", "TEXT NOT NULL DEFAULT 'PAGED'")
            db.addColumnIfMissing("BookEntity", "archiveFormat", "TEXT")
        }
    }

    val MIGRATION_15_16 = object : Migration(15, 16) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("OpdsSourceEntity", "status", "TEXT NOT NULL DEFAULT 'UNKNOWN'")
        }
    }

    val MIGRATION_16_17 = object : Migration(16, 17) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("BookEntity", "isFavorite", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    val MIGRATION_17_18 = object : Migration(17, 18) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("BookEntity", "speedReaderWordIndex", "INTEGER NOT NULL DEFAULT 0")
            db.addColumnIfMissing("BookEntity", "speedReaderHasBeenOpened", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    val MIGRATION_18_19 = object : Migration(18, 19) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("BookEntity", "totalWordCount", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    val MIGRATION_19_20 = object : Migration(19, 20) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Avoid ALTER TABLE DROP COLUMN (unsupported on Android 8-13 / SQLite < 3.35).
            // Unused columns (totalWordCount, summary, remoteUrl, archiveFormat) are dropped safely
            // via SQLite table recreation in MIGRATION_27_28.
        }
    }

    val MIGRATION_20_21 = object : Migration(20, 21) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("BookEntity", "speedReaderTotalWords", "INTEGER NOT NULL DEFAULT 0")
        }
    }

    val MIGRATION_21_22 = object : Migration(21, 22) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("OpdsSourceEntity", "usernameEncrypted", "TEXT")
            db.addColumnIfMissing("OpdsSourceEntity", "passwordEncrypted", "TEXT")
        }
    }

    val MIGRATION_22_23 = object : Migration(22, 23) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Rebuild OpdsSourceEntity without plaintext username/password columns (API 26+ safe).
            db.recreateOpdsSourceTableV28()
        }
    }

    val MIGRATION_23_24 = object : Migration(23, 24) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("BookEntity", "opdsCalibreId", "TEXT")
        }
    }

    val MIGRATION_24_25 = object : Migration(24, 25) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.addColumnIfMissing("BookEntity", "contentHash", "TEXT NOT NULL DEFAULT ''")
            db.addColumnIfMissing("BookEntity", "fileSize", "INTEGER NOT NULL DEFAULT 0")
            db.addColumnIfMissing("BookEntity", "opdsSourceUrl", "TEXT")
            db.addColumnIfMissing("BookEntity", "opdsSourceId", "INTEGER")
            db.addColumnIfMissing("BookEntity", "metadataLastRefreshTime", "INTEGER")

            db.execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_contentHash` ON `BookEntity` (`contentHash`)")
            // Remove duplicate filePaths before creating unique index to avoid migration failure
            db.execSQL(
                "DELETE FROM `BookEntity` WHERE `id` NOT IN (" +
                    "SELECT MIN(`id`) FROM `BookEntity` GROUP BY `filePath`)"
            )
            db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_BookEntity_filePath` ON `BookEntity` (`filePath`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_opdsCalibreId` ON `BookEntity` (`opdsCalibreId`)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_BookEntity_opdsSourceId` ON `BookEntity` (`opdsSourceId`)")
        }
    }

    val MIGRATION_25_26 = object : Migration(25, 26) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.execSQL(
                """
                UPDATE `BookEntity`
                SET `isComic` = 1
                WHERE `isComic` = 0
                AND (
                    LOWER(`filePath`) LIKE '%.cbr' OR
                    LOWER(`filePath`) LIKE '%.cbz' OR
                    LOWER(`filePath`) LIKE '%.cb7'
                )
                """.trimIndent()
            )
        }
    }

    val MIGRATION_26_27 = object : Migration(26, 27) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.ensureAuxiliaryTablesV28()
        }
    }

    val MIGRATION_27_28 = object : Migration(27, 28) {
        override fun migrate(db: SupportSQLiteDatabase) {
            db.recreateOpdsSourceTableV28()
            db.recreateBookEntityV28IfNeeded()
            db.ensureAuxiliaryTablesV28()
        }
    }

    val ALL_MIGRATIONS: Array<Migration> = arrayOf(
        MIGRATION_1_2,
        MIGRATION_2_3,
        MIGRATION_3_4,
        MIGRATION_4_5,
        MIGRATION_5_6,
        MIGRATION_6_7,
        MIGRATION_7_8,
        MIGRATION_8_9,
        MIGRATION_9_10,
        MIGRATION_10_11,
        MIGRATION_11_12,
        MIGRATION_12_13,
        MIGRATION_13_14,
        MIGRATION_14_15,
        MIGRATION_15_16,
        MIGRATION_16_17,
        MIGRATION_17_18,
        MIGRATION_18_19,
        MIGRATION_19_20,
        MIGRATION_20_21,
        MIGRATION_21_22,
        MIGRATION_22_23,
        MIGRATION_23_24,
        MIGRATION_24_25,
        MIGRATION_25_26,
        MIGRATION_26_27,
        MIGRATION_27_28
    )
}
