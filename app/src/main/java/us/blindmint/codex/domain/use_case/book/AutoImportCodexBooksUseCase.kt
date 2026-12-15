/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.domain.use_case.book

import android.app.Application
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import us.blindmint.codex.data.parser.FileParser
import us.blindmint.codex.data.parser.opf.OpfParser
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.file.CachedFileCompat
import us.blindmint.codex.domain.library.book.BookSource
import us.blindmint.codex.domain.opf.OpfMetadata
import us.blindmint.codex.domain.repository.BookRepository
import us.blindmint.codex.domain.storage.CodexDirectoryManager
import us.blindmint.codex.domain.ui.UIText
import us.blindmint.codex.presentation.core.constants.provideExtensions
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val AUTO_IMPORT = "AUTO IMPORT"

data class AutoImportProgress(
    val current: Int,
    val total: Int,
    val currentFolder: String
)

class AutoImportCodexBooksUseCase @Inject constructor(
    private val application: Application,
    private val codexDirectoryManager: CodexDirectoryManager,
    private val fileParser: FileParser,
    private val opfParser: OpfParser,
    private val bookRepository: BookRepository,
    private val insertBook: InsertBook
) {

    suspend fun execute(
        onProgress: (AutoImportProgress) -> Unit = {}
    ): Int = withContext(Dispatchers.IO) {
        Log.i(AUTO_IMPORT, "Starting automatic import of existing books from Codex downloads folder")

        if (!codexDirectoryManager.isConfigured()) {
            Log.w(AUTO_IMPORT, "Codex directory not configured, skipping auto-import")
            return@withContext 0
        }

        Log.d(AUTO_IMPORT, "Codex directory is configured, getting downloads directory")
        val downloadsDir = codexDirectoryManager.getDownloadsDir()
        if (downloadsDir == null) {
            Log.w(AUTO_IMPORT, "Downloads directory not available")
            return@withContext 0
        }

        Log.d(AUTO_IMPORT, "Downloads directory available: ${downloadsDir.uri}")
        val supportedExtensions = provideExtensions()
        Log.d(AUTO_IMPORT, "Supported extensions: $supportedExtensions")

        val existingPathsAndHashes = bookRepository.getAllFilePathsAndHashes()
        val existingPaths = existingPathsAndHashes.map { it.first.lowercase() }.toMutableSet()
        Log.d(AUTO_IMPORT, "Found ${existingPaths.size} existing books in library")

        // Double-check that we have access to the directory
        val canRead = downloadsDir.canRead()
        val canWrite = downloadsDir.canWrite()
        Log.d(AUTO_IMPORT, "Downloads directory permissions - canRead: $canRead, canWrite: $canWrite")

        var importedCount = 0

        Log.d(AUTO_IMPORT, "Listing files in downloads directory")
        val allFiles = try {
            downloadsDir.listFiles()
        } catch (e: Exception) {
            Log.e(AUTO_IMPORT, "Failed to list files in downloads directory", e)
            return@withContext 0
        }
        Log.d(AUTO_IMPORT, "Downloads directory contains ${allFiles?.size ?: 0} items")

        allFiles?.forEach { file ->
            Log.d(AUTO_IMPORT, "Found item: ${file.name} (isDirectory: ${file.isDirectory}, isFile: ${file.isFile}, canRead: ${file.canRead()})")
        }

        val authorFolders = allFiles?.filter { it.isDirectory }?.toTypedArray() ?: emptyArray()
        Log.i(AUTO_IMPORT, "Found ${authorFolders.size} author folders")

        val bookFolders = mutableListOf<DocumentFile>()

        authorFolders.forEach { authorFolder ->
            Log.d(AUTO_IMPORT, "Scanning author folder: ${authorFolder.name}")
            val authorContents = try {
                authorFolder.listFiles()
            } catch (e: Exception) {
                Log.e(AUTO_IMPORT, "Failed to list files in author folder: ${authorFolder.name}", e)
                null
            }

            val foldersInAuthor = authorContents?.filter { it.isDirectory } ?: emptyList()
            Log.d(AUTO_IMPORT, "Found ${foldersInAuthor.size} book folders in ${authorFolder.name}")

            bookFolders.addAll(foldersInAuthor)
        }

        Log.i(AUTO_IMPORT, "Total of ${bookFolders.size} book folders to process from all authors")

        if (bookFolders.isEmpty()) {
            Log.i(AUTO_IMPORT, "No book folders found to process")
            return@withContext 0
        }

        bookFolders.forEachIndexed { index, folder ->
            currentCoroutineContext().ensureActive()
            Log.d(AUTO_IMPORT, "Processing folder ${index + 1}/${bookFolders.size}: ${folder.name} (${folder.uri})")
            onProgress(AutoImportProgress(index + 1, bookFolders.size, folder.name ?: "Unknown"))

            try {
                // Check if folder can be accessed
                if (!folder.canRead()) {
                    Log.w(AUTO_IMPORT, "Cannot read folder: ${folder.name}")
                    return@forEachIndexed
                }

                val folderImported = processBookFolder(folder, supportedExtensions, existingPaths)
                if (folderImported > 0) {
                    importedCount += folderImported
                    Log.i(AUTO_IMPORT, "Auto-imported $folderImported book(s) from: ${folder.name}")
                } else {
                    Log.d(AUTO_IMPORT, "No book imported from folder: ${folder.name}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(AUTO_IMPORT, "Error processing folder ${folder.name}: ${e.message}", e)
            }
        }

        Log.i(AUTO_IMPORT, "Auto-import completed. Imported $importedCount books.")
        importedCount
    }

    private suspend fun processBookFolder(
        folder: DocumentFile,
        supportedExtensions: List<String>,
        existingPaths: MutableSet<String>
    ): Int {
        Log.d(AUTO_IMPORT, "Processing folder: ${folder.name} (${folder.uri})")

        val folderFiles = folder.listFiles()
        Log.d(AUTO_IMPORT, "Folder contains ${folderFiles.size} files")

        // Look for OPF metadata file
        val opfFile = folderFiles.firstOrNull { it.name?.endsWith(".opf", ignoreCase = true) == true }
        Log.d(AUTO_IMPORT, "OPF file found: ${opfFile?.name}")

        // Look for book files
        val bookFiles = folderFiles.filter { file ->
            file.isFile && supportedExtensions.any { ext ->
                file.name?.endsWith(ext, ignoreCase = true) == true
            }
        }

        Log.d(AUTO_IMPORT, "Found ${bookFiles.size} potential book files: ${bookFiles.map { it.name }}")

        if (bookFiles.isEmpty()) {
            Log.d(AUTO_IMPORT, "No supported book files found in folder: ${folder.name}")
            return 0
        }

        var importedInFolder = 0
        for (bookFile in bookFiles) {
            currentCoroutineContext().ensureActive()
            val bookUriString = bookFile.uri.toString()
            val normalizedUri = bookUriString.lowercase()
            if (normalizedUri in existingPaths) {
                Log.d(AUTO_IMPORT, "Book already exists, skipping: ${bookFile.name}")
                continue
            }

            try {
                val cachedFile = CachedFile(
                    context = application,
                    uri = bookFile.uri,
                    builder = CachedFileCompat.build(
                        name = bookFile.name ?: "unknown",
                        path = bookUriString,
                        isDirectory = false
                    )
                )

                val parsedBook = fileParser.parse(cachedFile)
                if (parsedBook == null) {
                    Log.w(AUTO_IMPORT, "Failed to parse book file: ${bookFile.name}")
                    continue
                }

                var finalBook = parsedBook.book
                var finalCover = parsedBook.coverImage
                if (opfFile != null) {
                    try {
                        val opfMetadata = opfParser.parse(opfFile)
                        if (opfMetadata != null) {
                            finalBook = mergeOpfMetadata(finalBook, opfMetadata)
                            finalCover = opfParser.loadCoverImage(folder, opfMetadata.coverPath)
                                ?: finalCover
                        }
                    } catch (e: Exception) {
                        Log.w(AUTO_IMPORT, "Failed to parse OPF file: ${opfFile.name}", e)
                    }
                }

                finalBook = finalBook.copy(
                    source = BookSource.OPDS,
                    category = us.blindmint.codex.domain.library.category.Category.READING
                )

                val bookWithCover = us.blindmint.codex.domain.library.book.BookWithCover(
                    book = finalBook,
                    coverImage = finalCover
                )

                insertBook.execute(bookWithCover)
                existingPaths.add(normalizedUri)
                importedInFolder++
                Log.i(AUTO_IMPORT, "Successfully imported: ${bookFile.name}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(AUTO_IMPORT, "Error processing book file ${bookFile.name}: ${e.message}", e)
            }
        }
        return importedInFolder
    }

    private fun mergeOpfMetadata(book: us.blindmint.codex.domain.library.book.Book, opfMetadata: OpfMetadata): us.blindmint.codex.domain.library.book.Book {
        return book.copy(
            title = opfMetadata.title ?: book.title,
            authors = (book.authors + listOfNotNull(opfMetadata.author)).distinct().takeIf { it.isNotEmpty() } ?: book.authors,
            description = opfMetadata.description ?: book.description,
            tags = opfMetadata.tags.takeIf { it.isNotEmpty() } ?: book.tags,
            series = (book.series + listOfNotNull(opfMetadata.series)).distinct().takeIf { it.isNotEmpty() } ?: book.series,
            languages = (book.languages + listOfNotNull(opfMetadata.language)).distinct().takeIf { it.isNotEmpty() } ?: book.languages,
            publicationDate = opfMetadata.publicationDate ?: book.publicationDate,
            publisher = opfMetadata.publisher ?: book.publisher,
            isbn = opfMetadata.isbn ?: book.isbn
        )
    }
}
