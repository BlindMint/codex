/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser.pdf

import android.util.Log
import androidx.compose.ui.text.buildAnnotatedString
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import us.blindmint.codex.data.parser.BaseTextParser
import us.blindmint.codex.data.parser.MarkdownParser
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.reader.ReaderText
import us.blindmint.codex.presentation.core.util.clearAllMarkdown
import javax.inject.Inject

private const val PDF_TAG = "PDF Parser"

class PdfTextParser @Inject constructor(
    private val markdownParser: MarkdownParser
) : BaseTextParser() {

    companion object {
        private val HORIZONTAL_WHITESPACE_REGEX = "[ \\t\\x0B\\f]+".toRegex()
    }

    override val tag = PDF_TAG

    override suspend fun parse(cachedFile: CachedFile): List<ReaderText> = withContext(Dispatchers.IO) {
        Log.i(tag, "Started PDF parsing: ${cachedFile.name}.")

        safeParse {
            yield()

            val pdfStripper = PDFTextStripper()
            pdfStripper.paragraphStart = "</br>"

            val oldText = cachedFile.openInputStream()?.use { stream ->
                PDDocument.load(stream, MemoryUsageSetting.setupMixed(16L * 1024L * 1024L)).use { document ->
                    pdfStripper.getText(document).replace("\r", "")
                }
            } ?: return@safeParse emptyList()

            yield()

            val readerText = mutableListOf<ReaderText>()

            // Split on paragraphStart and newlines BEFORE normalizing horizontal spaces
            val paragraphs = oldText.split(pdfStripper.paragraphStart)
                .flatMap { it.split("\n") }
                .map { it.replace(HORIZONTAL_WHITESPACE_REGEX, " ").trim() }
                .filter { it.isNotBlank() }

            if (paragraphs.isEmpty()) {
                Log.e(tag, "Could not extract text from PDF.")
                return@safeParse emptyList()
            }

            if (paragraphs.size == 1) {
                val fallbackTitle = cachedFile.name.substringBeforeLast('.').trim().ifBlank { "Document" }
                readerText.add(ReaderText.Chapter(title = fallbackTitle, nested = false))
                readerText.add(ReaderText.Text(line = buildAnnotatedString { append(paragraphs[0]) }))
            } else {
                var chapterAdded = false
                paragraphs.forEach { paragraph ->
                    when (paragraph) {
                        "***", "---" -> readerText.add(ReaderText.Separator)
                        else -> {
                            if (!chapterAdded && paragraph.clearAllMarkdown().isNotBlank()) {
                                readerText.add(
                                    0, ReaderText.Chapter(
                                        title = paragraph.clearAllMarkdown(),
                                        nested = false
                                    )
                                )
                                chapterAdded = true
                            } else {
                                readerText.add(
                                    ReaderText.Text(
                                        line = buildAnnotatedString { append(paragraph) }
                                    )
                                )
                            }
                        }
                    }
                }
            }

            yield()

            if (
                readerText.filterIsInstance<ReaderText.Text>().isEmpty() ||
                readerText.filterIsInstance<ReaderText.Chapter>().isEmpty()
            ) {
                Log.e(tag, "Could not extract text from PDF.")
                return@safeParse emptyList()
            }

            Log.i(tag, "Successfully finished PDF parsing.")
            readerText
        }
    }
}
