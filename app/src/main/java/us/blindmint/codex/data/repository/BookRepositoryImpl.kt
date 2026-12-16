/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.repository

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.blindmint.codex.data.local.dto.BookEntity
import us.blindmint.codex.data.local.dto.BookProgressHistoryEntity
import us.blindmint.codex.data.local.dto.HistoryEntity
import us.blindmint.codex.data.local.room.BookDao
import us.blindmint.codex.data.mapper.book.BookMapper
import us.blindmint.codex.data.util.CachedFileFactory
import us.blindmint.codex.data.util.CoverExtractor
import us.blindmint.codex.data.parser.FileParser
import us.blindmint.codex.data.parser.SpeedReaderWordExtractor
import us.blindmint.codex.data.parser.TextParser
import us.blindmint.codex.utils.minSubstringDistance
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.domain.library.book.BookWithCover
import us.blindmint.codex.domain.reader.ReaderText
import us.blindmint.codex.domain.reader.SpeedReaderWord
import us.blindmint.codex.domain.repository.BookRepository
import us.blindmint.codex.domain.util.ContentHasher
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import androidx.collection.LruCache

private const val GET_TEXT = "GET TEXT, REPO"
private const val GET_BOOKS = "GET BOOKS, REPO"
private const val GET_BOOKS_BY_ID = "GET BOOKS, REPO"
private const val INSERT_BOOK = "INSERT BOOK, REPO"
private const val UPDATE_BOOK = "UPDATE BOOK, REPO"
private const val DELETE_BOOKS = "DELETE BOOKS, REPO"
private const val SQLITE_IN_CHUNK_SIZE = 500

@Suppress("DEPRECATION")
@Singleton
class BookRepositoryImpl @Inject constructor(
    private val application: Application,
    private val database: BookDao,
    private val fileParser: FileParser,
    private val textParser: TextParser,
    private val bookMapper: BookMapper,
    private val coverExtractor: CoverExtractor
) : BookRepository {

    private val textCache = LruCache<Int, List<ReaderText>>(5)

    private val speedReaderWordCache = LruCache<Int, List<SpeedReaderWord>>(10)

    /**
     * Creates a CachedFile from book.filePath, handling both file paths and content URIs.
     */
    private fun getCachedFile(book: BookEntity): CachedFile? {
        return CachedFileFactory.fromBookEntity(application, book)
    }

    /**
     * Get all books matching [query] from database.
     * Empty [query] equals to all books.
     * Uses native fuzzy search to match against title and authors.
     */
    override suspend fun getBooks(query: String): List<Book> {
        Log.i(GET_BOOKS, "Searching for books with query: \"$query\".")

        val lowerQuery = query.lowercase()
        val threshold = maxOf(1, lowerQuery.length / 3)  // Dynamic threshold

        // Pre-filter with DB LIKE for speed (checks if title or any author contains any query char)
        val candidates = if (lowerQuery.isBlank()) {
            database.getAllBooks()
        } else {
            database.getAllBooks().filter { book ->
                val lowerTitle = book.title.lowercase()
                val lowerAuthors = book.authors.joinToString(" ").lowercase()
                lowerQuery.any { char -> char in lowerTitle || char in lowerAuthors }
            }
        }

        val filteredBooks = if (lowerQuery.isBlank()) {
            candidates
        } else {
            candidates.mapNotNull { bookEntity ->
                val lowerTitle = bookEntity.title.lowercase()
                val titleDist = minSubstringDistance(lowerQuery, lowerTitle, threshold)
                val authorDist = bookEntity.authors.minOfOrNull { author ->
                    minSubstringDistance(lowerQuery, author.lowercase(), threshold)
                } ?: Int.MAX_VALUE
                val bestDist = minOf(titleDist, authorDist)
                if (bestDist <= threshold) bookEntity to bestDist else null
            }.sortedBy { it.second }.map { it.first }
        }

        Log.i(GET_BOOKS, "Found ${filteredBooks.size} books (from ${candidates.size} candidates).")

        val bookIds = filteredBooks.map { it.id }
        val historyMap = getLatestHistoryMap(bookIds)

        return filteredBooks.map { entity ->
            bookMapper.toBook(entity).copy(lastOpened = historyMap[entity.id]?.time)
        }
    }

    /**
     * Get all books that match given [ids].
     */
    override suspend fun getBooksById(ids: List<Int>): List<Book> {
        Log.i(GET_BOOKS_BY_ID, "Getting books with ids: $ids.")
        if (ids.isEmpty()) return emptyList()

        val books = ids.distinct().chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk ->
            database.findBooksById(chunk)
        }

        // Batch history lookup in SQLite-safe chunks instead of N+1 or >999 bind-var queries
        val historyMap = getLatestHistoryMap(books.map { it.id })

        return books.map { entity ->
            bookMapper.toBook(entity).copy(lastOpened = historyMap[entity.id]?.time)
        }
    }

    private suspend fun getLatestHistoryMap(bookIds: List<Int>): Map<Int, HistoryEntity> {
        if (bookIds.isEmpty()) return emptyMap()
        return bookIds.distinct()
            .chunked(SQLITE_IN_CHUNK_SIZE)
            .flatMap { chunk -> database.getLatestHistoryForBooks(chunk) }
            .groupBy { it.bookId }
            .mapValues { (_, entries) -> entries.maxBy { it.time } }
    }

    /**
     * Get speed reader words for a book.
     * Uses LRU cache for instant loading on subsequent opens.
     */
    override suspend fun getSpeedReaderWords(bookId: Int): List<SpeedReaderWord> {
        Log.d("SPEED_READER_WORDS", "[START] getSpeedReaderWords called - bookId=$bookId")

        if (bookId == -1) {
            Log.w("SPEED_READER_WORDS", "[START] Invalid bookId, returning empty list")
            return emptyList()
        }

        // Check cache first
        speedReaderWordCache.get(bookId)?.let { cachedWords ->
            Log.d("SPEED_READER_WORDS", "[CACHE HIT] Loaded words for [$bookId] from cache")
            Log.d("SPEED_READER_WORDS", "[CACHE HIT]   cachedWords.size=${cachedWords.size}")
            Log.d("SPEED_READER_WORDS", "[CACHE HIT]   Returning cached words immediately")
            return cachedWords
        }

        Log.d("SPEED_READER_WORDS", "[CACHE MISS] Words not in cache, extracting from text...")
        Log.d("SPEED_READER_WORDS", "[CACHE MISS] Calling getBookText($bookId)...")

        // Load text and extract words
        val readerText = getBookText(bookId)
        if (readerText.isEmpty()) {
            Log.e("SPEED_READER_WORDS", "[CACHE MISS] getBookText returned empty list!")
            return emptyList()
        }

        Log.d("SPEED_READER_WORDS", "[EXTRACTION] readerText.size=${readerText.size}, extracting words...")
        val words = SpeedReaderWordExtractor.extractWithPreprocessing(readerText)
        speedReaderWordCache.put(bookId, words)

        Log.d("SPEED_READER_WORDS", "[EXTRACTION] Extracted ${words.size} words for [$bookId]")
        Log.d("SPEED_READER_WORDS", "[EXTRACTION] Cached words in speedReaderWordCache")
        Log.d("SPEED_READER_WORDS", "[END] Returning ${words.size} words")

        return words
    }

    /**
     * Get a book by its file path.
     * Returns null if no book with that path exists.
     */
    override suspend fun getBookByFilePath(filePath: String): Book? {
        val entity = database.findBookByFilePath(filePath) ?: return null
        val book = bookMapper.toBook(entity)
        val lastHistory = database.getLatestHistoryForBook(book.id)
        return book.copy(lastOpened = lastHistory?.time)
    }

    /**
     * Loads text from the book. Already formatted.
     * Uses LRU cache for recently opened books to enable instant loading.
     */
    override suspend fun getBookText(bookId: Int): List<ReaderText> {
        Log.d("SPEED_READER_GET_TEXT", "[START] getBookText called - bookId=$bookId")

        if (bookId == -1) {
            Log.w("SPEED_READER_GET_TEXT", "[START] Invalid bookId, returning empty list")
            return emptyList()
        }

        // Check cache first for instant loading
        textCache.get(bookId)?.let { cachedText ->
            Log.d("SPEED_READER_GET_TEXT", "[TEXT CACHE HIT] Loaded text of [$bookId] from cache")
            Log.d("SPEED_READER_GET_TEXT", "[TEXT CACHE HIT]   cachedText.size=${cachedText.size}")
            return cachedText
        }

        Log.d("SPEED_READER_GET_TEXT", "[TEXT CACHE MISS] Text not in cache, parsing file...")
        val book = database.findBookById(bookId)
        if (book == null) {
            Log.e("SPEED_READER_GET_TEXT", "[TEXT CACHE MISS] Book [$bookId] not found in database")
            return emptyList()
        }
        Log.d("SPEED_READER_GET_TEXT", "[TEXT CACHE MISS]   book.title=${book.title}")
        val cachedFile = getCachedFile(book)

        if (cachedFile == null || !cachedFile.canAccess()) {
            Log.e("SPEED_READER_GET_TEXT", "[TEXT CACHE MISS] File [$bookId] does not exist")
            return emptyList()
        }

        Log.d("SPEED_READER_GET_TEXT", "[PARSING] Calling textParser.parse()...")
        val readerText = textParser.parse(cachedFile)
        Log.d("SPEED_READER_GET_TEXT", "[PARSING]   readerText.size=${readerText.size}")

        if (
            readerText.filterIsInstance<ReaderText.Text>().isEmpty() ||
            readerText.filterIsInstance<ReaderText.Chapter>().isEmpty()
        ) {
            Log.e("SPEED_READER_GET_TEXT", "[PARSING] Could not load text from [$bookId].")
            return emptyList()
        }

        // Cache the parsed text for future use
        textCache.put(bookId, readerText)
        Log.d("SPEED_READER_GET_TEXT", "[CACHING] Cached text in textCache")

        // Extract and cache words for speed reader
        val wordsAlreadyCached = speedReaderWordCache.get(bookId)
        Log.d("SPEED_READER_GET_TEXT", "[WORD CACHE CHECK] wordsAlreadyCached=${wordsAlreadyCached != null}")

        if (wordsAlreadyCached == null) {
            Log.d("SPEED_READER_GET_TEXT", "[WORD EXTRACTION] Extracting words from readerText...")
            val words = SpeedReaderWordExtractor.extractWithPreprocessing(readerText)
            speedReaderWordCache.put(bookId, words)
            Log.d("SPEED_READER_GET_TEXT", "[WORD EXTRACTION]   Extracted ${words.size} words")
            Log.d("SPEED_READER_GET_TEXT", "[WORD EXTRACTION]   Cached in speedReaderWordCache")
        } else {
            Log.d("SPEED_READER_GET_TEXT", "[WORD CACHE] Words already cached, skipping extraction")
        }

        Log.i("SPEED_READER_GET_TEXT", "[END] Successfully loaded and cached text of [$bookId] with ${readerText.size} items")
        return readerText
    }

    /**
     * Inserts book in database.
     * Creates covers folder, which contains cover.
     * Restores progress from history if available.
     */
    override suspend fun insertBook(
        bookWithCover: BookWithCover
    ) {
        Log.i(INSERT_BOOK, "Inserting ${bookWithCover.book.title}.")

        if (database.findBookByFilePath(bookWithCover.book.filePath) != null) {
            Log.i(INSERT_BOOK, "Skipping duplicate book for existing path: ${bookWithCover.book.filePath}")
            return
        }

        val coverUri = bookWithCover.coverImage?.let { saveCover(it) }

        // Check for existing progress history
        val existingProgress = database.getBookProgressHistory(bookWithCover.book.filePath)
        val bookWithRestoredProgress = if (existingProgress != null) {
            Log.i(INSERT_BOOK, "Restoring progress from history for: ${bookWithCover.book.title}")
            bookWithCover.book.copy(
                scrollIndex = existingProgress.scrollIndex,
                scrollOffset = existingProgress.scrollOffset,
                progress = existingProgress.progress
            )
        } else {
            bookWithCover.book
        }

        val updatedBook = bookWithRestoredProgress.copy(
            coverImage = coverUri
        )

        val bookToInsert = bookMapper.toBookEntity(updatedBook)
        val insertedRowId = database.insertBook(bookToInsert)
        if (insertedRowId == -1L) {
            // Concurrent insert already added this filePath; clean up unused cover file
            coverUri?.toString()?.let(::managedCoverFile)?.delete()
            Log.i(INSERT_BOOK, "Ignored duplicate insert for path: ${bookWithCover.book.filePath}")
            return
        }

        // Clean up progress history after successful restoration
        if (existingProgress != null) {
            database.deleteBookProgressHistory(bookWithCover.book.filePath)
            Log.i(INSERT_BOOK, "Cleaned up progress history after restoration.")
        }

        Log.i(INSERT_BOOK, "Successfully inserted book.")
    }

    /**
     * Update book without cover image.
     */
    override suspend fun updateBook(book: Book) {
        val entity = database.findBookById(book.id) ?: return
        database.updateBooks(
            listOf(
                bookMapper.toBookEntity(
                    book.copy(
                        coverImage = entity.image?.toUri()
                    )
                )
            )
        )
    }

    override suspend fun replaceCover(bookId: Int, cover: Bitmap): Uri? {
        val entity = database.findBookById(bookId) ?: return null
        val newUri = saveCover(cover) ?: return null

        return try {
            database.updateCover(bookId, newUri.toString())
            entity.image?.let(::managedCoverFile)?.takeIf { it.toUri() != newUri }?.delete()
            newUri
        } catch (e: Exception) {
            managedCoverFile(newUri.toString())?.delete()
            Log.e(UPDATE_BOOK, "Could not replace cover for book $bookId", e)
            null
        }
    }

    private suspend fun saveCover(bitmap: Bitmap): Uri? = withContext(Dispatchers.IO) {
        val coversDir = File(application.filesDir, "covers")
        if (!coversDir.exists() && !coversDir.mkdirs()) return@withContext null

        val fileName = "${UUID.randomUUID()}.webp"
        val coverFile = File(coversDir, fileName)
        val temporaryFile = File(coversDir, "$fileName.tmp")
        val resized = coverExtractor.resizeForStorage(bitmap)

        try {
            BufferedOutputStream(FileOutputStream(temporaryFile)).use { output ->
                if (!resized.compress(Bitmap.CompressFormat.WEBP, 84, output)) {
                    throw IllegalStateException("Could not encode cover image")
                }
            }
            if (!temporaryFile.renameTo(coverFile)) {
                throw IllegalStateException("Could not finalize cover image")
            }
            coverFile.toUri()
        } catch (e: Exception) {
            temporaryFile.delete()
            coverFile.delete()
            Log.e(INSERT_BOOK, "Could not save cover", e)
            null
        } finally {
            if (resized !== bitmap) resized.recycle()
        }
    }

    private fun managedCoverFile(storedPath: String): File? {
        val coversDir = File(application.filesDir, "covers")
        val uri = storedPath.toUri()
        val candidate = when (uri.scheme) {
            "file" -> uri.path?.let(::File)
            null, "" -> File(coversDir, storedPath)
            else -> null
        } ?: return null

        return candidate.takeIf {
            runCatching {
                it.canonicalPath.startsWith(coversDir.canonicalPath + File.separator)
            }.getOrDefault(false)
        }
    }

    override suspend fun updateSpeedReaderProgress(bookId: Int, wordIndex: Int) {
        database.updateSpeedReaderProgress(bookId, wordIndex)
    }

    override suspend fun updateNormalReaderProgress(bookId: Int, scrollIndex: Int, scrollOffset: Int, progress: Float) {
        database.updateNormalReaderProgress(bookId, scrollIndex, scrollOffset, progress)
    }

    override suspend fun updateComicPdfProgress(bookId: Int, lastPageRead: Int, progress: Float) {
        database.updateComicPdfProgress(bookId, lastPageRead, progress)
    }

    override suspend fun markSpeedReaderOpened(bookId: Int) {
        database.markSpeedReaderOpened(bookId)
    }

    override suspend fun updateSpeedReaderTotalWords(bookId: Int, totalWords: Int) {
        Log.d("SPEED_READER_DB", "Updating speed reader total words: bookId=$bookId, totalWords=$totalWords")
        database.updateSpeedReaderTotalWords(bookId, totalWords)
    }

    private fun managedImportFile(storedPath: String): File? {
        val importsDir = File(application.filesDir, "imports")
        val uri = storedPath.toUri()
        val candidate = when (uri.scheme) {
            "file" -> uri.path?.let(::File)
            null, "" -> File(storedPath)
            else -> null
        } ?: return null

        return candidate.takeIf {
            runCatching {
                it.canonicalPath.startsWith(importsDir.canonicalPath + File.separator)
            }.getOrDefault(false)
        }
    }

    override suspend fun deleteBooks(books: List<Book>): Unit = withContext(Dispatchers.IO) {
        Log.i(DELETE_BOOKS, "Deleting ${books.size} books")

        books.forEach { book ->
            val bookEntity = database.findBookById(book.id) ?: return@forEach

            database.deleteBookmarksByBookId(book.id)
            database.deleteBookHistory(book.id)
            database.deleteBookProgressHistory(book.filePath)
            database.deleteBooks(listOf(bookEntity))

            textCache.remove(book.id)
            speedReaderWordCache.remove(book.id)

            bookEntity.image?.let { imagePath ->
                val coverFile = managedCoverFile(imagePath)
                if (coverFile?.exists() == true) {
                    coverFile.delete()
                    Log.i(DELETE_BOOKS, "Deleted cover image: $imagePath")
                }
            }

            managedImportFile(bookEntity.filePath)?.let { importFile ->
                if (importFile.exists()) {
                    importFile.delete()
                    Log.i(DELETE_BOOKS, "Deleted managed import file: ${bookEntity.filePath}")
                }
            }

            Log.i(DELETE_BOOKS, "Deleted book: ${book.title}")
        }

        Log.i(DELETE_BOOKS, "Successfully deleted ${books.size} books")
    }





    /**
     * Delete progress history for a specific book.
     */
    override suspend fun deleteProgressHistory(book: Book) {
        Log.i("DELETE_HISTORY", "Deleting progress history for: ${book.title}")
        database.deleteBookProgressHistory(book.filePath)
        Log.i("DELETE_HISTORY", "Successfully deleted progress history.")
    }

    override suspend fun getAllAuthors(): List<String> = withContext(Dispatchers.IO) {
        getAllMetadata().authors
    }

    override suspend fun getAllSeries(): List<String> = withContext(Dispatchers.IO) {
        getAllMetadata().series
    }

    override suspend fun getAllTags(): List<String> = withContext(Dispatchers.IO) {
        getAllMetadata().tags
    }

    override suspend fun getAllLanguages(): List<String> = withContext(Dispatchers.IO) {
        getAllMetadata().languages
    }

    override suspend fun getAllMetadata(): BookRepository.LibraryMetadata = withContext(Dispatchers.IO) {
        val allBooks = database.getAllBooks()
        val authors = mutableSetOf<String>()
        val series = mutableSetOf<String>()
        val tags = mutableSetOf<String>()
        val languages = mutableSetOf<String>()
        var hasUnknownAuthors = false

        allBooks.forEach { book ->
            authors.addAll(book.authors.filter { it.isNotBlank() })
            series.addAll(book.series.filter { it.isNotBlank() })
            tags.addAll(book.tags)
            languages.addAll(book.languages.filter { it.isNotBlank() })
            if (book.authors.isEmpty()) hasUnknownAuthors = true
        }

        BookRepository.LibraryMetadata(
            authors = if (hasUnknownAuthors) listOf("Unknown") + authors.sorted() else authors.sorted(),
            series = series.sorted(),
            tags = tags.sorted(),
            languages = languages.sorted()
        )
    }

    override suspend fun getPublicationYearRange(): Pair<Int, Int> {
        val yearRange = database.getPublicationYearRange()
        val calendar = java.util.Calendar.getInstance()
        val currentYear = calendar.get(java.util.Calendar.YEAR)

        val minYear = yearRange?.minYear?.let {
            java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).year
        } ?: 1900

        val maxYear = yearRange?.maxYear?.let {
            java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).year
        } ?: currentYear

        return Pair(minYear, maxYear)
    }

    /**
     * Clean up old progress history entries to maintain lightweight storage.
     * Removes entries older than 90 days.
     */
    suspend fun cleanupOldProgressHistory() {
        val ninetyDaysAgo = System.currentTimeMillis() - (90L * 24 * 60 * 60 * 1000) // 90 days in milliseconds
        val deletedCount = database.deleteOldProgressHistory(ninetyDaysAgo)
        if (deletedCount > 0) {
            Log.i("CLEANUP", "Cleaned up $deletedCount old progress history entries.")
        }
    }

    /**
     * Get all books downloaded from a specific OPDS source by URL.
     * Used for metadata refresh operations.
     */
    override suspend fun getBooksByOpdsSourceUrl(opdsSourceUrl: String): List<Book> =
        withContext(Dispatchers.IO) {
            database.findBooksByOpdsSourceUrl(opdsSourceUrl)
                .map { bookEntity -> bookMapper.toBook(bookEntity) }
        }

    /**
     * Get all books downloaded from a specific OPDS source by ID.
     * Used for metadata refresh operations and source management.
     */
    override suspend fun getBooksByOpdsSourceId(opdsSourceId: Int): List<Book> =
        withContext(Dispatchers.IO) {
            database.findBooksByOpdsSourceId(opdsSourceId)
                .map { bookEntity -> bookMapper.toBook(bookEntity) }
        }

    override suspend fun getBookByCalibreId(calibreId: String): Book? {
        val entity = database.findBookByCalibreId(calibreId) ?: return null
        val book = bookMapper.toBook(entity)
        val lastHistory = database.getLatestHistoryForBook(book.id)
        return book.copy(lastOpened = lastHistory?.time)
    }

    override suspend fun getBookByContentHash(contentHash: String): Book? {
        if (contentHash.isBlank()) return null
        val entity = database.findBookByContentHash(contentHash) ?: return null
        val book = bookMapper.toBook(entity)
        val lastHistory = database.getLatestHistoryForBook(book.id)
        return book.copy(lastOpened = lastHistory?.time)
    }

    override suspend fun findExistingBook(
        filePath: String,
        fileName: String?,
        fileSize: Long?
    ): Book? {
        val pathLookupKeys = buildList {
            add(filePath)
            add(filePath.removePrefix("file://"))
            if (!filePath.startsWith("file://")) add("file://$filePath")
            add(Uri.decode(filePath))
            add(Uri.decode(filePath).removePrefix("file://"))
        }.distinct()

        val existingByPath = database.findBooksByFilePaths(pathLookupKeys).firstOrNull()
        if (existingByPath != null) {
            val book = bookMapper.toBook(existingByPath)
            val lastHistory = database.getLatestHistoryForBook(book.id)
            return book.copy(lastOpened = lastHistory?.time)
        }

        return null
    }

    override suspend fun getAllFilePathsAndHashes(): List<Pair<String, String>> {
        return database.getAllFilePathsAndHashes().map { it.filePath to it.contentHash }
    }

    override fun isManagedImportPath(filePath: String): Boolean {
        return managedImportFile(filePath) != null
    }

    override suspend fun relinkManagedImportBook(
        existingBook: Book,
        newFilePath: String,
        newFileName: String?,
        contentHash: String,
        fileSize: Long
    ): Boolean = withContext(Dispatchers.IO) {
        val oldImportFile = managedImportFile(existingBook.filePath) ?: return@withContext false
        if (managedImportFile(newFilePath) != null) return@withContext false

        val conflict = database.findBookByFilePath(newFilePath)
        if (conflict != null && conflict.id != existingBook.id) {
            Log.w(UPDATE_BOOK, "Cannot relink book ${existingBook.id} to $newFilePath: already owned by book ${conflict.id}")
            return@withContext false
        }

        val updatedTitle = resolveCleanTitleAfterRelink(
            currentTitle = existingBook.title,
            oldImportFileName = oldImportFile.name,
            newFileName = newFileName
        )

        val updatedBook = existingBook.copy(
            title = updatedTitle,
            filePath = newFilePath,
            contentHash = contentHash.ifBlank { existingBook.contentHash },
            fileSize = if (fileSize > 0L) fileSize else existingBook.fileSize
        )

        updateBook(updatedBook)
        textCache.remove(existingBook.id)
        speedReaderWordCache.remove(existingBook.id)

        if (oldImportFile.exists()) {
            if (oldImportFile.delete()) {
                Log.i(UPDATE_BOOK, "Deleted redundant managed import file: ${oldImportFile.absolutePath}")
            } else {
                Log.w(UPDATE_BOOK, "Could not delete managed import file: ${oldImportFile.absolutePath}")
            }
        }

        Log.i(UPDATE_BOOK, "Relinked book ${existingBook.id} ('${updatedBook.title}') to on-device path: $newFilePath")
        true
    }

    override suspend fun backfillManagedImportHashes() = withContext(Dispatchers.IO) {
        val allEntries = database.getAllFilePathsAndHashes()
        val missingHashImportPaths = allEntries
            .filter { it.contentHash.isBlank() && managedImportFile(it.filePath) != null }
            .map { it.filePath }

        if (missingHashImportPaths.isEmpty()) return@withContext

        missingHashImportPaths.forEach { path ->
            val entity = database.findBookByFilePath(path) ?: return@forEach
            val file = managedImportFile(path) ?: return@forEach
            if (!file.exists() || !file.canRead()) return@forEach

            val hash = runCatching { ContentHasher.computePartialHash(file) }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: return@forEach
            val size = file.length()
            database.updateBooks(
                listOf(
                    entity.copy(
                        contentHash = hash,
                        fileSize = if (entity.fileSize > 0L) entity.fileSize else size
                    )
                )
            )
            Log.d(UPDATE_BOOK, "Backfilled contentHash for managed import book ${entity.id}: ${file.name}")
        }
    }

    companion object {
        /**
         * If the book's title was auto-generated from the prefixed managed-import filename
         * (e.g. "1765123456789_Jujutsu Kaisen v30" or "<uuid>_Jujutsu Kaisen v30"),
         * restore the clean title from [newFileName]; otherwise preserve custom titles.
         */
        internal fun resolveCleanTitleAfterRelink(
            currentTitle: String,
            oldImportFileName: String,
            newFileName: String?
        ): String {
            val cleanNewTitle = newFileName
                ?.substringBeforeLast('.')
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: return currentTitle

            val oldImportStem = oldImportFileName.substringBeforeLast('.').trim()
            return if (currentTitle.trim() == oldImportStem) {
                cleanNewTitle
            } else {
                currentTitle
            }
        }
    }
}
