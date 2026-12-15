package us.blindmint.codex.data.parser

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import us.blindmint.codex.data.parser.comic.ArchiveReader
import us.blindmint.codex.data.parser.pdf.PdfSearchHelper
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.file.CachedFileCompat
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
class ArchiveAndPdfParserUtilsTest {

    @Test
    fun naturalOrderComparator_handlesVeryLongNumbersWithoutOverflow() {
        val names = listOf(
            "page_99999999999999999999999999.jpg",
            "page_100000000000000000000000000.jpg",
            "page_2.jpg",
            "page_10.jpg"
        )
        val sorted = names.sortedWith { a, b -> NaturalOrderComparator.compare(a, b) }
        assertEquals(
            listOf(
                "page_2.jpg",
                "page_10.jpg",
                "page_99999999999999999999999999.jpg",
                "page_100000000000000000000000000.jpg"
            ),
            sorted
        )
    }

    @Test
    fun formatDetector_rejectsExtensionlessFilesNamedAfterExtensions() {
        assertEquals(FormatDetector.Format.UNKNOWN, FormatDetector.detect("pdf"))
        assertEquals(FormatDetector.Format.UNKNOWN, FormatDetector.detect("epub"))
        assertEquals(FormatDetector.Format.UNKNOWN, FormatDetector.detect("cbz"))
        assertEquals(FormatDetector.Format.PDF, FormatDetector.detect("report.pdf"))
        assertEquals(FormatDetector.Format.COMIC, FormatDetector.detect("manga.CBZ"))
    }

    @Test
    fun pdfSearchHelper_handlesUnicodeCaseExpansionWithoutOutOfBounds() {
        val helper = PdfSearchHelper()
        // 'İ' (U+0130) expands to 2 UTF-16 code units on .lowercase(), previously shifting indices past text.length
        val pages = listOf(
            PdfSearchHelper.PageText(pageNumber = 1, text = "\u0130\u0130\u0130\u0130\u0130 hello world")
        )
        val results = helper.searchInPages(pages, "WORLD")
        assertEquals(1, results.size)
        assertEquals("world", results[0].matchedText)
        assertEquals(12, results[0].textIndex)
    }

    @Test
    fun archiveReader_usesLocalZipHandleWithNaturalOrder() {
        val tempCbz = File.createTempFile("comic_test", ".cbz")
        try {
            ZipOutputStream(FileOutputStream(tempCbz)).use { zos ->
                listOf("page10.jpg", "page2.jpg", "page1.jpg", "ComicInfo.xml").forEach { name ->
                    zos.putNextEntry(ZipEntry(name))
                    zos.write("content-$name".toByteArray())
                    zos.closeEntry()
                }
            }
            val cachedFile = CachedFile(
                context = RuntimeEnvironment.getApplication(),
                uri = Uri.fromFile(tempCbz),
                builder = CachedFileCompat.build(
                    name = tempCbz.name,
                    path = tempCbz.absolutePath,
                    isDirectory = false
                )
            )
            ArchiveReader().openArchive(cachedFile).use { handle ->
                assertEquals(listOf("page1.jpg", "page2.jpg", "page10.jpg"), handle.entries.map { it.getPath() })
                val bytes = handle.getInputStream("page2.jpg")?.use { it.readBytes() }
                assertNotNull(bytes)
                assertEquals("content-page2.jpg", String(bytes!!))
            }
        } finally {
            tempCbz.delete()
        }
    }
}
