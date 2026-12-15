/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.repository

import android.app.Application
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.blindmint.codex.R
import us.blindmint.codex.data.local.room.BookDao
import us.blindmint.codex.data.parser.FileParser
import us.blindmint.codex.domain.browse.file.SelectableFile
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.file.CachedFileCompat
import us.blindmint.codex.domain.library.book.NullableBook
import us.blindmint.codex.domain.library.book.NullableBook.NotNull
import us.blindmint.codex.domain.library.book.NullableBook.Null
import us.blindmint.codex.domain.repository.FileSystemRepository
import us.blindmint.codex.domain.ui.UIText
import us.blindmint.codex.presentation.core.constants.provideExtensions
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private const val GET_BOOK_FROM_FILE = "BOOK FROM FILE, REPO"
private const val GET_FILES = "FILES, REPO"

/**
 * File System repository.
 * Manages all File System related work.
 */
@Singleton
class FileSystemRepositoryImpl @Inject constructor(
    private val application: Application,
    private val database: BookDao,
    private val fileParser: FileParser
) : FileSystemRepository {

    private val scanMutex = Mutex()

    /**
     * Gets all matching files from device.
     * Filters by [query] and sorts out not supported file formats and already added files.
     */
    override suspend fun getFiles(query: String): List<SelectableFile> = scanMutex.withLock {
        val scanContext = currentCoroutineContext()
        scanContext.ensureActive()
        Log.i(GET_FILES, "Getting files from device, query: \"$query\".")

        val existingPathsSet = database
            .getAllFilePathsAndHashes()
            .map { it.filePath.lowercase() }
            .toHashSet()
        val supportedExtensions = provideExtensions()
        val trimmedQuery = query.trim()

        /**
         * Verify that [CachedFile] is valid and can be shown correctly.
         */
        fun CachedFile.isValid(): Boolean {
            // First: Ensuring supported extension
            supportedExtensions.any { ext ->
                name.endsWith(ext, ignoreCase = true)
            }.let { if (!it) return false }

            // Second: Ensuring query to match
            if (trimmedQuery.isNotBlank()) {
                name.contains(trimmedQuery, ignoreCase = true).let {
                    if (!it) return false
                }
            }

            // Third: Ensuring that a file is not added already (O(1) lookup against URI or path)
            if (existingPathsSet.contains(uri.toString().lowercase()) ||
                existingPathsSet.contains(path.lowercase())
            ) return false

            return true
        }

        fun getAllStorages(): List<CachedFile> {
            return application.contentResolver.persistedUriPermissions.mapNotNull { permission ->
                val storage = CachedFileCompat.fromUri(
                    application,
                    permission.uri,
                    builder = CachedFileCompat.build(
                        name = UUID.randomUUID().toString(),
                        size = 0,
                        lastModified = 0
                    )
                )
                if (!storage.isDirectory) return@mapNotNull null

                storage
            }.let { storages ->
                storages.filter { storage ->
                    val normalizedStorage = storage.path.trimEnd('/')
                    storages.none {
                        val normalizedOther = it.path.trimEnd('/')
                        normalizedOther.isNotEmpty() &&
                            !normalizedOther.equals(normalizedStorage, ignoreCase = true) &&
                            normalizedStorage.startsWith("$normalizedOther/", ignoreCase = true)
                    }
                }
            }
        }

        try {
            val storages = getAllStorages()
            val files = mutableListOf<SelectableFile>()

            for (storage in storages) {
                storage.forEachFile(checkCancellation = { scanContext.ensureActive() }) { file ->
                    if (file.isValid()) {
                        files.add(SelectableFile(data = file, selected = false))
                    }
                }
            }

            Log.i(GET_FILES, "Successfully got all matching files.")
            files
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(GET_FILES, "Couldn't get all matching files.")

            emptyList()
        }
    }

    /**
     * Gets book from given file. If error happened, returns [NullableBook.Null].
     */
    override suspend fun getBookFromFile(cachedFile: CachedFile): NullableBook {
        val parsedBook = fileParser.parse(cachedFile)
        if (parsedBook == null) {
            Log.e(GET_BOOK_FROM_FILE, "Parsed file(${cachedFile.name}) is null.")
            return Null(
                cachedFile.name,
                UIText.StringResource(R.string.error_something_went_wrong)
            )
        }

        Log.i(GET_BOOK_FROM_FILE, "Successfully got book from file.")
        return NotNull(bookWithCover = parsedBook)
    }

    /**
     * Gets all files recursively from a specific folder.
     */
    override suspend fun getAllFilesFromFolder(folderUri: Uri): List<CachedFile> {
        Log.i(GET_FILES, "Getting all files from folder: $folderUri")

        return try {
            val folder = CachedFileCompat.fromUri(
                application,
                folderUri,
                builder = CachedFileCompat.build(
                    name = UUID.randomUUID().toString(),
                    size = 0,
                    lastModified = 0
                )
            )

            if (!folder.isDirectory) {
                Log.w(GET_FILES, "Provided URI is not a directory")
                return emptyList()
            }

            val files = mutableListOf<CachedFile>()
            folder.walk { file ->
                if (!file.isDirectory) {
                    files.add(file)
                }
            }

            Log.i(GET_FILES, "Found ${files.size} files in folder")
            files
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(GET_FILES, "Couldn't get files from folder.")
            emptyList()
        }
    }
}