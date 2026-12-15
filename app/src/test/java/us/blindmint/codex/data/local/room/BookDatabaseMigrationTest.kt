package us.blindmint.codex.data.local.room

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.compose.ui.graphics.Color
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import us.blindmint.codex.data.local.dto.OpdsSourceStatus
import us.blindmint.codex.data.mapper.color_preset.ColorPresetMapperImpl
import us.blindmint.codex.domain.library.book.BookSource
import us.blindmint.codex.domain.reader.ColorPreset

@RunWith(RobolectricTestRunner::class)
class BookDatabaseMigrationTest {

    private val context: Context
        get() = RuntimeEnvironment.getApplication()

    @Test
    fun migrateFromV14ToV28_succeedsAndPreservesBooks() = runBlocking {
        val dbName = "test_migrate_v14_to_v28"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL(
                "CREATE TABLE `BookEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`title` TEXT NOT NULL, " +
                    "`author` TEXT, " +
                    "`description` TEXT, " +
                    "`filePath` TEXT NOT NULL, " +
                    "`scrollIndex` INTEGER NOT NULL, " +
                    "`scrollOffset` INTEGER NOT NULL, " +
                    "`progress` REAL NOT NULL, " +
                    "`image` TEXT, " +
                    "`category` TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE `HistoryEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`bookId` INTEGER NOT NULL, " +
                    "`time` INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE `ColorPresetEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "`name` TEXT, " +
                    "`backgroundColor` INTEGER NOT NULL, " +
                    "`fontColor` INTEGER NOT NULL, " +
                    "`isSelected` INTEGER NOT NULL, " +
                    "`isLocked` INTEGER NOT NULL DEFAULT 0, " +
                    "`order` INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE `BookmarkEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "`bookId` INTEGER NOT NULL, " +
                    "`scrollIndex` INTEGER NOT NULL, " +
                    "`scrollOffset` INTEGER NOT NULL, " +
                    "`timestamp` INTEGER NOT NULL, " +
                    "`selectedText` TEXT NOT NULL DEFAULT '', " +
                    "`customName` TEXT NOT NULL DEFAULT '', " +
                    "`pageNumber` INTEGER NOT NULL DEFAULT 0)"
            )
            db.execSQL(
                "INSERT INTO `BookEntity` (`title`, `author`, `filePath`, `scrollIndex`, `scrollOffset`, `progress`, `category`) " +
                    "VALUES ('Dune', 'Frank Herbert', '/books/dune.epub', 42, 10, 0.5, 'READING')"
            )
            db.execSQL("PRAGMA user_version = 14")
        }

        val roomDb = Room.databaseBuilder(context, BookDatabase::class.java, dbName)
            .addMigrations(*DatabaseHelper.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        try {
            val books = roomDb.dao.getAllBooks()
            assertEquals(1, books.size)
            assertEquals("Dune", books[0].title)
            assertEquals(listOf("Frank Herbert"), books[0].authors)
            assertEquals(42, books[0].scrollIndex)
            assertNull(roomDb.dao.findBookById(99999))
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migrateFromV22ToV28_dropsPlaintextCredentialsWithoutDropColumnAndPreservesSources() = runBlocking {
        val dbName = "test_migrate_v22_to_v28"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL(
                "CREATE TABLE `BookEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "`title` TEXT NOT NULL, " +
                    "`author` TEXT, " +
                    "`description` TEXT, " +
                    "`filePath` TEXT NOT NULL, " +
                    "`scrollIndex` INTEGER NOT NULL, " +
                    "`scrollOffset` INTEGER NOT NULL, " +
                    "`progress` REAL NOT NULL, " +
                    "`speedReaderWordIndex` INTEGER NOT NULL DEFAULT 0, " +
                    "`speedReaderHasBeenOpened` INTEGER NOT NULL DEFAULT 0, " +
                    "`speedReaderTotalWords` INTEGER NOT NULL DEFAULT 0, " +
                    "`totalWordCount` INTEGER NOT NULL DEFAULT 0, " +
                    "`image` TEXT, " +
                    "`category` TEXT NOT NULL, " +
                    "`tags` TEXT NOT NULL DEFAULT '', " +
                    "`seriesName` TEXT, " +
                    "`seriesIndex` INTEGER, " +
                    "`publicationDate` INTEGER, " +
                    "`language` TEXT, " +
                    "`publisher` TEXT, " +
                    "`summary` TEXT, " +
                    "`uuid` TEXT, " +
                    "`isbn` TEXT, " +
                    "`source` TEXT NOT NULL DEFAULT 'LOCAL', " +
                    "`remoteUrl` TEXT, " +
                    "`isComic` INTEGER NOT NULL DEFAULT 0, " +
                    "`pageCount` INTEGER, " +
                    "`currentPage` INTEGER NOT NULL DEFAULT 0, " +
                    "`lastPageRead` INTEGER NOT NULL DEFAULT 0, " +
                    "`readingDirection` TEXT NOT NULL DEFAULT 'LTR', " +
                    "`comicReaderMode` TEXT NOT NULL DEFAULT 'PAGED', " +
                    "`archiveFormat` TEXT, " +
                    "`isFavorite` INTEGER NOT NULL DEFAULT 0)"
            )
            db.execSQL(
                "CREATE TABLE `OpdsSourceEntity` (" +
                    "`id` INTEGER PRIMARY KEY AUTOINCREMENT, " +
                    "`name` TEXT NOT NULL, " +
                    "`url` TEXT NOT NULL, " +
                    "`username` TEXT, " +
                    "`password` TEXT, " +
                    "`usernameEncrypted` TEXT, " +
                    "`passwordEncrypted` TEXT, " +
                    "`enabled` INTEGER NOT NULL DEFAULT 1, " +
                    "`lastSync` INTEGER NOT NULL DEFAULT 0, " +
                    "`status` TEXT NOT NULL DEFAULT 'UNKNOWN')"
            )
            db.execSQL(
                "INSERT INTO `OpdsSourceEntity` (`name`, `url`, `username`, `password`, `usernameEncrypted`, `passwordEncrypted`, `enabled`, `lastSync`, `status`) " +
                    "VALUES ('Calibre', 'https://books.example.com/opds', 'plain', 'secret', 'enc_user', 'enc_pass', 1, 1234, 'CONNECTED')"
            )
            db.execSQL(
                "INSERT INTO `BookEntity` (`title`, `filePath`, `scrollIndex`, `scrollOffset`, `progress`, `category`, `isComic`) " +
                    "VALUES ('Manga', '/comics/v1.cbz', 0, 0, 0.0, 'PLANNING', 0)"
            )
            db.execSQL("PRAGMA user_version = 22")
        }

        val roomDb = Room.databaseBuilder(context, BookDatabase::class.java, dbName)
            .addMigrations(*DatabaseHelper.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        try {
            val sources = roomDb.opdsSourceDao.getAllOpdsSources()
            assertEquals(1, sources.size)
            assertEquals("Calibre", sources[0].name)
            assertEquals("enc_user", sources[0].usernameEncrypted)
            assertEquals("enc_pass", sources[0].passwordEncrypted)
            assertEquals(OpdsSourceStatus.CONNECTED, sources[0].status)

            val books = roomDb.dao.getAllBooks()
            assertEquals(1, books.size)
            assertEquals(true, books[0].isComic)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun migrateFromFreshV27WithLegacyOpdsColumnsToV28_succeeds() = runBlocking {
        val dbName = "test_migrate_v27_to_v28"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("CREATE TABLE `BookEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `title` TEXT NOT NULL, `authors` TEXT NOT NULL, `description` TEXT, `filePath` TEXT NOT NULL, `contentHash` TEXT NOT NULL, `fileSize` INTEGER NOT NULL, `scrollIndex` INTEGER NOT NULL, `scrollOffset` INTEGER NOT NULL, `progress` REAL NOT NULL, `speedReaderWordIndex` INTEGER NOT NULL, `speedReaderHasBeenOpened` INTEGER NOT NULL, `speedReaderTotalWords` INTEGER NOT NULL, `image` TEXT, `category` TEXT NOT NULL, `tags` TEXT NOT NULL, `series` TEXT NOT NULL, `publicationDate` INTEGER, `languages` TEXT NOT NULL, `publisher` TEXT, `uuid` TEXT, `isbn` TEXT, `source` TEXT NOT NULL, `opdsSourceUrl` TEXT, `opdsSourceId` INTEGER, `opdsCalibreId` TEXT, `metadataLastRefreshTime` INTEGER, `isComic` INTEGER NOT NULL, `pageCount` INTEGER, `currentPage` INTEGER NOT NULL, `lastPageRead` INTEGER NOT NULL, `readingDirection` TEXT NOT NULL, `comicReaderMode` TEXT NOT NULL, `isFavorite` INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX `index_BookEntity_contentHash` ON `BookEntity` (`contentHash`)")
            db.execSQL("CREATE UNIQUE INDEX `index_BookEntity_filePath` ON `BookEntity` (`filePath`)")
            db.execSQL("CREATE INDEX `index_BookEntity_opdsCalibreId` ON `BookEntity` (`opdsCalibreId`)")
            db.execSQL("CREATE INDEX `index_BookEntity_opdsSourceId` ON `BookEntity` (`opdsSourceId`)")
            db.execSQL("CREATE TABLE `HistoryEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bookId` INTEGER NOT NULL, `time` INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX `index_HistoryEntity_bookId` ON `HistoryEntity` (`bookId`)")
            db.execSQL("CREATE TABLE `ColorPresetEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT, `backgroundColor` INTEGER NOT NULL, `fontColor` INTEGER NOT NULL, `isSelected` INTEGER NOT NULL, `isLocked` INTEGER NOT NULL, `order` INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE `BookProgressHistoryEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `filePath` TEXT NOT NULL, `title` TEXT NOT NULL, `author` TEXT, `scrollIndex` INTEGER NOT NULL, `scrollOffset` INTEGER NOT NULL, `progress` REAL NOT NULL, `lastModified` INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX `index_BookProgressHistoryEntity_filePath` ON `BookProgressHistoryEntity` (`filePath`)")
            db.execSQL("CREATE TABLE `BookmarkEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `bookId` INTEGER NOT NULL, `scrollIndex` INTEGER NOT NULL, `scrollOffset` INTEGER NOT NULL, `timestamp` INTEGER NOT NULL, `selectedText` TEXT NOT NULL, `customName` TEXT NOT NULL, `pageNumber` INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX `index_BookmarkEntity_bookId` ON `BookmarkEntity` (`bookId`)")
            db.execSQL("CREATE TABLE `OpdsSourceEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `name` TEXT NOT NULL, `url` TEXT NOT NULL, `username` TEXT, `password` TEXT, `usernameEncrypted` TEXT, `passwordEncrypted` TEXT, `enabled` INTEGER NOT NULL, `lastSync` INTEGER NOT NULL, `status` TEXT NOT NULL)")
            db.execSQL("INSERT INTO `OpdsSourceEntity` (`name`, `url`, `usernameEncrypted`, `passwordEncrypted`, `enabled`, `lastSync`, `status`) VALUES ('Feed', 'https://feed.example', 'u', 'p', 1, 99, 'CONNECTED')")
            db.execSQL("PRAGMA user_version = 27")
        }

        val roomDb = Room.databaseBuilder(context, BookDatabase::class.java, dbName)
            .addMigrations(*DatabaseHelper.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        try {
            val sources = roomDb.opdsSourceDao.getAllOpdsSources()
            assertEquals(1, sources.size)
            assertEquals("Feed", sources[0].name)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun colorPresetAutoGenerate_createsDistinctIdsForNewPresets() = runBlocking {
        val roomDb = Room.inMemoryDatabaseBuilder(context, BookDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val mapper = ColorPresetMapperImpl()

        try {
            val first = ColorPreset(id = -1, name = "Preset A", backgroundColor = Color.White, fontColor = Color.Black, isSelected = false)
            val second = ColorPreset(id = -1, name = "Preset B", backgroundColor = Color.Black, fontColor = Color.White, isSelected = false)

            roomDb.dao.updateColorPreset(mapper.toColorPresetEntity(first, 0))
            roomDb.dao.updateColorPreset(mapper.toColorPresetEntity(second, 1))

            val presets = roomDb.dao.getColorPresets()
            assertEquals(2, presets.size)
            assertNotEquals(presets[0].id, presets[1].id)
            assertNotEquals(Int.MAX_VALUE, presets[0].id)
            assertNotEquals(Int.MAX_VALUE, presets[1].id)
        } finally {
            roomDb.close()
        }
    }

    @Test
    fun typeConverters_preserveCommasInAuthorsAndSupportLegacyCsvAndFallbackBookSource() {
        val converters = TypeConverters()

        // JSON round-trip preserves "Last, First"
        val encoded = converters.toStringList(listOf("Tolkien, J. R. R.", "Lewis, C. S."))
        assertEquals(listOf("Tolkien, J. R. R.", "Lewis, C. S."), converters.fromStringList(encoded))

        // Legacy comma-separated rows still decode cleanly
        assertEquals(listOf("Author A", "Author B"), converters.fromStringList("Author A, Author B"))

        // Unknown BookSource falls back cleanly to LOCAL
        assertEquals(BookSource.LOCAL, converters.fromBookSource("UNKNOWN_FUTURE_SOURCE"))
        assertEquals(BookSource.OPDS, converters.fromBookSource("OPDS"))
    }
}
