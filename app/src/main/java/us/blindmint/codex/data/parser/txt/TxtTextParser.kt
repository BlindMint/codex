/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser.txt

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import us.blindmint.codex.data.parser.BaseTextParser
import us.blindmint.codex.data.parser.MarkdownParser
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.reader.ReaderText
import us.blindmint.codex.presentation.core.util.clearAllMarkdown
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import javax.inject.Inject

private const val TXT_TAG = "TXT Parser"

class TxtTextParser @Inject constructor(
    private val markdownParser: MarkdownParser
) : BaseTextParser() {

    override val tag = TXT_TAG

    override suspend fun parse(cachedFile: CachedFile): List<ReaderText> {
        Log.i(tag, "Started TXT parsing: ${cachedFile.name}.")

        return safeParse {
            val readerText = mutableListOf<ReaderText>()
            var chapterAdded = false
            var firstLineRaw: String? = null

            withContext(Dispatchers.IO) {
                cachedFile.openInputStream()?.use { rawStream ->
                    val (buffered, charset) = detectCharsetFromBom(rawStream)
                    buffered.bufferedReader(charset).use { reader ->
                        reader.forEachLine { line ->
                            if (line.isNotBlank()) {
                                when (line.trim()) {
                                    "***", "---" -> readerText.add(
                                        ReaderText.Separator
                                    )

                                    else -> {
                                        if (!chapterAdded && line.clearAllMarkdown().isNotBlank()) {
                                            firstLineRaw = line
                                            readerText.add(
                                                0, ReaderText.Chapter(
                                                    title = line.clearAllMarkdown(),
                                                    nested = false
                                                )
                                            )
                                            chapterAdded = true
                                        } else readerText.add(
                                            ReaderText.Text(
                                                line = markdownParser.parse(line)
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            yield()

            // Single-line TXT file: synthesize chapter title from filename and keep line as text
            if (
                readerText.filterIsInstance<ReaderText.Text>().isEmpty() &&
                firstLineRaw != null
            ) {
                val fallbackTitle = cachedFile.name.substringBeforeLast(".").trim()
                    .ifBlank { cachedFile.name }
                readerText.clear()
                readerText.add(ReaderText.Chapter(title = fallbackTitle, nested = false))
                readerText.add(ReaderText.Text(line = markdownParser.parse(firstLineRaw!!)))
            }

            if (
                readerText.filterIsInstance<ReaderText.Text>().isEmpty() ||
                readerText.filterIsInstance<ReaderText.Chapter>().isEmpty()
            ) {
                Log.e(tag, "Could not extract text from TXT.")
                return emptyList()
            }

            Log.i(tag, "Successfully finished TXT parsing.")
            readerText
        }
    }

    private fun detectCharsetFromBom(inputStream: InputStream): Pair<BufferedInputStream, Charset> {
        val buffered = BufferedInputStream(inputStream)
        buffered.mark(4)
        val bom = ByteArray(4)
        val read = buffered.read(bom)
        buffered.reset()

        return when {
            read >= 3 && bom[0] == 0xEF.toByte() && bom[1] == 0xBB.toByte() && bom[2] == 0xBF.toByte() -> {
                buffered.skip(3)
                buffered to StandardCharsets.UTF_8
            }
            read >= 2 && bom[0] == 0xFF.toByte() && bom[1] == 0xFE.toByte() -> {
                buffered.skip(2)
                buffered to StandardCharsets.UTF_16LE
            }
            read >= 2 && bom[0] == 0xFE.toByte() && bom[1] == 0xFF.toByte() -> {
                buffered.skip(2)
                buffered to StandardCharsets.UTF_16BE
            }
            else -> buffered to StandardCharsets.UTF_8
        }
    }
}