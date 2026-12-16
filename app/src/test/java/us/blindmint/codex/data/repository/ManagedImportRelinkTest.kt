/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.repository

import android.app.Application
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import us.blindmint.codex.data.local.dto.BookEntity
import us.blindmint.codex.data.local.room.BookDatabase
import us.blindmint.codex.data.mapper.book.BookMapperImpl
import us.blindmint.codex.data.parser.FileParser
import us.blindmint.codex.data.parser.TextParser
import us.blindmint.codex.data.util.CoverExtractor
import us.blindmint.codex.data.util.ExternalFileImportHelper
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.library.book.BookWithCover
import us.blindmint.codex.domain.library.category.Category
import us.blindmint.codex.domain.reader.ReaderText
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ManagedImportRelinkTest {

    private lateinit var app: Application
    private lateinit var db: BookDatabase
    private lateinit var repo: BookRepositoryImpl
    private lateinit var importsDir: File

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(app, BookDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        importsDir = File(app.filesDir, "imports").apply { mkdirs() }

        val noopFileParser = object : FileParser {
            override suspend fun parse(cachedFile: CachedFile): BookWithCover? = null
        }
        val noopTextParser = object : TextParser {
            override suspend fun parse(cachedFile: CachedFile): List<ReaderText> = emptyList()
        }
        repo = BookRepositoryImpl(
            application = app,
            database = db.dao,
            fileParser = noopFileParser,
            textParser = noopTextParser,
            bookMapper = BookMapperImpl(),
            coverExtractor = CoverExtractor(app)
        )
    }

    @After
    fun tearDown() {
        db.close()
        importsDir.deleteRecursively()
    }

    @Test
    fun relinkManagedImportBook_updatesPathAndPrefixedTitle_preservesProgress_andDeletesOldCopy() = runBlocking {
        val importFile = File(importsDir, "1765812345678_Jujutsu Kaisen v30.cbz").apply {
            writeBytes("fake comic data for v30".toByteArray())
        }

        val id = db.dao.insertBook(
            BookEntity(
                title = "1765812345678_Jujutsu Kaisen v30",
                authors = listOf("Gege Akutami"),
                description = null,
                filePath = importFile.absolutePath,
                scrollIndex = 0,
                scrollOffset = 0,
                progress = 0.42f,
                image = null,
                category = Category.READING,
                isComic = true,
                pageCount = 192,
                lastPageRead = 80,
                isFavorite = true,
                contentHash = "abc123def4560000",
                fileSize = importFile.length()
            )
        ).toInt()

        val existing = repo.getBooksById(listOf(id)).first()
        assertTrue(repo.isManagedImportPath(existing.filePath))

        val onDeviceUri = "content://com.android.externalstorage.documents/tree/primary%3Adefault_sync%2FComics/document/primary%3Adefault_sync%2FComics%2FJujutsu%20Kaisen%2FJujutsu%20Kaisen%20v30.cbz"
        val relinked = repo.relinkManagedImportBook(
            existingBook = existing,
            newFilePath = onDeviceUri,
            newFileName = "Jujutsu Kaisen v30.cbz",
            contentHash = "abc123def4560000",
            fileSize = importFile.length()
        )

        assertTrue(relinked)
        assertFalse("Old managed import copy should be deleted", importFile.exists())

        val updated = repo.getBooksById(listOf(id)).first()
        assertEquals(onDeviceUri, updated.filePath)
        assertEquals("Jujutsu Kaisen v30", updated.title)
        assertEquals(80, updated.lastPageRead)
        assertEquals(0.42f, updated.progress, 0.0001f)
        assertTrue(updated.isFavorite)
        assertFalse(repo.isManagedImportPath(updated.filePath))
    }

    @Test
    fun relinkManagedImportBook_preservesCustomTitleAndRefusesNonManagedBooks() = runBlocking {
        val importFile = File(importsDir, "1765812345678_Jujutsu Kaisen v31.cbz").apply {
            writeBytes("fake comic data for v31".toByteArray())
        }
        val id = db.dao.insertBook(
            BookEntity(
                title = "JJK Final Volume",
                authors = emptyList(),
                description = null,
                filePath = importFile.absolutePath,
                scrollIndex = 0,
                scrollOffset = 0,
                progress = 0.1f,
                image = null,
                category = Category.READING
            )
        ).toInt()

        val existing = repo.getBooksById(listOf(id)).first()
        val relinked = repo.relinkManagedImportBook(
            existingBook = existing,
            newFilePath = "content://example/v31.cbz",
            newFileName = "Jujutsu Kaisen v31.cbz",
            contentHash = "hash31",
            fileSize = importFile.length()
        )
        assertTrue(relinked)
        val updated = repo.getBooksById(listOf(id)).first()
        assertEquals("JJK Final Volume", updated.title)

        // Calling again on an already-on-device book must return false and not alter it
        assertFalse(
            repo.relinkManagedImportBook(
                existingBook = updated,
                newFilePath = "content://example/other.cbz"
            )
        )
    }

    @Test
    fun backfillManagedImportHashes_populatesMissingHashForLegacyImports() = runBlocking {
        val importFile = File(importsDir, "1765000000000_legacy.cbz").apply {
            writeBytes("legacy comic bytes".toByteArray())
        }
        val id = db.dao.insertBook(
            BookEntity(
                title = "Legacy Comic",
                authors = emptyList(),
                description = null,
                filePath = importFile.absolutePath,
                scrollIndex = 0,
                scrollOffset = 0,
                progress = 0f,
                image = null,
                category = Category.READING,
                contentHash = "",
                fileSize = 0L
            )
        ).toInt()

        repo.backfillManagedImportHashes()

        val refreshed = db.dao.findBookById(id)
        assertNotNull(refreshed)
        assertTrue(refreshed!!.contentHash.isNotBlank())
        assertEquals(importFile.length(), refreshed.fileSize)
    }

    @Test
    fun isDocumentIdUnderTree_respectsRootAndDirectoryBoundaries() {
        assertTrue(
            ExternalFileImportHelper.isDocumentIdUnderTree(
                treeDocId = "primary:default_sync/Comics",
                docId = "primary:default_sync/Comics/Jujutsu Kaisen/v30.cbz"
            )
        )
        assertTrue(
            ExternalFileImportHelper.isDocumentIdUnderTree(
                treeDocId = "primary:",
                docId = "primary:book.epub"
            )
        )
        assertFalse(
            ExternalFileImportHelper.isDocumentIdUnderTree(
                treeDocId = "primary:default_sync/Comics",
                docId = "primary:default_sync/Comics2/v30.cbz"
            )
        )
    }
}
