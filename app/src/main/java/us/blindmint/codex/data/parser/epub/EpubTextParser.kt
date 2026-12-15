/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

@file:OptIn(ExperimentalCoroutinesApi::class)

package us.blindmint.codex.data.parser.epub

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import us.blindmint.codex.data.parser.BaseTextParser
import us.blindmint.codex.data.parser.BitmapDecodeUtils
import us.blindmint.codex.data.parser.DocumentParser
import us.blindmint.codex.data.parser.NaturalOrderComparator
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.reader.ReaderText
import us.blindmint.codex.presentation.core.constants.provideImageExtensions
import us.blindmint.codex.presentation.core.util.addAll
import us.blindmint.codex.presentation.core.util.containsVisibleText
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import javax.inject.Inject

private const val EPUB_TAG = "EPUB Parser"
private typealias Source = String

private val dispatcher = Dispatchers.IO.limitedParallelism(3)

class EpubTextParser @Inject constructor(
    private val documentParser: DocumentParser
) : BaseTextParser() {

    override val tag = EPUB_TAG

    override suspend fun parse(cachedFile: CachedFile): List<ReaderText> {
        Log.i(tag, "Started EPUB parsing: ${cachedFile.name}.")

        return safeParse {
            yield()
            var readerText = listOf<ReaderText>()

            val rawFile = cachedFile.rawFile
            if (rawFile == null || !rawFile.exists() || !rawFile.canRead()) return emptyList()

            withContext(Dispatchers.IO) {
                BitmapDecodeUtils.openZipFile(rawFile).use { zip ->
                    val allEntries = zip.entries().toList()
                    val declaredOpfPath = zip.getEntry("META-INF/container.xml")?.let { containerEntry ->
                        zip.getInputStream(containerEntry).use { input ->
                            Jsoup.parse(input, null, "", Parser.xmlParser())
                                .selectFirst("rootfile")
                                ?.attr("full-path")
                        }
                    }?.takeIf { it.isNotBlank() }?.let { BitmapDecodeUtils.safeUrlDecode(it) }

                    val opfEntry = allEntries.firstOrNull {
                        it.name.equals(declaredOpfPath, ignoreCase = true)
                    } ?: allEntries.find { entry ->
                        entry.name.endsWith(".opf", ignoreCase = true)
                    }

                    val tocEntry = allEntries.find { entry ->
                        entry.name.endsWith(".ncx", ignoreCase = true)
                    }

                    val chapterEntries = zip.getChapterEntries(opfEntry, allEntries)
                    val imageEntries = allEntries.filter {
                        provideImageExtensions().any { format ->
                            it.name.endsWith(format, ignoreCase = true)
                        }
                    }
                    val chapterTitleEntries = zip.getChapterTitleMapFromToc(tocEntry)

                    Log.i(tag, "TOC Entry: ${tocEntry?.name ?: "no toc.ncx"}")
                    Log.i(tag, "OPF Entry: ${opfEntry?.name ?: "no .opf entry"}")
                    Log.i(tag, "Chapter entries, size: ${chapterEntries.size}")
                    Log.i(tag, "Title entries, size: ${chapterTitleEntries?.size}")

                    readerText = zip.parseEpub(
                        chapterEntries = chapterEntries,
                        imageEntries = imageEntries,
                        chapterTitleEntries = chapterTitleEntries
                    )
                }
            }

            yield()

            val hasContent = readerText.any { it is ReaderText.Text || it is ReaderText.Image }
            if (
                !hasContent ||
                readerText.filterIsInstance<ReaderText.Chapter>().isEmpty()
            ) {
                Log.e(tag, "Could not extract text from EPUB.")
                return emptyList()
            }

            Log.i(tag, "Successfully finished EPUB parsing.")
            readerText
        }
    }

    /**
     * Parses text and chapters from EPUB.
     * Uses toc.ncx(if present) to retrieve titles, otherwise uses first line as title.
     *
     * @param chapterTitleEntries Titles extracted from toc.ncx.
     * @param chapterEntries [ZipEntry]s to parse.
     *
     * @return Parsed chapters and content.
     */
    private suspend fun ZipFile.parseEpub(
        chapterEntries: List<ZipEntry>,
        imageEntries: List<ZipEntry>,
        chapterTitleEntries: Map<Source, ReaderText.Chapter>?
    ): List<ReaderText> {

        val readerText = mutableListOf<ReaderText>()
        withContext(Dispatchers.IO) {
            val unformattedText = ConcurrentLinkedQueue<Pair<Int, List<ReaderText>>>()

            // Asynchronously getting all chapters with text
            val jobs = chapterEntries.mapIndexed { index, entry ->
                async(dispatcher) {
                    yield()

                    unformattedText.parseZipEntry(
                        zip = this@parseEpub,
                        index = index,
                        entry = entry,
                        imageEntries = imageEntries,
                        chapterTitleMap = chapterTitleEntries
                    )

                    yield()
                }
            }
            jobs.awaitAll()

            // Sorting chapters in correct order
            readerText.addAll {
                unformattedText.toList()
                    .sortedBy { (index, _) -> index }
                    .map { it.second }
                    .flatten()
            }
        }

        return readerText
    }

    /**
     * Parses [entry] to get it's text and chapter.
     * Adds parsed entry in [ConcurrentLinkedQueue].
     *
     * @param zip [ZipFile] of the [entry].
     * @param index Index of the [entry].
     * @param entry [ZipEntry].
     * @param chapterTitleMap Titles from [getChapterTitleMapFromToc].
     */
    private suspend fun ConcurrentLinkedQueue<Pair<Int, List<ReaderText>>>.parseZipEntry(
        zip: ZipFile,
        index: Int,
        entry: ZipEntry,
        imageEntries: List<ZipEntry>,
        chapterTitleMap: Map<Source, ReaderText.Chapter>?
    ) {
        val document = withContext(Dispatchers.IO) {
            zip.getInputStream(entry).use { input ->
                Jsoup.parse(input, null, "")
            }
        }
        var readerText = documentParser.parseDocument(
            document = document,
            zipFile = zip,
            imageEntries = imageEntries,
            includeChapter = false,
            entryPath = entry.name
        ).toMutableList()

        val hasImages = readerText.any { it is ReaderText.Image }

        // Adding chapter title from TOC if found
        getChapterTitleFromToc(
            chapterSource = entry.name,
            chapterTitleMap = chapterTitleMap
        ).apply {
            val chapter = this ?: run {
                val firstVisibleText = readerText.firstOrNull { line ->
                    line is ReaderText.Text && line.line.text.containsVisibleText()
                } as? ReaderText.Text

                when {
                    firstVisibleText != null -> ReaderText.Chapter(
                        title = firstVisibleText.line.text,
                        nested = false
                    )
                    hasImages -> ReaderText.Chapter(
                        title = entry.name
                            .substringAfterLast('/')
                            .substringBeforeLast('.')
                            .ifBlank { "Illustration" },
                        nested = false
                    )
                    else -> return
                }
            }

            readerText = readerText.dropWhile { line ->
                (line is ReaderText.Text && line.line.text.lowercase() == chapter.title.lowercase())
            }.toMutableList()

            readerText.add(
                0,
                chapter
            )
        }

        val hasContent = readerText.any { it is ReaderText.Text || it is ReaderText.Image }
        if (
            !hasContent ||
            readerText.filterIsInstance<ReaderText.Chapter>().isEmpty()
        ) {
            Log.w(EPUB_TAG, "Could not extract text from [${entry.name}].")
            return
        }

        add(index to readerText)
    }

    /**
     * Getting all titles from [tocEntry].
     *
     * @return null if [tocEntry] is null.
     */
    private suspend fun ZipFile.getChapterTitleMapFromToc(
        tocEntry: ZipEntry?
    ): Map<Source, ReaderText.Chapter>? {
        val tocDocument = tocEntry?.let { entry ->
            withContext(Dispatchers.IO) {
                getInputStream(entry).use { input ->
                    Jsoup.parse(input, null, "", Parser.xmlParser())
                }
            }
        } ?: return null

        val tocPath = tocEntry.name
        val titleMap = mutableMapOf<Source, ReaderText.Chapter>()

        tocDocument.select("navPoint").forEach { navPoint ->
            val title = navPoint.children()
                .firstOrNull { it.tagName().equals("navLabel", ignoreCase = true) }
                ?.selectFirst("text")
                ?.text()
                .let { title ->
                    if (title.isNullOrBlank()) return@forEach
                    title.trim()
                }

            val rawSource = navPoint.children()
                .firstOrNull { it.tagName().equals("content", ignoreCase = true) }
                ?.attr("src")
                ?.trim()
            if (rawSource.isNullOrBlank()) return@forEach
            val source = BitmapDecodeUtils.resolveZipPath(tocPath, rawSource).lowercase()

            val parent = navPoint.parent()
                .let { parent ->
                    if (parent == null) return@let null
                    if (!parent.tagName().equals("navPoint", ignoreCase = true)) return@let null

                    val rawParentSource = parent.children()
                        .firstOrNull { it.tagName().equals("content", ignoreCase = true) }
                        ?.attr("src")
                        ?.trim()
                    if (rawParentSource.isNullOrBlank()) return@let null
                    val parentSource = BitmapDecodeUtils.resolveZipPath(tocPath, rawParentSource).lowercase()
                    if (parentSource == source) return@let null
                    return@let parentSource
                }

            val chapter = ReaderText.Chapter(
                title = titleMap[source]?.title.run {
                    if (this == null) return@run title
                    return@run "$this / $title"
                },
                nested = titleMap[source]?.nested ?: (parent != null)
            )
            titleMap[source] = chapter
        }

        return titleMap
    }

    /**
     * Getting title from [chapterTitleMap].
     * Matches full normalized path first, falling back to basename only if unambiguous.
     *
     * @return Null if did not find matching chapters to the [chapterSource].
     */
    private fun getChapterTitleFromToc(
        chapterSource: String,
        chapterTitleMap: Map<Source, ReaderText.Chapter>?
    ): ReaderText.Chapter? {
        if (chapterTitleMap.isNullOrEmpty()) return null
        val normalizedPath = chapterSource.replace('\\', '/').trimStart('/').lowercase()
        chapterTitleMap[normalizedPath]?.let { return it }

        val baseName = normalizedPath.substringAfterLast('/').substringAfterLast(File.separator)
        val basenameMatches = chapterTitleMap.entries.filter { (key, _) ->
            key.substringAfterLast('/').substringAfterLast(File.separator) == baseName
        }
        return if (basenameMatches.size == 1) basenameMatches.first().value else null
    }

    /**
     * Getting all chapter entries.
     * If [opfEntry] is not null, then getting chapters from Spine.
     * If [opfEntry] is null, then getting chapters from the whole [ZipFile] and manually sorting them.
     *
     * @param opfEntry OPF entry. May be null.
     *
     * @return List of chapter entries in correct order (do not reorder).
     */
    private fun ZipFile.getChapterEntries(
        opfEntry: ZipEntry?,
        allEntries: List<ZipEntry>
    ): List<ZipEntry> {
        opfEntry?.let { entry ->
            val document = getInputStream(entry).use { input ->
                Jsoup.parse(input, null, "", Parser.xmlParser())
            }

            val entriesByNormalizedPath = allEntries.associateBy {
                it.name.replace('\\', '/').trimStart('/').lowercase()
            }
            val entriesByBaseName = allEntries.groupBy {
                it.name.replace('\\', '/').substringAfterLast('/').lowercase()
            }

            val manifestItems = document.select("manifest > item").associate {
                it.attr("id") to it.attr("href")
            }

            document.select("spine > itemref").mapNotNull { itemRef ->
                val spineId = itemRef.attr("idref")
                val rawHref = manifestItems[spineId]?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null

                val resolvedPath = BitmapDecodeUtils.resolveZipPath(entry.name, rawHref).lowercase()
                entriesByNormalizedPath[resolvedPath] ?: run {
                    val baseName = resolvedPath.substringAfterLast('/')
                    val matches = entriesByBaseName[baseName].orEmpty()
                    if (matches.size == 1) matches.first() else null
                }
            }.also { entries ->
                if (entries.isEmpty()) return@let

                Log.i(EPUB_TAG, "Successfully parsed OPF to get entries from spine.")
                return entries
            }
        }

        Log.w(EPUB_TAG, "Could not parse OPF, manual filtering.")
        return allEntries.filter { entry ->
            listOf(".html", ".htm", ".xhtml").any {
                entry.name.endsWith(it, ignoreCase = true)
            }
        }.sortedWith { a, b -> NaturalOrderComparator.compare(a.name, b.name) }
    }
}