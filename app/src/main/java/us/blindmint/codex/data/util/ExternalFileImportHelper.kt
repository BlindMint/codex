/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.util

import us.blindmint.codex.data.parser.FormatDetector
import java.io.File
import java.util.zip.ZipFile

/**
 * Helpers for sanitizing filenames and detecting supported book/comic extensions
 * when opening external URIs (e.g., email attachments or cloud document providers).
 */
object ExternalFileImportHelper {

    private const val MAX_BASE_NAME_LENGTH = 100

    private val MIME_TO_EXTENSION = mapOf(
        "application/pdf" to "pdf",
        "application/epub+zip" to "epub",
        "application/epub" to "epub",
        "text/plain" to "txt",
        "text/markdown" to "md",
        "text/x-markdown" to "md",
        "text/html" to "html",
        "application/xhtml+xml" to "html",
        "application/x-fictionbook+xml" to "fb2",
        "application/fb2" to "fb2",
        "application/x-fb2" to "fb2",
        "application/vnd.oasis.opendocument.flat.text" to "fodt",
        "application/vnd.oasis.opendocument.text-flat-xml" to "fodt",
        "application/x-cbz" to "cbz",
        "application/vnd.comicbook+zip" to "cbz",
        "application/x-cbr" to "cbr",
        "application/vnd.comicbook-rar" to "cbr",
        "application/x-cb7" to "cb7",
        "application/x-7z-compressed" to "cb7"
    )

    private val PDF_MAGIC = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D) // %PDF-
    private val ZIP_MAGIC = byteArrayOf(0x50, 0x4B, 0x03, 0x04) // PK\x03\x04
    private val RAR_MAGIC = byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07) // Rar!\x1A\x07
    private val SEVEN_Z_MAGIC = byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)

    fun sanitizeFileName(rawName: String?, fallbackBase: String = "import"): String {
        val rawSegment = rawName
            .orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()

        val cleaned = buildString(rawSegment.length) {
            for (ch in rawSegment) {
                when {
                    ch.code < 0x20 || ch.code == 0x7F -> continue
                    ch in charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|') -> append('_')
                    else -> append(ch)
                }
            }
        }
            .replace(Regex("\\.{2,}"), ".")
            .trim('.', ' ')

        if (cleaned.isBlank()) return fallbackBase

        val dotIndex = cleaned.lastIndexOf('.')
        return if (dotIndex in 1 until cleaned.lastIndex) {
            val base = cleaned.substring(0, dotIndex).trim('.', ' ').take(MAX_BASE_NAME_LENGTH).ifBlank { fallbackBase }
            val ext = cleaned.substring(dotIndex + 1).filter { it.isLetterOrDigit() }.take(12)
            if (ext.isNotEmpty()) "$base.$ext" else base
        } else {
            cleaned.take(MAX_BASE_NAME_LENGTH).ifBlank { fallbackBase }
        }
    }

    fun inferExtensionFromMimeType(mimeType: String?): String? {
        val normalized = mimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            ?: return null
        return MIME_TO_EXTENSION[normalized]
    }

    fun sniffExtensionFromBytes(header: ByteArray, copiedFile: File? = null): String? {
        if (header.isEmpty()) return null

        if (containsSequence(header, PDF_MAGIC)) return "pdf"
        if (startsWithSequence(header, RAR_MAGIC)) return "cbr"
        if (startsWithSequence(header, SEVEN_Z_MAGIC)) return "cb7"
        if (startsWithSequence(header, ZIP_MAGIC)) {
            return classifyZipArchive(header, copiedFile)
        }

        val textPrefix = decodeLeadingText(header)
        if (textPrefix != null) {
            val lower = textPrefix.lowercase()
            return when {
                "<fictionbook" in lower -> "fb2"
                "<office:document" in lower && "opendocument" in lower -> "fodt"
                lower.startsWith("<!doctype html") || lower.startsWith("<html") || "<html " in lower -> "html"
                else -> null
            }
        }
        return null
    }

    /**
     * Ensures [sanitizedName] has a supported extension, falling back to MIME type and
     * magic-byte inspection when an external provider omits the extension.
     */
    fun ensureSupportedExtension(
        sanitizedName: String,
        mimeType: String?,
        header: ByteArray,
        copiedFile: File? = null
    ): String {
        if (FormatDetector.detect(sanitizedName) != FormatDetector.Format.UNKNOWN) {
            return sanitizedName
        }
        val inferred = inferExtensionFromMimeType(mimeType)
            ?: sniffExtensionFromBytes(header, copiedFile)
            ?: return sanitizedName
        return "$sanitizedName.$inferred"
    }

    /**
     * Returns true if SAF [docId] lies inside (or equals) [treeDocId], respecting both
     * storage-root (":") and directory ("/") boundaries so "primary:Books2" does not
     * match "primary:Books".
     */
    fun isDocumentIdUnderTree(treeDocId: String, docId: String): Boolean {
        if (treeDocId.isBlank() || docId.isBlank()) return false
        if (docId == treeDocId) return true
        return if (treeDocId.endsWith(":")) {
            docId.startsWith(treeDocId)
        } else {
            docId.startsWith("$treeDocId/")
        }
    }

    private fun classifyZipArchive(header: ByteArray, copiedFile: File?): String {
        val asciiHeader = String(header, Charsets.ISO_8859_1)
        if ("mimetypeapplication/epub+zip" in asciiHeader) {
            return "epub"
        }
        if (copiedFile != null && copiedFile.exists() && copiedFile.length() > 0L) {
            runCatching {
                ZipFile(copiedFile).use { zip ->
                    val mimeEntry = zip.getEntry("mimetype")
                    if (mimeEntry != null) {
                        val mimeContent = zip.getInputStream(mimeEntry).use {
                            it.bufferedReader().readText().trim()
                        }
                        if (mimeContent.equals("application/epub+zip", ignoreCase = true)) {
                            return "epub"
                        }
                    }
                    if (zip.getEntry("META-INF/container.xml") != null) {
                        return "epub"
                    }
                }
            }
        }
        return "cbz"
    }

    private fun startsWithSequence(bytes: ByteArray, sequence: ByteArray): Boolean {
        if (bytes.size < sequence.size) return false
        for (i in sequence.indices) {
            if (bytes[i] != sequence[i]) return false
        }
        return true
    }

    private fun containsSequence(bytes: ByteArray, sequence: ByteArray): Boolean {
        if (bytes.size < sequence.size) return false
        outer@ for (offset in 0..(bytes.size - sequence.size)) {
            for (i in sequence.indices) {
                if (bytes[offset + i] != sequence[i]) continue@outer
            }
            return true
        }
        return false
    }

    private fun decodeLeadingText(header: ByteArray): String? {
        var start = 0
        if (header.size >= 3 &&
            header[0] == 0xEF.toByte() &&
            header[1] == 0xBB.toByte() &&
            header[2] == 0xBF.toByte()
        ) {
            start = 3
        }
        // Reject binary data containing NUL bytes
        for (i in start until header.size) {
            if (header[i] == 0.toByte()) return null
        }
        return String(header, start, header.size - start, Charsets.UTF_8).trimStart()
    }
}
