/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser.epub

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import us.blindmint.codex.data.parser.BaseFileParser
import us.blindmint.codex.data.parser.BitmapDecodeUtils
import us.blindmint.codex.data.parser.BookFactory
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.library.book.BookWithCover
import us.blindmint.codex.domain.library.category.Category
import java.io.File
import java.util.zip.ZipFile
import javax.inject.Inject

class EpubFileParser @Inject constructor() : BaseFileParser() {

    override val tag = "EPUB_PARSER"

    override suspend fun parse(cachedFile: CachedFile): BookWithCover? {
        android.util.Log.d(tag, "Parsing EPUB file: ${cachedFile.name}")
        return safeParse {
            var book: BookWithCover? = null

            // Try to get the raw file first, but fall back to creating from path if needed
            var rawFile = cachedFile.rawFile
            if (rawFile == null || !rawFile.exists() || !rawFile.canRead()) {
                android.util.Log.d(tag, "CachedFile.rawFile is null/inaccessible, trying path: ${cachedFile.path}")
                // Try to create file from path
                if (cachedFile.path.isNotEmpty()) {
                    val fileFromPath = File(cachedFile.path)
                    if (fileFromPath.exists() && fileFromPath.canRead()) {
                        rawFile = fileFromPath
                        android.util.Log.d(tag, "Successfully created file from path: ${rawFile.absolutePath}")
                    }
                }
            }

            if (rawFile == null || !rawFile.exists() || !rawFile.canRead()) {
                android.util.Log.e(tag, "File does not exist or cannot be read: ${cachedFile.name} (path: ${cachedFile.path})")
                return null
            }

            withContext(Dispatchers.IO) {
                BitmapDecodeUtils.openZipFile(rawFile).use { zip ->
                    android.util.Log.d(tag, "Opened ZIP file, looking for OPF entries")
                    val allEntries = zip.entries().asSequence().toList()
                    val opfFiles = allEntries.filter { entry ->
                        entry.name.endsWith(".opf", ignoreCase = true)
                    }
                    android.util.Log.d(tag, "Found ${opfFiles.size} OPF files: ${opfFiles.map { it.name }}")

                    val declaredOpfPath = zip.getEntry("META-INF/container.xml")?.let { containerEntry ->
                        zip.getInputStream(containerEntry).use { input ->
                            Jsoup.parse(input, null, "", Parser.xmlParser())
                                .selectFirst("rootfile")
                                ?.attr("full-path")
                        }
                    }?.takeIf { it.isNotBlank() }?.let { BitmapDecodeUtils.safeUrlDecode(it) }
                    val opfEntry = opfFiles.firstOrNull {
                        it.name.equals(declaredOpfPath, ignoreCase = true)
                    } ?: opfFiles.firstOrNull() ?: run {
                        android.util.Log.e(tag, "No OPF file found in EPUB")
                        return@withContext
                    }

                    android.util.Log.d(tag, "Using OPF file: ${opfEntry.name}")
                    val document = zip.getInputStream(opfEntry).use { input ->
                        Jsoup.parse(input, null, "", Parser.xmlParser())
                    }

                    val title = document.selectFirst("metadata dc|title, metadata title")?.text()?.trim().orEmpty().run {
                        ifBlank {
                            cachedFile.name.substringBeforeLast(".").trim()
                        }
                    }

                    val authors = document.select("metadata dc|creator, metadata creator")
                        .map { it.text().trim() }
                        .filter { it.isNotBlank() }
                        .distinct()

                    val description = document.selectFirst("metadata dc|description, metadata description")
                        ?.text()
                        ?.let { Jsoup.parse(it).text().trim() }
                        ?.takeIf { it.isNotBlank() }

                    val manifestItems = document.select("manifest > item")
                    val coverId = document.select("metadata meta")
                        .firstOrNull { it.attr("name").equals("cover", ignoreCase = true) }
                        ?.attr("content")
                        ?.trim()
                        ?.takeIf { it.isNotBlank() }

                    val coverImage = manifestItems.firstOrNull { item ->
                        item.attr("properties").split(Regex("\\s+")).any {
                            it.equals("cover-image", ignoreCase = true)
                        }
                    }?.attr("href")?.takeIf { it.isNotBlank() }
                        ?: coverId?.let { id ->
                            manifestItems.firstOrNull { item ->
                                item.attr("id") == id &&
                                    (item.attr("media-type").isBlank() ||
                                        item.attr("media-type").startsWith("image/", ignoreCase = true))
                            }?.attr("href")?.takeIf { it.isNotBlank() }
                                ?: manifestItems.firstOrNull { item ->
                                    item.attr("media-type").startsWith("image/", ignoreCase = true) &&
                                        item.attr("href").equals(id, ignoreCase = true)
                                }?.attr("href")?.takeIf { it.isNotBlank() }
                        }
                        ?: manifestItems.firstOrNull { item ->
                            val id = item.attr("id").lowercase()
                            val href = item.attr("href").lowercase()
                            item.attr("media-type").startsWith("image/", ignoreCase = true) &&
                                (id.contains("cover") || href.contains("cover") || href.contains("front"))
                        }?.attr("href")?.takeIf { it.isNotBlank() }
                        ?: manifestItems.firstOrNull { item ->
                            item.attr("media-type").startsWith("image/", ignoreCase = true)
                        }?.attr("href")?.takeIf { it.isNotBlank() }

                    book = BookFactory.createWithDefaults(
                        title = title,
                        authors = authors,
                        description = description,
                        filePath = cachedFile.uri.toString(),
                        category = Category.entries[0],
                        coverImage = extractCoverImageBitmap(zip, allEntries, opfEntry.name, coverImage)
                    )
                }
            }
            book?.let {
                android.util.Log.d(tag, "Successfully parsed EPUB: ${it.book.title}")
            } ?: android.util.Log.e(tag, "EPUB parsing returned null")
            book
        }
    }

    private fun extractCoverImageBitmap(
        zip: ZipFile,
        entries: List<java.util.zip.ZipEntry>,
        opfPath: String,
        coverImagePath: String?
    ): Bitmap? {
        if (coverImagePath.isNullOrBlank()) {
            return null
        }

        val resolvedPath = BitmapDecodeUtils.resolveZipPath(opfPath, coverImagePath)
        val entry = zip.getEntry(resolvedPath)
            ?: entries.firstOrNull { it.name.equals(resolvedPath, ignoreCase = true) }
            ?: run {
                val baseName = resolvedPath.substringAfterLast('/')
                entries.firstOrNull { it.name.substringAfterLast('/').equals(baseName, ignoreCase = true) }
            }
            ?: return null

        return BitmapDecodeUtils.decodeSampledStream(
            openStream = { zip.getInputStream(entry) },
            maxWidth = BitmapDecodeUtils.MAX_COVER_WIDTH,
            maxHeight = BitmapDecodeUtils.MAX_COVER_HEIGHT
        )
    }
}
