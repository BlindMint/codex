/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.domain.file

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.compose.runtime.Immutable
import com.anggrayudi.storage.file.DocumentFileCompat
import com.anggrayudi.storage.file.getAbsolutePath
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

private const val HEX_CHARS = "0123456789abcdef"

/**
 * Cached File.
 * Faster than [androidx.documentfile.provider.DocumentFile].
 * Saves all it's variables after initialized.
 */
@Suppress("unused", "MemberVisibilityCanBePrivate")
@Immutable
class CachedFile(
    private val context: Context,
    val uri: Uri,
    private val builder: CachedFileBuilder? = null
) {
    @Immutable
    private data class QueryParams(
        val name: String,
        val size: Long,
        val lastModified: Long,
        val isDirectory: Boolean
    )

    private val queryParams by lazy {
        getFileQueryParams()
    }
    val path: String by lazy { builder?.path ?: getFilePath() }
    val rawFile: File? by lazy { storeInCache() }

    val name: String get() = builder?.name ?: queryParams.name
    val size: Long get() = builder?.size ?: queryParams.size
    val lastModified: Long get() = builder?.lastModified ?: queryParams.lastModified
    val isDirectory: Boolean get() = builder?.isDirectory ?: queryParams.isDirectory

    private fun resolveLocalFile(): File? {
        return when {
            uri.scheme == "file" -> uri.path?.let(::File)
            uri.scheme.isNullOrBlank() && uri.path?.startsWith("/") == true -> File(uri.path!!)
            else -> null
        }
    }

    fun canAccess(): Boolean {
        return try {
            val localFile = resolveLocalFile()
            if (localFile != null) {
                localFile.exists() && localFile.canRead()
            } else {
                context.contentResolver.query(uri, null, null, null, null)?.let {
                    it.close()
                    return true
                }
                throw Exception("Could not access URI: $uri")
            }
        } catch (e: Exception) {
            false
        }
    }

    fun openInputStream(): InputStream? {
        return try {
            val localFile = resolveLocalFile()
            if (localFile != null) {
                if (localFile.exists() && localFile.canRead()) localFile.inputStream() else null
            } else {
                context.contentResolver.openInputStream(uri)
                    ?: throw Exception("Failed to open InputStream for URI: $uri")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun openFileDescriptor(): ParcelFileDescriptor? {
        return try {
            val localFile = resolveLocalFile()
            if (localFile != null) {
                if (localFile.exists() && localFile.canRead()) {
                    ParcelFileDescriptor.open(localFile, ParcelFileDescriptor.MODE_READ_ONLY)
                } else {
                    null
                }
            } else {
                context.contentResolver.openFileDescriptor(uri, "r")
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    fun listFiles(forEach: ((CachedFile) -> Unit)? = null): List<CachedFile> {
        val cachedFiles = mutableListOf<CachedFile>()
        forEachChild { file ->
            forEach?.invoke(file)
            cachedFiles.add(file)
        }
        return cachedFiles
    }

    private fun forEachChild(
        checkCancellation: () -> Unit = {},
        action: (CachedFile) -> Unit
    ) {
        checkCancellation()
        if (!isDirectory) return

        val nameColumn = DocumentsContract.Document.COLUMN_DISPLAY_NAME
        val uriColumn = DocumentsContract.Document.COLUMN_DOCUMENT_ID
        val sizeColumn = DocumentsContract.Document.COLUMN_SIZE
        val lastModifiedColumn = DocumentsContract.Document.COLUMN_LAST_MODIFIED
        val isDirectoryColumn = DocumentsContract.Document.COLUMN_MIME_TYPE

        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            uri,
            DocumentsContract.getDocumentId(uri)
        )

        try {
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    nameColumn,
                    uriColumn,
                    sizeColumn,
                    lastModifiedColumn,
                    isDirectoryColumn
                ),
                null, null, null
            )?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(nameColumn)
                val uriIndex = cursor.getColumnIndex(uriColumn)
                val sizeIndex = cursor.getColumnIndex(sizeColumn)
                val lastModifiedIndex = cursor.getColumnIndex(lastModifiedColumn)
                val isDirectoryIndex = cursor.getColumnIndex(isDirectoryColumn)

                if (uriIndex < 0) return

                while (cursor.moveToNext()) {
                    checkCancellation()
                    val documentId = if (!cursor.isNull(uriIndex)) cursor.getString(uriIndex) else null
                    if (documentId.isNullOrBlank()) continue

                    val rawName = if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        cursor.getString(nameIndex)
                    } else {
                        null
                    }
                    val nameQuery = rawName?.takeIf { it.isNotBlank() }
                        ?: documentId.substringAfterLast('/').substringAfterLast(':')
                    if (nameQuery.isBlank()) continue

                    val pathQuery = "$path/$nameQuery"
                    val uriQuery = DocumentsContract.buildDocumentUriUsingTree(
                        uri,
                        documentId
                    )
                    val sizeQuery = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        cursor.getLong(sizeIndex)
                    } else {
                        0L
                    }
                    val lastModifiedQuery = if (lastModifiedIndex >= 0 && !cursor.isNull(lastModifiedIndex)) {
                        cursor.getLong(lastModifiedIndex)
                    } else {
                        0L
                    }
                    val mimeType = if (isDirectoryIndex >= 0 && !cursor.isNull(isDirectoryIndex)) {
                        cursor.getString(isDirectoryIndex)
                    } else {
                        null
                    }
                    val isDirectoryQuery = mimeType == DocumentsContract.Document.MIME_TYPE_DIR

                    val queryFile = CachedFile(
                        context = context,
                        uri = uriQuery,
                        builder = CachedFileCompat.build(
                            name = nameQuery,
                            path = pathQuery,
                            size = sizeQuery,
                            lastModified = lastModifiedQuery,
                            isDirectory = isDirectoryQuery
                        )
                    )

                    action(queryFile)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Visits descendants without collecting files. Each directory cursor is closed before
     * opening another, and only pending directories and visited directory URIs are retained.
     */
    fun forEachFile(
        checkCancellation: () -> Unit = {},
        action: (CachedFile) -> Unit
    ) {
        visitDescendants(includeDirectories = false, checkCancellation, action)
    }

    private fun visitDescendants(
        includeDirectories: Boolean,
        checkCancellation: () -> Unit,
        action: (CachedFile) -> Unit
    ) {
        val pending = ArrayDeque<CachedFile>()
        val visited = hashSetOf<Uri>()
        pending.addLast(this)
        while (pending.isNotEmpty()) {
            checkCancellation()
            val directory = pending.removeLast()
            if (!visited.add(directory.uri)) continue
            directory.forEachChild(checkCancellation) { child ->
                if (child.isDirectory) {
                    if (includeDirectories) action(child)
                    pending.addLast(child)
                } else {
                    action(child)
                }
            }
        }
    }

    fun walk(
        includeDirectories: Boolean = false,
        forEach: ((CachedFile) -> Unit)? = null
    ): List<CachedFile> {
        val cachedFiles = mutableListOf<CachedFile>()

        visitDescendants(includeDirectories, checkCancellation = {}) { file ->
            if (!file.isDirectory) forEach?.invoke(file)
            cachedFiles.add(file)
        }

        return cachedFiles
    }

    internal fun buildCacheFileName(): String {
        val keyMaterial = "$uri\u0000$size\u0000$lastModified"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(keyMaterial.toByteArray(Charsets.UTF_8))
        val hash = buildString(digest.size * 2) {
            for (byte in digest) {
                val value = byte.toInt() and 0xFF
                append(HEX_CHARS[value ushr 4])
                append(HEX_CHARS[value and 0x0F])
            }
        }
        val extension = name.substringAfterLast('.', "")
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .take(10)
            .takeIf { it.isNotEmpty() }
        return if (extension != null) "cached_$hash.$extension" else "cached_$hash"
    }

    /**
     * Copies the file to [context].cacheDir and provides [java.io.File].
     *
     * @return null if the file is directory or failed
     */
    private fun storeInCache(): File? {
        if (isDirectory) return null

        val localFile = resolveLocalFile()
        if (localFile != null) {
            return if (localFile.exists() && localFile.canRead()) localFile else null
        }

        val cacheDir = context.cacheDir
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val fileName = buildCacheFileName()
        val cacheFile = File(cacheDir, fileName)
        val expectedSize = size

        // If already cached and size matches (when known), refresh LRU mtime and return
        if (cacheFile.exists() && cacheFile.length() > 0 && (expectedSize <= 0L || cacheFile.length() == expectedSize)) {
            cacheFile.setLastModified(System.currentTimeMillis())
            return cacheFile
        }

        val tempFile = File(cacheDir, "$fileName.${UUID.randomUUID()}.tmp")

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("Failed to open InputStream.")

            input.use { inputStream ->
                BufferedOutputStream(FileOutputStream(tempFile)).use { output ->
                    inputStream.copyTo(output)
                }
            }

            if (!tempFile.renameTo(cacheFile)) {
                // Another concurrent load may have already renamed; check if cache is valid
                tempFile.delete()
                if (cacheFile.exists() && cacheFile.length() > 0 && (expectedSize <= 0L || cacheFile.length() == expectedSize)) {
                    cacheFile.setLastModified(System.currentTimeMillis())
                    return cacheFile
                }
                throw IllegalStateException("Failed to rename .tmp file and no cached file exists.")
            }
            cacheFile.setLastModified(System.currentTimeMillis())
            evictCacheIfNeeded(cacheDir, preserveFile = cacheFile)
        } catch (e: Exception) {
            e.printStackTrace()
            tempFile.delete()
            return null
        }

        return cacheFile
    }

    private fun getFileQueryParams(): QueryParams {
        val localFile = resolveLocalFile()
        if (localFile != null) {
            val exists = localFile.exists()
            return QueryParams(
                name = builder?.name ?: localFile.name.ifBlank { "unknown_${UUID.randomUUID()}" },
                size = builder?.size ?: if (exists) localFile.length() else 0L,
                lastModified = builder?.lastModified ?: if (exists) localFile.lastModified() else 0L,
                isDirectory = builder?.isDirectory ?: localFile.isDirectory
            )
        }

        val nameColumn = DocumentsContract.Document.COLUMN_DISPLAY_NAME
        val sizeColumn = DocumentsContract.Document.COLUMN_SIZE
        val lastModifiedColumn = DocumentsContract.Document.COLUMN_LAST_MODIFIED
        val isDirectoryColumn = DocumentsContract.Document.COLUMN_MIME_TYPE

        val projection = mutableListOf<String>().apply {
            if (builder?.name == null) add(nameColumn)
            if (builder?.size == null) add(sizeColumn)
            if (builder?.lastModified == null) add(lastModifiedColumn)
            if (builder?.isDirectory == null) add(isDirectoryColumn)
        }

        if (projection.isEmpty() && builder != null) {
            return QueryParams(
                name = builder.name!!,
                size = builder.size!!,
                lastModified = builder.lastModified!!,
                isDirectory = builder.isDirectory!!
            )
        }

        try {
            context.contentResolver.query(
                uri,
                null, // Use null projection for maximum compatibility with all content providers
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    var nameQuery: String? = builder?.name
                    var sizeQuery: Long? = builder?.size
                    var lastModifiedQuery: Long? = builder?.lastModified
                    var isDirectoryQuery: Boolean? = builder?.isDirectory

                    // Use getColumnIndex() instead of getColumnIndexOrThrow() so that
                    // missing columns (common with FileProvider URIs) don't fail the query
                    if (nameQuery == null) {
                        val idx = cursor.getColumnIndex(nameColumn)
                        if (idx >= 0) nameQuery = cursor.getString(idx)
                    }
                    if (sizeQuery == null) {
                        val idx = cursor.getColumnIndex(sizeColumn)
                        if (idx >= 0) sizeQuery = cursor.getLong(idx)
                    }
                    if (lastModifiedQuery == null) {
                        val idx = cursor.getColumnIndex(lastModifiedColumn)
                        if (idx >= 0) lastModifiedQuery = cursor.getLong(idx)
                    }
                    if (isDirectoryQuery == null) {
                        val idx = cursor.getColumnIndex(isDirectoryColumn)
                        if (idx >= 0) {
                            val mimeType = cursor.getString(idx)
                            isDirectoryQuery = mimeType == DocumentsContract.Document.MIME_TYPE_DIR
                        }
                    }

                    // Fall back to extracting filename from URI path if display name is unavailable
                    if (nameQuery == null) {
                        nameQuery = uri.lastPathSegment
                            ?.substringAfterLast('/')
                            ?.takeIf { it.isNotBlank() }
                    }

                    return QueryParams(
                        name = nameQuery ?: "unknown_${UUID.randomUUID()}",
                        size = sizeQuery ?: 0,
                        lastModified = lastModifiedQuery ?: 0,
                        isDirectory = isDirectoryQuery ?: false
                    )
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Last resort: try to extract filename from URI path
        val fallbackName = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: "unknown_${UUID.randomUUID()}"

        return QueryParams(
            name = fallbackName,
            size = 0,
            lastModified = 0,
            isDirectory = false
        )
    }

    private fun getFilePath(): String {
        val localFile = resolveLocalFile()
        if (localFile != null) return localFile.absolutePath.trimEnd('/')
        val tempFile = DocumentFileCompat.fromUri(context, uri)
        return tempFile?.getAbsolutePath(context)?.trimEnd('/') ?: ""
    }

    companion object {
        const val MAX_CACHE_BYTES: Long = 256L * 1024L * 1024L

        /**
         * Enforces a bounded LRU disk budget for `cached_*` files in [cacheDir] without
         * ever deleting [cacheDir] itself or unrelated caches (e.g. Coil/WebView).
         */
        fun evictCacheIfNeeded(
            cacheDir: File,
            maxBytes: Long = MAX_CACHE_BYTES,
            preserveFile: File? = null
        ) {
            val entries = cacheDir.listFiles { file ->
                file.isFile && file.name.startsWith("cached_") && !file.name.endsWith(".tmp")
            } ?: return

            var totalBytes = entries.sumOf { it.length() }
            if (totalBytes <= maxBytes) return

            val preservePath = preserveFile?.absolutePath
            entries.sortBy { it.lastModified() }
            for (file in entries) {
                if (totalBytes <= maxBytes) break
                if (file.absolutePath == preservePath) continue
                val size = file.length()
                if (file.delete()) {
                    totalBytes -= size
                }
            }
        }
    }
}