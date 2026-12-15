/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser

import android.graphics.Bitmap
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.commonmark.parser.Parser as CommonmarkParser
import org.jsoup.Jsoup
import org.jsoup.parser.Parser as JsoupParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import us.blindmint.codex.data.parser.epub.EpubFileParser
import us.blindmint.codex.data.parser.epub.EpubTextParser
import us.blindmint.codex.data.parser.fb2.Fb2FileParser
import us.blindmint.codex.data.parser.fodt.FodtTextParser
import us.blindmint.codex.data.parser.opf.OpfParser
import us.blindmint.codex.data.parser.opf.OpfWriter
import us.blindmint.codex.data.parser.txt.TxtTextParser
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.file.CachedFileBuilder
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.domain.reader.ReaderText
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
class FormatParsersTest {

    private val context = RuntimeEnvironment.getApplication()
    private val markdownParser = MarkdownParser(CommonmarkParser.builder().build())
    private val documentParser = DocumentParser(markdownParser)

    private fun cachedFileFor(file: File): CachedFile {
        return CachedFile(
            context = context,
            uri = Uri.fromFile(file),
            builder = CachedFileBuilder(
                name = file.name,
                path = file.absolutePath,
                size = file.length(),
                lastModified = file.lastModified(),
                isDirectory = false
            )
        )
    }

    private fun tinyPngBytes(width: Int = 8, height: Int = 8): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private fun createZip(name: String, entries: Map<String, ByteArray>): File {
        val file = File.createTempFile(name, ".epub", context.cacheDir)
        file.deleteOnExit()
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            entries.forEach { (entryName, bytes) ->
                zos.putNextEntry(ZipEntry(entryName))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun epubFileParser_separatesCoAuthors_prefersCoverHeuristic_andHandlesUnencodedPercent() = runBlocking {
        val containerXml = """
            <?xml version="1.0"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent()

        val opfXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>Multi Author Book</dc:title>
                <dc:creator>Alice Smith</dc:creator>
                <dc:creator>Bob Jones</dc:creator>
                <dc:description>A great story.</dc:description>
              </metadata>
              <manifest>
                <item id="img1" href="images/aaa_banner.png" media-type="image/png"/>
                <item id="img2" href="images/100%_cover.png" media-type="image/png"/>
              </manifest>
            </package>
        """.trimIndent()

        val epubFile = createZip(
            "coauthor",
            mapOf(
                "META-INF/container.xml" to containerXml.toByteArray(),
                "OEBPS/content.opf" to opfXml.toByteArray(),
                "OEBPS/images/aaa_banner.png" to tinyPngBytes(4, 4),
                "OEBPS/images/100%_cover.png" to tinyPngBytes(12, 16)
            )
        )

        val parsed = EpubFileParser().parse(cachedFileFor(epubFile))
        assertNotNull(parsed)
        assertEquals("Multi Author Book", parsed!!.book.title)
        assertEquals(listOf("Alice Smith", "Bob Jones"), parsed.book.authors)
        // Must have selected 100%_cover.png (12x16) over aaa_banner.png (4x4) without crashing on '%'
        assertNotNull(parsed.coverImage)
        assertEquals(12, parsed.coverImage!!.width)
        assertEquals(16, parsed.coverImage!!.height)
    }

    @Test
    fun epubTextParser_handlesMultiFolderSameBasename_percentEncodedHref_andParentlessTocNav() = runBlocking {
        val containerXml = """
            <?xml version="1.0"?>
            <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
              <rootfiles>
                <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
              </rootfiles>
            </container>
        """.trimIndent()

        val opfXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
              <manifest>
                <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                <item id="c1" href="ch01/index.xhtml" media-type="application/xhtml+xml"/>
                <item id="c2" href="ch02/index.xhtml" media-type="application/xhtml+xml"/>
                <item id="c3" href="ch%2003/part%20one.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine toc="ncx">
                <itemref idref="c1"/>
                <itemref idref="c2"/>
                <itemref idref="c3"/>
              </spine>
            </package>
        """.trimIndent()

        val ncxXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/">
              <navMap>
                <navPoint id="part1">
                  <navLabel><text>Part One</text></navLabel>
                  <navPoint id="np1">
                    <navLabel><text>First Chapter</text></navLabel>
                    <content src="ch01/index.xhtml"/>
                  </navPoint>
                  <navPoint id="np2">
                    <navLabel><text>Second Chapter</text></navLabel>
                    <content src="ch02/index.xhtml"/>
                  </navPoint>
                  <navPoint id="np3">
                    <navLabel><text>Third Chapter</text></navLabel>
                    <content src="ch%2003/part%20one.xhtml"/>
                  </navPoint>
                </navPoint>
              </navMap>
            </ncx>
        """.trimIndent()

        val epubFile = createZip(
            "multifolder",
            mapOf(
                "META-INF/container.xml" to containerXml.toByteArray(),
                "OEBPS/content.opf" to opfXml.toByteArray(),
                "OEBPS/toc.ncx" to ncxXml.toByteArray(),
                "OEBPS/ch01/index.xhtml" to "<html><body><p>Alpha body text.</p></body></html>".toByteArray(),
                "OEBPS/ch02/index.xhtml" to "<html><body><p>Beta body text.</p></body></html>".toByteArray(),
                "OEBPS/ch 03/part one.xhtml" to "<html><body><p>Gamma body text.</p></body></html>".toByteArray()
            )
        )

        val result = EpubTextParser(documentParser).parse(cachedFileFor(epubFile))
        val chapters = result.filterIsInstance<ReaderText.Chapter>().map { it.title }
        val texts = result.filterIsInstance<ReaderText.Text>().map { it.line.text }

        assertEquals(listOf("First Chapter", "Second Chapter", "Third Chapter"), chapters)
        assertTrue(texts.any { it.contains("Alpha body text.") })
        assertTrue(texts.any { it.contains("Beta body text.") })
        assertTrue(texts.any { it.contains("Gamma body text.") })
    }

    @Test
    fun documentParser_preservesFb2SectionTitlesAndNotesBody() = runBlocking {
        val fb2Xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <FictionBook>
              <body>
                <section>
                  <title><p>Chapter One</p></title>
                  <p>Main story paragraph.</p>
                </section>
                <section>
                  <title><p>Chapter Two</p></title>
                  <p>Second section paragraph.</p>
                </section>
              </body>
              <body name="notes">
                <section>
                  <title><p>Notes</p></title>
                  <p>Footnote explanation here.</p>
                </section>
              </body>
            </FictionBook>
        """.trimIndent()

        val doc = Jsoup.parse(fb2Xml, "", JsoupParser.xmlParser())
        val parsed = documentParser.parseDocument(doc)

        val chapters = parsed.filterIsInstance<ReaderText.Chapter>().map { it.title }
        val texts = parsed.filterIsInstance<ReaderText.Text>().map { it.line.text }

        assertEquals(listOf("Chapter One"), chapters)
        assertTrue(texts.any { it.contains("Chapter Two") })
        assertTrue(texts.any { it.contains("Footnote explanation here.") })
    }

    @Test
    fun fb2FileParser_survivesMalformedBase64CoverAndExtractsMultipleAuthors() = runBlocking {
        val fb2Xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <FictionBook xmlns:l="http://www.w3.org/1999/xlink">
              <description>
                <title-info>
                  <book-title>Broken Cover Book</book-title>
                  <author><first-name>Jane</first-name><last-name>Doe</last-name></author>
                  <author><first-name>John</first-name><last-name>Roe</last-name></author>
                  <coverpage><image l:href="#cover.jpg"/></coverpage>
                </title-info>
              </description>
              <binary id="cover.jpg">!!!NOT_VALID_BASE64!!!</binary>
            </FictionBook>
        """.trimIndent()

        val file = File.createTempFile("broken_cover", ".fb2", context.cacheDir).apply {
            deleteOnExit()
            writeText(fb2Xml)
        }

        val parsed = Fb2FileParser().parse(cachedFileFor(file))
        assertNotNull(parsed)
        assertEquals("Broken Cover Book", parsed!!.book.title)
        assertEquals(listOf("Jane Doe", "John Roe"), parsed.book.authors)
    }

    @Test
    fun fodtAndTxtParsers_handleHeadinglessAndSingleLineFiles() = runBlocking {
        val fodtXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <office:document xmlns:office="urn:oasis:names:tc:opendocument:xmlns:office:1.0"
                             xmlns:text="urn:oasis:names:tc:opendocument:xmlns:text:1.0">
              <office:body>
                <office:text>
                  <text:p>Only a paragraph with no heading.</text:p>
                </office:text>
              </office:body>
            </office:document>
        """.trimIndent()

        val fodtFile = File.createTempFile("plain_doc", ".fodt", context.cacheDir).apply {
            deleteOnExit()
            writeText(fodtXml)
        }
        val fodtParsed = FodtTextParser().parse(cachedFileFor(fodtFile))
        assertEquals(1, fodtParsed.filterIsInstance<ReaderText.Chapter>().size)
        assertEquals(1, fodtParsed.filterIsInstance<ReaderText.Text>().size)

        val txtFile = File.createTempFile("single_line", ".txt", context.cacheDir).apply {
            deleteOnExit()
            writeText("Just a single line book.")
        }
        val txtParsed = TxtTextParser(markdownParser).parse(cachedFileFor(txtFile))
        assertEquals(1, txtParsed.filterIsInstance<ReaderText.Chapter>().size)
        assertEquals("Just a single line book.", txtParsed.filterIsInstance<ReaderText.Text>().first().line.text)
    }

    @Test
    fun markdownParser_preservesInlineCode_codeBlocks_andLineBreaks() {
        val inline = markdownParser.parse("Call `foo()` now")
        assertTrue(inline.text.contains("foo()"))

        val fenced = markdownParser.parse("```\nval x = 1\n```")
        assertTrue(fenced.text.contains("val x = 1"))

        val softBreak = markdownParser.parse("line one\nline two")
        assertEquals("line one line two", softBreak.text)

        val htmlBr = markdownParser.parse("first<br/>second")
        assertEquals("first\nsecond", htmlBr.text)
    }

    @Test
    fun opfParserAndWriter_handleSpecialCoverIdAndXmlEscaping() {
        val opfXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:title>Test &amp; Title</dc:title>
                <meta name="cover" content="img:cover[1]"/>
              </metadata>
              <manifest>
                <item id="img:cover[1]" href="my_cover.jpg" media-type="image/jpeg"/>
              </manifest>
            </package>
        """.trimIndent()

        val parser = OpfParser(context)
        val meta = parser.parseFromString(opfXml)
        assertNotNull(meta)
        assertEquals("my_cover.jpg", meta!!.coverPath)

        val writer = OpfWriter(context)
        val xml = writer.generateOpfContent(
            Book(
                title = "A & B",
                description = null,
                filePath = "/tmp/a.epub",
                coverImage = null,
                scrollIndex = 0,
                scrollOffset = 0,
                progress = 0f,
                lastOpened = null,
                uuid = "id<1>&2",
                isbn = "978&123"
            )
        )
        assertTrue(xml.contains("urn:uuid:id&lt;1&gt;&amp;2"))
        assertTrue(xml.contains("urn:isbn:978&amp;123"))
    }

    @Test
    fun speedReaderWordExtractor_preservesMeaningfulSymbols() {
        val input = listOf(
            ReaderText.Text(markdownParser.parse("Cost is $100 or 50% of 1/2 plus A&B = C+D."))
        )
        val words = SpeedReaderWordExtractor.extract(input).map { it.text }
        assertTrue(words.contains("$100"))
        assertTrue(words.contains("50%"))
        assertTrue(words.contains("1/2"))
        assertTrue(words.contains("A&B"))
        assertTrue(words.contains("="))
        assertTrue(words.contains("C+D."))
    }

    @Test(expected = CancellationException::class)
    fun baseParsers_rethrowCancellationException() = runBlocking {
        val parser = object : BaseFileParser() {
            override suspend fun parse(cachedFile: CachedFile) = safeParse<us.blindmint.codex.domain.library.book.BookWithCover> {
                throw CancellationException("cancelled")
            }
        }
        val dummy = File.createTempFile("cancel", ".txt", context.cacheDir).apply { deleteOnExit() }
        parser.parse(cachedFileFor(dummy))
        Unit
    }
}
