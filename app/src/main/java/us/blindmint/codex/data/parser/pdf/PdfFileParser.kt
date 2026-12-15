/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser.pdf

import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.blindmint.codex.data.parser.BaseFileParser
import us.blindmint.codex.data.parser.BookFactory
import us.blindmint.codex.data.util.CoverExtractor
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.library.book.BookWithCover
import javax.inject.Inject

class PdfFileParser @Inject constructor(
    private val coverExtractor: CoverExtractor
) : BaseFileParser() {

    override val tag = "PDF Parser"

    private data class PdfMetadata(
        val title: String,
        val authors: List<String>,
        val description: String?,
        val pageCount: Int
    )

    override suspend fun parse(cachedFile: CachedFile): BookWithCover? = withContext(Dispatchers.IO) {
        safeParse {
            val metadata = cachedFile.openInputStream()?.use { stream ->
                PDDocument.load(stream, MemoryUsageSetting.setupMixed(16L * 1024L * 1024L)).use { document ->
                    val rawTitle = document.documentInformation.title?.trim()
                    val title = if (!rawTitle.isNullOrBlank()) {
                        rawTitle
                    } else {
                        cachedFile.name.substringBeforeLast(".").trim()
                    }
                    val authors = document.documentInformation.author?.trim().run {
                        if (isNullOrBlank()) emptyList()
                        else listOf(this)
                    }
                    val description = document.documentInformation.subject?.trim()?.ifBlank { null }
                    PdfMetadata(
                        title = title,
                        authors = authors,
                        description = description,
                        pageCount = document.numberOfPages
                    )
                }
            } ?: return@safeParse null

            BookFactory.createWithDefaults(
                title = metadata.title,
                authors = metadata.authors,
                description = metadata.description,
                filePath = cachedFile.uri.toString(),
                pageCount = metadata.pageCount,
                coverImage = coverExtractor.extractPdfPageAsCover(cachedFile, 0)
            )
        }
    }
}
