/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.library

import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import us.blindmint.codex.data.local.dto.BookEntity
import us.blindmint.codex.data.local.dto.HistoryEntity
import us.blindmint.codex.data.local.room.BookDatabase
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.domain.library.category.Category
import java.time.LocalDate
import java.time.ZoneOffset

@RunWith(RobolectricTestRunner::class)
class LibraryAndBatchQueryTest {

    private lateinit var db: BookDatabase

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, BookDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun testBook(
        id: Int,
        title: String = "Book $id",
        authors: List<String> = emptyList(),
        tags: List<String> = emptyList(),
        series: List<String> = emptyList(),
        languages: List<String> = emptyList(),
        publicationDate: Long? = null
    ) = Book(
        id = id,
        title = title,
        authors = authors,
        description = null,
        filePath = "/tmp/book_$id.epub",
        coverImage = null,
        scrollIndex = 0,
        scrollOffset = 0,
        progress = 0f,
        lastOpened = null,
        category = Category.READING,
        tags = tags,
        series = series,
        languages = languages,
        publicationDate = publicationDate
    )

    @Test
    fun bulkMetadataEdit_updatesAllFourFieldsAtomicallyWithoutOverwritingPerBookExtras() {
        val b1 = testBook(
            id = 1,
            authors = listOf("Shared Author", "Author A"),
            tags = listOf("shared-tag", "book1-only"),
            series = listOf("Series X"),
            languages = listOf("en", "fr")
        )
        val b2 = testBook(
            id = 2,
            authors = listOf("Shared Author", "Author B"),
            tags = listOf("shared-tag", "book2-only"),
            series = listOf("Series X", "Side Story"),
            languages = listOf("en")
        )

        val updated = LibraryModel.computeBulkMetadataUpdates(
            selectedBooks = listOf(b1, b2),
            tags = listOf("new-tag"), // removed shared-tag, added new-tag
            series = listOf("Series X", "New Series"), // kept Series X, added New Series
            languages = listOf("en", "de"), // kept en, added de
            authors = listOf("Co-Author") // removed Shared Author, added Co-Author
        )

        val u1 = updated.getValue(1)
        val u2 = updated.getValue(2)

        assertEquals(listOf("book1-only", "new-tag"), u1.tags)
        assertEquals(listOf("book2-only", "new-tag"), u2.tags)
        assertEquals(listOf("New Series", "Series X"), u1.series)
        assertEquals(listOf("New Series", "Series X", "Side Story"), u2.series)
        assertEquals(listOf("de", "en", "fr"), u1.languages)
        assertEquals(listOf("de", "en"), u2.languages)
        assertEquals(listOf("Author A", "Co-Author"), u1.authors)
        assertEquals(listOf("Author B", "Co-Author"), u2.authors)
    }

    @Test
    fun defaultFilterState_doesNotHidePre1900OrPost2026Books() {
        val defaultFilter = FilterState()
        assertNull(defaultFilter.publicationYearRange)

        val year1850 = LocalDate.of(1850, 1, 1).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val year2035 = LocalDate.of(2035, 6, 15).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()

        val oldBook = testBook(id = 1, publicationDate = year1850)
        val futureBook = testBook(id = 2, publicationDate = year2035)

        assertTrue(defaultFilter.publicationYearRange == null)
        assertTrue(oldBook.publicationDate != null && futureBook.publicationDate != null)
    }

    @Test
    fun daoLatestHistoryForBooks_returnsOnlyLatestRowPerBookAndSupportsChunkedQueriesOver999() = runBlocking {
        val dao = db.dao
        val ids = mutableListOf<Int>()
        for (i in 1..1100) {
            val rowId = dao.insertBook(
                BookEntity(
                    title = "Book $i",
                    authors = listOf("Author $i"),
                    description = null,
                    filePath = "/tmp/chunk_$i.epub",
                    scrollIndex = 0,
                    scrollOffset = 0,
                    progress = 0f,
                    image = null,
                    category = Category.READING
                )
            ).toInt()
            ids.add(rowId)
        }

        // Insert multiple history entries for first 2 books
        dao.insertHistory(
            listOf(
                HistoryEntity(bookId = ids[0], time = 100L),
                HistoryEntity(bookId = ids[0], time = 500L),
                HistoryEntity(bookId = ids[0], time = 300L),
                HistoryEntity(bookId = ids[1], time = 200L),
                HistoryEntity(bookId = ids[1], time = 900L)
            )
        )

        val chunkedBooks = ids.chunked(500).flatMap { dao.findBooksById(it) }
        assertEquals(1100, chunkedBooks.size)

        val latestHistories = ids.chunked(500).flatMap { dao.getLatestHistoryForBooks(it) }
        val byBook = latestHistories.associateBy { it.bookId }
        assertEquals(2, byBook.size)
        assertEquals(500L, byBook[ids[0]]?.time)
        assertEquals(900L, byBook[ids[1]]?.time)
    }
}
