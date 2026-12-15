/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.book_info

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.domain.library.category.Category

class BookInfoModelLogicTest {

    private fun sampleBook() = Book(
        id = 7,
        title = "Original Title",
        authors = listOf("Alice", "Bob"),
        description = "Original description",
        filePath = "/tmp/sample.epub",
        coverImage = null,
        scrollIndex = 42,
        scrollOffset = 180,
        progress = 0.65f,
        currentPage = 12,
        lastPageRead = 12,
        lastOpened = 123456L,
        category = Category.READING,
        isFavorite = false,
        speedReaderWordIndex = 950,
        speedReaderHasBeenOpened = true,
        tags = listOf("sci-fi"),
        series = listOf("Saga"),
        languages = listOf("en")
    )

    @Test
    fun speedOnlyReset_preservesNormalReadingScrollAndProgress() {
        val book = sampleBook()
        val reset = BookInfoModel.applyProgressReset(
            book = book,
            resetNormalReading = false,
            resetSpeedReading = true
        )

        assertEquals(42, reset.scrollIndex)
        assertEquals(180, reset.scrollOffset)
        assertEquals(0.65f, reset.progress, 0.0001f)
        assertEquals(12, reset.currentPage)
        assertEquals(12, reset.lastPageRead)
        assertEquals(0, reset.speedReaderWordIndex)
        assertFalse(reset.speedReaderHasBeenOpened)
    }

    @Test
    fun normalOnlyReset_preservesSpeedReadingProgress() {
        val book = sampleBook()
        val reset = BookInfoModel.applyProgressReset(
            book = book,
            resetNormalReading = true,
            resetSpeedReading = false
        )

        assertEquals(0, reset.scrollIndex)
        assertEquals(0, reset.scrollOffset)
        assertEquals(0f, reset.progress, 0.0001f)
        assertEquals(0, reset.currentPage)
        assertEquals(0, reset.lastPageRead)
        assertEquals(950, reset.speedReaderWordIndex)
        assertTrue(reset.speedReaderHasBeenOpened)
    }

    @Test
    fun bothReset_clearsNormalAndSpeedProgress() {
        val book = sampleBook()
        val reset = BookInfoModel.applyProgressReset(
            book = book,
            resetNormalReading = true,
            resetSpeedReading = true
        )

        assertEquals(0, reset.scrollIndex)
        assertEquals(0, reset.scrollOffset)
        assertEquals(0f, reset.progress, 0.0001f)
        assertEquals(0, reset.currentPage)
        assertEquals(0, reset.lastPageRead)
        assertEquals(0, reset.speedReaderWordIndex)
        assertFalse(reset.speedReaderHasBeenOpened)
    }

    @Test
    fun mergeEditedMetadata_preservesCategoryFavoriteAndProgressWhileSavingMultiAuthors() {
        val original = sampleBook()
        val draft = original.copy(
            title = "Edited Title",
            authors = listOf("Alice", "Bob", "Charlie"),
            description = "Edited description",
            tags = listOf("sci-fi", "classic")
        )
        // Simulate concurrent category + favorite update persisted before Save is tapped
        val latest = original.copy(
            category = Category.ALREADY_READ,
            isFavorite = true,
            progress = 0.9f
        )

        val merged = BookInfoModel.mergeEditedMetadata(latest = latest, draft = draft)

        assertEquals("Edited Title", merged.title)
        assertEquals(listOf("Alice", "Bob", "Charlie"), merged.authors)
        assertEquals("Edited description", merged.description)
        assertEquals(listOf("sci-fi", "classic"), merged.tags)
        assertEquals(Category.ALREADY_READ, merged.category)
        assertTrue(merged.isFavorite)
        assertEquals(0.9f, merged.progress, 0.0001f)
    }
}
