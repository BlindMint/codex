/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser.html

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import us.blindmint.codex.data.parser.BaseFileParser
import us.blindmint.codex.data.parser.BookFactory
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.library.book.BookWithCover
import javax.inject.Inject

class HtmlFileParser @Inject constructor() : BaseFileParser() {

    override val tag = "HTML Parser"

    override suspend fun parse(cachedFile: CachedFile): BookWithCover? {
        return safeParse {
            withContext(Dispatchers.IO) {
                val document = cachedFile.openInputStream()?.use {
                    Jsoup.parse(it, null, "", Parser.htmlParser())
                } ?: return@withContext null

                val title = document.select("head > title").text().trim().run {
                    ifBlank {
                        cachedFile.name.substringBeforeLast(".").trim()
                    }
                }

                BookFactory.createWithDefaults(
                    title = title,
                    filePath = cachedFile.uri.toString()
                )
            }
        }
    }
}