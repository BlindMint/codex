/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser

import android.graphics.Bitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.yield
import org.jsoup.nodes.Document
import us.blindmint.codex.domain.reader.ReaderText
import us.blindmint.codex.presentation.core.util.clearAllMarkdown
import us.blindmint.codex.presentation.core.util.clearMarkdown
import us.blindmint.codex.presentation.core.util.containsVisibleText
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.inject.Inject

class DocumentParser @Inject constructor(
    private val markdownParser: MarkdownParser
) {
    companion object {
        private val BOLD_ITALIC_REGEX = Regex("""\*\*\*\s*(.*?)\s*\*\*\*""")
        private val BOLD_REGEX = Regex("""\*\*\s*(.*?)\s*\*\*""")
        private val ITALIC_REGEX = Regex("""_\s*(.*?)\s*_""")
        private val IMAGE_REGEX = Regex("""\[\[(.*?)\|(.*?)]]""")
    }
    /**
     * Parses document to get it's text.
     * Fixes issues such as manual line breaking in <p>.
     * Applies Markdown to the text: Bold(**), Italic(_), Section separator(---), and Links(a > href).
     *
     * @return Parsed text line by line with Markdown(all lines are not blank).
     */
    suspend fun parseDocument(
        document: Document,
        zipFile: ZipFile? = null,
        imageEntries: List<ZipEntry>? = null,
        includeChapter: Boolean = true,
        entryPath: String? = null
    ): List<ReaderText> {
        yield()

        val readerText = mutableListOf<ReaderText>()
        var chapterAdded = false

        val imageEntriesByPath = imageEntries?.associateBy { it.name.lowercase() }.orEmpty()
        val imageEntriesByBaseName = imageEntries?.groupBy {
            it.name.substringAfterLast('/').substringAfterLast(File.separator).lowercase()
        }.orEmpty()

        fun resolveImageEntry(rawSrc: String): ZipEntry? {
            if (imageEntries.isNullOrEmpty() || rawSrc.isBlank()) return null
            val decoded = BitmapDecodeUtils.safeUrlDecode(rawSrc.substringBefore('#').substringBefore('?')).trim()
            if (!decoded.containsVisibleText()) return null

            if (!entryPath.isNullOrBlank()) {
                val resolved = BitmapDecodeUtils.resolveZipPath(entryPath, rawSrc).lowercase()
                imageEntriesByPath[resolved]?.let { return it }
            }
            imageEntriesByPath[decoded.trimStart('/').lowercase()]?.let { return it }

            val baseName = decoded.substringAfterLast('/').substringAfterLast(File.separator).lowercase()
            return imageEntriesByBaseName[baseName]?.firstOrNull()
        }

        // Remove only HTML <head><title>, preserving FB2 <section><title> and <body><title>
        document.select("head > title").remove()

        val bodies = document.select("body").takeIf { it.isNotEmpty() }
            ?: listOfNotNull(document.body() ?: document)

        bodies.forEachIndexed { bodyIndex, bodyElement ->
            if (bodyIndex > 0 && readerText.isNotEmpty()) {
                readerText.add(ReaderText.Separator)
            }

            bodyElement.apply {
                // Style FB2 section/body <title> elements before <p> appends trailing newlines
                select("title").forEach { titleElement ->
                    val titleParagraphs = titleElement.select("p")
                    if (titleParagraphs.isNotEmpty()) {
                        titleParagraphs.forEach { p ->
                            p.prepend("**").append("**")
                        }
                    } else if (titleElement.wholeText().containsVisibleText()) {
                        titleElement.prepend("**").append("**\n")
                    }
                }

                // Remove manual line breaks from all <p>, <a>
                select("p").forEach { element ->
                    yield()
                    element.html(element.html().replace(Regex("\\n+"), " "))
                    element.append("\n")
                }
                select("a").forEach { element ->
                    yield()
                    element.html(element.html().replace(Regex("\\n+"), ""))
                }

                // Markdown
                select("hr").append("\n---\n")
                select("b").append("**").prepend("**")
                select("h1").append("**").prepend("**")
                select("h2").append("**").prepend("**")
                select("h3").append("**").prepend("**")
                select("strong").append("**").prepend("**")
                select("em").append("_").prepend("_")
                select("a").forEach { element ->
                    var link = element.attr("href")
                    if (!link.startsWith("http") || element.wholeText().isBlank()) return@forEach

                    if (link.startsWith("http://")) {
                        link = link.replace("http://", "https://")
                    }

                    element.prepend("[")
                    element.append("]($link)")
                }

                // Image (<img>)
                select("img").forEach { element ->
                    val matchedEntry = resolveImageEntry(element.attr("src")) ?: return@forEach
                    val entryKey = matchedEntry.name
                    val fallbackAlt = entryKey
                        .substringAfterLast('/')
                        .substringAfterLast(File.separator)
                        .substringBeforeLast(".")
                    val alt = element.attr("alt").trim().takeIf {
                        it.clearMarkdown().containsVisibleText()
                    } ?: fallbackAlt

                    element.append("\n[[$entryKey|$alt]]\n")
                }

                // Image (<image>)
                select("image").forEach { element ->
                    val rawHref = element.attr("xlink:href").ifBlank { element.attr("href") }
                    val matchedEntry = resolveImageEntry(rawHref) ?: return@forEach
                    val entryKey = matchedEntry.name
                    val alt = entryKey
                        .substringAfterLast('/')
                        .substringAfterLast(File.separator)
                        .substringBeforeLast(".")

                    element.append("\n[[$entryKey|$alt]]\n")
                }
            }.wholeText().lines().forEach { line ->
                yield()

                val formattedLine = line.replace(
                    BOLD_ITALIC_REGEX, "_**$1**_"
                ).replace(
                    BOLD_REGEX, "**$1**"
                ).replace(
                    ITALIC_REGEX, "_$1_"
                ).trim()

                if (line.containsVisibleText()) {
                    when {
                        IMAGE_REGEX.matches(line) -> {
                            val trimmedLine = line.removeSurrounding("[[", "]]")
                            val entryKey = trimmedLine.substringBefore("|")
                            val alt = "_${trimmedLine.substringAfter("|")}_"

                            val image = try {
                                val imageEntry = imageEntriesByPath[entryKey.lowercase()]
                                    ?: imageEntries?.find { image ->
                                        entryKey.equals(image.name, ignoreCase = true) ||
                                            entryKey.equals(
                                                image.name.substringAfterLast('/').substringAfterLast(File.separator),
                                                ignoreCase = true
                                            )
                                    } ?: return@forEach

                                zipFile?.getImage(imageEntry)?.asImageBitmap()
                            } catch (e: Exception) {
                                e.printStackTrace()
                                null
                            } ?: return@forEach

                            image.prepareToDraw()
                            readerText.add( // Adding image
                                ReaderText.Image(
                                    imageBitmap = image
                                )
                            )
                            readerText.add( // Adding alternative text (caption) for image
                                ReaderText.Text(
                                    markdownParser.parse(alt)
                                )
                            )
                        }

                        line == "---" || line == "***" -> readerText.add(ReaderText.Separator)

                        else -> {
                            if (
                                !chapterAdded &&
                                formattedLine.clearAllMarkdown().containsVisibleText() &&
                                includeChapter
                            ) {
                                readerText.add(
                                    0, ReaderText.Chapter(
                                        title = formattedLine.clearAllMarkdown(),
                                        nested = false
                                    )
                                )
                                chapterAdded = true
                            } else if (
                                formattedLine.clearMarkdown().containsVisibleText()
                            ) {
                                readerText.add(
                                    ReaderText.Text(
                                        line = markdownParser.parse(formattedLine)
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }

        yield()

        val hasContent = readerText.any { it is ReaderText.Text || it is ReaderText.Image }
        if (
            !hasContent ||
            (includeChapter && readerText.filterIsInstance<ReaderText.Chapter>().isEmpty())
        ) {
            return emptyList()
        }

        return readerText
    }

    /**
     * Getting bitmap from [ZipFile] bounded to avoid OOM on hi-res inline images.
     */
    private fun ZipFile.getImage(imageEntry: ZipEntry): Bitmap? {
        return BitmapDecodeUtils.decodeSampledStream(
            openStream = { getInputStream(imageEntry) },
            maxWidth = BitmapDecodeUtils.MAX_INLINE_IMAGE_WIDTH,
            maxHeight = BitmapDecodeUtils.MAX_INLINE_IMAGE_HEIGHT,
            preferredConfig = Bitmap.Config.RGB_565
        )
    }
}