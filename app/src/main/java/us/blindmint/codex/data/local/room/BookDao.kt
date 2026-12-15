/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.local.room

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import us.blindmint.codex.data.local.dto.BookEntity
import us.blindmint.codex.data.local.dto.BookmarkEntity
import us.blindmint.codex.data.local.dto.BookProgressHistoryEntity
import us.blindmint.codex.data.local.dto.ColorPresetEntity
import us.blindmint.codex.data.local.dto.HistoryEntity

/**
 * Class to manipulate Room database.
 */
@Dao
interface BookDao {

    /* ------ BookEntity ------------------------ */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertBook(
        book: BookEntity
    ): Long

    @Query("SELECT * FROM bookentity")
    suspend fun getAllBooks(): List<BookEntity>

    /**
     * Lightweight query returning only filePath and contentHash.
     * Used for duplicate detection during import without loading full entities.
     */
    @Query("SELECT filePath, contentHash FROM bookentity")
    suspend fun getAllFilePathsAndHashes(): List<FilePathHash>

    @Query("SELECT * FROM bookentity WHERE id=:id")
    suspend fun findBookById(id: Int): BookEntity?

    @Query("SELECT * FROM bookentity WHERE id IN (:ids)")
    suspend fun findBooksById(ids: List<Int>): List<BookEntity>

    @Query("SELECT * FROM bookentity WHERE filePath=:filePath LIMIT 1")
    suspend fun findBookByFilePath(filePath: String): BookEntity?

    @Query("SELECT * FROM bookentity WHERE contentHash=:contentHash LIMIT 1")
    suspend fun findBookByContentHash(contentHash: String): BookEntity?

    @Query("SELECT * FROM bookentity WHERE opdsCalibreId=:calibreId LIMIT 1")
    suspend fun findBookByCalibreId(calibreId: String): BookEntity?

    @Query("SELECT * FROM bookentity WHERE title=:title")
    suspend fun findBooksByTitle(title: String): List<BookEntity>

    @Query("SELECT * FROM bookentity WHERE filePath IN (:filePaths)")
    suspend fun findBooksByFilePaths(filePaths: List<String>): List<BookEntity>

    @Delete
    suspend fun deleteBooks(books: List<BookEntity>)

    @Update
    suspend fun updateBooks(books: List<BookEntity>)

    @Query("UPDATE bookentity SET image = :image WHERE id = :id")
    suspend fun updateCover(id: Int, image: String?)

    @Query("UPDATE bookentity SET speedReaderWordIndex = :wordIndex, speedReaderHasBeenOpened = 1 WHERE id = :id")
    suspend fun updateSpeedReaderProgress(id: Int, wordIndex: Int)

    @Query("UPDATE bookentity SET scrollIndex = :scrollIndex, scrollOffset = :scrollOffset, progress = :progress WHERE id = :id")
    suspend fun updateNormalReaderProgress(id: Int, scrollIndex: Int, scrollOffset: Int, progress: Float)

    @Query("UPDATE bookentity SET lastPageRead = :lastPageRead, progress = :progress WHERE id = :id")
    suspend fun updateComicPdfProgress(id: Int, lastPageRead: Int, progress: Float)

    @Query("UPDATE bookentity SET speedReaderHasBeenOpened = 1 WHERE id = :id")
    suspend fun markSpeedReaderOpened(id: Int)

    @Query("UPDATE bookentity SET speedReaderTotalWords = :totalWords WHERE id = :id")
    suspend fun updateSpeedReaderTotalWords(id: Int, totalWords: Int)
    /* - - - - - - - - - - - - - - - - - - - - - - */


    /* ------ HistoryEntity --------------------- */
    @Query("SELECT * FROM historyentity")
    suspend fun getHistory(): List<HistoryEntity>

    @Query("SELECT * FROM historyentity WHERE bookId = :bookId ORDER BY time DESC LIMIT 1")
    suspend fun getLatestHistoryForBook(bookId: Int): HistoryEntity?

    @Query(
        """
        SELECT h.* FROM historyentity h
        INNER JOIN (
            SELECT bookId, MAX(time) AS maxTime
            FROM historyentity
            WHERE bookId IN (:bookIds)
            GROUP BY bookId
        ) latest ON h.bookId = latest.bookId AND h.time = latest.maxTime
        """
    )
    suspend fun getLatestHistoryForBooks(bookIds: List<Int>): List<HistoryEntity>

    @Query("SELECT * FROM historyentity ORDER BY time DESC LIMIT :limit")
    suspend fun getRecentHistory(limit: Int): List<HistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertHistory(
        history: List<HistoryEntity>
    )

    @Query("DELETE FROM historyentity")
    suspend fun deleteWholeHistory()

    @Query("DELETE FROM historyentity WHERE bookId = :bookId")
    suspend fun deleteBookHistory(bookId: Int)

    @Delete
    suspend fun deleteHistory(history: List<HistoryEntity>)
    /* - - - - - - - - - - - - - - - - - - - - - - */


    /* ------ BookProgressHistoryEntity -------- */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookProgressHistory(history: BookProgressHistoryEntity)

    @Query("SELECT * FROM bookprogresshistoryentity WHERE filePath = :filePath")
    suspend fun getBookProgressHistory(filePath: String): BookProgressHistoryEntity?

    @Query("DELETE FROM bookprogresshistoryentity WHERE filePath = :filePath")
    suspend fun deleteBookProgressHistory(filePath: String)

    @Query("DELETE FROM bookprogresshistoryentity WHERE lastModified < :olderThan")
    suspend fun deleteOldProgressHistory(olderThan: Long): Int

    @Query("SELECT COUNT(*) FROM bookprogresshistoryentity")
    suspend fun getProgressHistoryCount(): Int
    /* - - - - - - - - - - - - - - - - - - - - - - */


    /* ------ ColorPresetEntity ----------------- */
    @Upsert
    suspend fun updateColorPreset(colorPreset: ColorPresetEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertColorPreset(colorPreset: ColorPresetEntity)

    @Query("SELECT `order` FROM colorpresetentity WHERE :id=id")
    suspend fun getColorPresetOrder(id: Int): Int?

    @Query("SELECT COUNT(*) FROM colorpresetentity")
    suspend fun getColorPresetsSize(): Int

    @Query("SELECT * FROM colorpresetentity")
    suspend fun getColorPresets(): List<ColorPresetEntity>

    @Query("UPDATE colorpresetentity SET isSelected = 0 WHERE isSelected = 1")
    suspend fun deselectAllPresets()

    @Query("UPDATE colorpresetentity SET isSelected = 1 WHERE id = :id")
    suspend fun selectPresetById(id: Int)

    @Transaction
    suspend fun selectPresetAtomically(id: Int) {
        deselectAllPresets()
        selectPresetById(id)
    }

    @Query("UPDATE colorpresetentity SET `order` = :order WHERE id = :id")
    suspend fun updateColorPresetOrder(id: Int, order: Int)

    @Delete
    suspend fun deleteColorPreset(colorPreset: ColorPresetEntity)

    @Query("DELETE FROM colorpresetentity")
    suspend fun deleteColorPresets()
    /* - - - - - - - - - - - - - - - - - - - - - - */


    /* ------ BookmarkEntity ------------------- */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity)

    @Query("SELECT * FROM bookmarkentity WHERE bookId = :bookId ORDER BY timestamp DESC")
    suspend fun getBookmarksByBookId(bookId: Int): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarkentity WHERE id = :bookmarkId")
    suspend fun getBookmarkById(bookmarkId: Int): BookmarkEntity?

    @Delete
    suspend fun deleteBookmark(bookmark: BookmarkEntity)

    @Query("DELETE FROM bookmarkentity WHERE bookId = :bookId")
    suspend fun deleteBookmarksByBookId(bookId: Int)

    @Query("DELETE FROM bookmarkentity")
    suspend fun deleteAllBookmarks()
    /* - - - - - - - - - - - - - - - - - - - - */

    // Metadata extraction for filters
    // Note: authors, series, and languages are now List<String> fields (JSON stored)
    // Distinct value extraction is handled in the repository layer for these fields
    // Tags extraction still uses this method since tags are also List<String>

    /**
     * DB-level pre-filter for search: matches books whose title or authors JSON contain the query
     * as a substring. Used to reduce the FuzzyWuzzy candidate set from the full library to only
     * likely matches, dramatically cutting search time for large libraries.
     */
    @Query("SELECT * FROM bookentity WHERE LOWER(title) LIKE '%' || LOWER(:query) || '%' OR LOWER(authors) LIKE '%' || LOWER(:query) || '%'")
    suspend fun searchBooksByTitleOrAuthor(query: String): List<BookEntity>

    @Query("SELECT * FROM bookentity WHERE opdsSourceUrl = :url")
    suspend fun findBooksByOpdsSourceUrl(url: String): List<BookEntity>

    @Query("SELECT * FROM bookentity WHERE opdsSourceId = :sourceId")
    suspend fun findBooksByOpdsSourceId(sourceId: Int): List<BookEntity>

    // Get all books for metadata extraction (used for tags, authors, series, languages)
    @Query("SELECT * FROM bookentity ORDER BY title ASC")
    suspend fun getAllBooksOrderedByTitle(): List<BookEntity>

    // Get publication year range
    @Query("SELECT MIN(publicationDate) as minYear, MAX(publicationDate) as maxYear FROM bookentity WHERE publicationDate IS NOT NULL AND publicationDate > 0")
    suspend fun getPublicationYearRange(): PublicationYearRange?

    data class PublicationYearRange(
        val minYear: Long? = null,
        val maxYear: Long? = null
    )

    /**
     * Lightweight data class for duplicate detection during import.
     * Only contains the fields needed for checking existing books.
     */
    data class FilePathHash(
        val filePath: String,
        val contentHash: String
    )
}
