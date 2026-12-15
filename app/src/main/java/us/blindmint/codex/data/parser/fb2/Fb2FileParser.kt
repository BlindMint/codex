/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser.fb2

import android.graphics.Bitmap
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import us.blindmint.codex.data.parser.BaseFileParser
import us.blindmint.codex.data.parser.BitmapDecodeUtils
import us.blindmint.codex.data.parser.BookFactory
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.library.book.BookWithCover
import javax.inject.Inject

class Fb2FileParser @Inject constructor() : BaseFileParser() {

    override val tag = "FB2 Parser"

    override suspend fun parse(cachedFile: CachedFile): BookWithCover? {
        return safeParse {
            withContext(Dispatchers.IO) {
                val document = cachedFile.openInputStream()?.use {
                    Jsoup.parse(it, null, "", Parser.xmlParser())
                } ?: return@withContext null

                val title = document.selectFirst("book-title")?.text()?.trim().run {
                    if (isNullOrBlank()) {
                        cachedFile.name.substringBeforeLast(".").trim()
                    } else {
                        this
                    }
                }

                val authors = document.select("title-info > author, author")
                    .map { authorEl ->
                        val parts = listOfNotNull(
                            authorEl.selectFirst("first-name")?.text()?.trim()?.takeIf { it.isNotBlank() },
                            authorEl.selectFirst("middle-name")?.text()?.trim()?.takeIf { it.isNotBlank() },
                            authorEl.selectFirst("last-name")?.text()?.trim()?.takeIf { it.isNotBlank() }
                        )
                        if (parts.isNotEmpty()) parts.joinToString(" ") else authorEl.text().trim()
                    }
                    .filter { it.isNotBlank() }
                    .distinct()

                val description = document.selectFirst("annotation")?.text()?.trim()
                    ?.takeIf { it.isNotBlank() }

                BookFactory.createWithDefaults(
                    title = title,
                    authors = authors,
                    description = description,
                    filePath = cachedFile.uri.toString(),
                    coverImage = extractCover(document)
                )
            }
        }
    }

    private fun extractCover(document: Document): Bitmap? {
        val image = document.selectFirst("coverpage image") ?: return null
        val href = image.attributes().asList()
            .firstOrNull { it.key.equals("href", true) || it.key.endsWith(":href", true) }
            ?.value
            ?.removePrefix("#")
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val binary = document.select("binary").firstOrNull { it.attr("id") == href }
            ?: return null
        val bytes = try {
            Base64.decode(binary.text().filterNot(Char::isWhitespace), Base64.DEFAULT)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return BitmapDecodeUtils.decodeSampledByteArray(
            bytes = bytes,
            maxWidth = BitmapDecodeUtils.MAX_COVER_WIDTH,
            maxHeight = BitmapDecodeUtils.MAX_COVER_HEIGHT
        )
    }
}
