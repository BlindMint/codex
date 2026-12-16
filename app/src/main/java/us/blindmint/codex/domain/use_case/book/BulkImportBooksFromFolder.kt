/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.domain.use_case.book

import android.content.Context
import android.net.Uri
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import us.blindmint.codex.domain.repository.BookRepository
import us.blindmint.codex.domain.repository.FileSystemRepository
import us.blindmint.codex.domain.util.ContentHasher
import us.blindmint.codex.presentation.core.constants.provideExtensions
import javax.inject.Inject

private const val BULK_IMPORT = "BULK IMPORT"

data class BulkImportProgress(
    val current: Int,
    val total: Int,
    val currentFile: String
)

class BulkImportBooksFromFolder @Inject constructor(
    private val fileSystemRepository: FileSystemRepository,
    private val bookRepository: BookRepository,
    private val insertBook: InsertBook,
    @ApplicationContext private val context: Context
) {

    suspend fun execute(
        folderUri: Uri,
        onProgress: (BulkImportProgress) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        Log.i(BULK_IMPORT, "Starting bulk import from folder: $folderUri")

        val supportedExtensions = provideExtensions()
        // Ensure any older internal imports/ books have content hashes so they can be promoted
        // to their on-device folder paths rather than staying stuck in app-private storage.
        bookRepository.backfillManagedImportHashes()

        val existingPathsAndHashes = bookRepository.getAllFilePathsAndHashes()
        val existingPaths = existingPathsAndHashes.map { it.first.lowercase() }.toMutableSet()
        var importedCount = 0

        val allFiles = getAllFilesFromFolder(folderUri)
        Log.i(BULK_IMPORT, "Found ${allFiles.size} total files in folder")

        val supportedFiles = allFiles.filter { cachedFile ->
            currentCoroutineContext().ensureActive()
            val isSupported = supportedExtensions.any { ext ->
                cachedFile.name.endsWith(ext, ignoreCase = true)
            }
            if (!isSupported) return@filter false

            val alreadyExists = existingPaths.contains(cachedFile.uri.toString().lowercase()) ||
                existingPaths.contains(cachedFile.path.lowercase())
            if (alreadyExists) return@filter false

            cachedFile.canAccess()
        }

        Log.i(BULK_IMPORT, "Found ${supportedFiles.size} supported files to import")

        supportedFiles.forEachIndexed { index, cachedFile ->
            currentCoroutineContext().ensureActive()
            try {
                // Fast partial hash (first 64 KB) before parsing so existing duplicates are
                // skipped cheaply and internal files/imports/ copies are promoted to on-device URIs.
                val contentHash = try {
                    ContentHasher.computePartialHash(context, cachedFile.uri)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(BULK_IMPORT, "Could not hash ${cachedFile.name}: ${e.message}")
                    ""
                }

                if (contentHash.isNotEmpty()) {
                    val existingByHash = bookRepository.getBookByContentHash(contentHash)
                    if (existingByHash != null &&
                        (existingByHash.fileSize <= 0L || cachedFile.size <= 0L || existingByHash.fileSize == cachedFile.size)
                    ) {
                        if (bookRepository.isManagedImportPath(existingByHash.filePath)) {
                            val relinked = bookRepository.relinkManagedImportBook(
                                existingBook = existingByHash,
                                newFilePath = cachedFile.uri.toString(),
                                newFileName = cachedFile.name,
                                contentHash = contentHash,
                                fileSize = cachedFile.size
                            )
                            if (relinked) {
                                existingPaths.add(cachedFile.uri.toString().lowercase())
                                importedCount++
                                Log.i(BULK_IMPORT, "Promoted managed import to on-device path: ${cachedFile.name}")
                                onProgress(BulkImportProgress(index + 1, supportedFiles.size, cachedFile.name))
                                return@forEachIndexed
                            }
                        }

                        Log.i(BULK_IMPORT, "Skipping duplicate (by hash): ${cachedFile.name}")
                        onProgress(BulkImportProgress(index + 1, supportedFiles.size, cachedFile.name))
                        return@forEachIndexed
                    }
                }

                val nullableBook = fileSystemRepository.getBookFromFile(cachedFile)
                when (nullableBook) {
                    is us.blindmint.codex.domain.library.book.NullableBook.NotNull -> {
                        val bookWithHash = nullableBook.bookWithCover!!.copy(
                            book = nullableBook.bookWithCover.book.copy(
                                contentHash = contentHash,
                                fileSize = cachedFile.size
                            )
                        )
                        insertBook.execute(bookWithHash)
                        existingPaths.add(cachedFile.uri.toString().lowercase())
                        importedCount++
                        Log.i(BULK_IMPORT, "Imported: ${cachedFile.name}")
                        onProgress(BulkImportProgress(index + 1, supportedFiles.size, cachedFile.name))
                    }
                    is us.blindmint.codex.domain.library.book.NullableBook.Null -> {
                        Log.w(BULK_IMPORT, "Failed to parse: ${cachedFile.name} - ${nullableBook.message}")
                        onProgress(BulkImportProgress(index + 1, supportedFiles.size, cachedFile.name))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(BULK_IMPORT, "Error importing ${cachedFile.name}: ${e.message}")
                onProgress(BulkImportProgress(index + 1, supportedFiles.size, cachedFile.name))
            }
        }

        Log.i(BULK_IMPORT, "Bulk import completed. Imported $importedCount books.")
        importedCount
    }

    private suspend fun getAllFilesFromFolder(folderUri: Uri): List<us.blindmint.codex.domain.file.CachedFile> {
        return fileSystemRepository.getAllFilesFromFolder(folderUri)
    }
}