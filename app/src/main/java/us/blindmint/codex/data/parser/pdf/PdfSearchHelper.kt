/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser.pdf

import android.util.Log
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.reader.SearchResult
import java.util.regex.Pattern
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PdfSearchHelper"

@Singleton
class PdfSearchHelper @Inject constructor() {

    data class PageText(
        val pageNumber: Int,
        val text: String
    )

    suspend fun extractAllPagesText(cachedFile: CachedFile): List<PageText> = withContext(Dispatchers.IO) {
        try {
            val pages = mutableListOf<PageText>()
            cachedFile.openInputStream()?.use { stream ->
                PDDocument.load(stream, MemoryUsageSetting.setupMixed(16L * 1024L * 1024L)).use { document ->
                    val stripper = PDFTextStripper()
                    stripper.paragraphStart = "\n"

                    val totalPages = document.numberOfPages

                    for (pageNum in 1..totalPages) {
                        stripper.startPage = pageNum
                        stripper.endPage = pageNum
                        val pageText = stripper.getText(document)
                            .replace("\r", "")
                            .trim()

                        if (pageText.isNotEmpty()) {
                            pages.add(PageText(pageNumber = pageNum, text = pageText))
                        }
                    }
                }
            }
            pages
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract PDF text for search", e)
            emptyList()
        }
    }

    fun searchInPages(
        pagesText: List<PageText>,
        query: String
    ): List<SearchResult> {
        if (query.isBlank() || pagesText.isEmpty()) return emptyList()

        val results = mutableListOf<SearchResult>()
        // Match directly against original text so Unicode case-expansion (e.g. 'İ') never shifts offsets
        val pattern = Pattern.compile(
            Pattern.quote(query),
            Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
        )

        pagesText.forEach { pageText ->
            val matcher = pattern.matcher(pageText.text)
            var searchStart = 0
            while (searchStart <= pageText.text.length && matcher.find(searchStart)) {
                val matchStart = matcher.start()
                val matchEnd = matcher.end()
                val (matchedText, beforeContext, afterContext) = extractContext(
                    pageText.text,
                    matchStart,
                    matchEnd
                )

                results.add(
                    SearchResult(
                        textIndex = matchStart,
                        fullText = pageText.text,
                        matchedText = matchedText,
                        beforeContext = beforeContext,
                        afterContext = afterContext,
                        pageNumber = pageText.pageNumber
                    )
                )

                searchStart = matchStart + 1
            }
        }

        return results
    }

    private fun extractContext(
        text: String,
        matchStart: Int,
        matchEnd: Int
    ): Triple<String, String, String> {
        val safeStart = matchStart.coerceIn(0, text.length)
        val safeEnd = matchEnd.coerceIn(safeStart, text.length)
        val matchedText = text.substring(safeStart, safeEnd)

        val beforeStart = (safeStart - 25).coerceAtLeast(0)
        val beforeContext = text.substring(beforeStart, safeStart).trimStart()

        val afterEnd = (safeEnd + 25).coerceAtMost(text.length)
        val afterContext = text.substring(safeEnd, afterEnd).trimEnd()

        return Triple(matchedText, beforeContext, afterContext)
    }
}
