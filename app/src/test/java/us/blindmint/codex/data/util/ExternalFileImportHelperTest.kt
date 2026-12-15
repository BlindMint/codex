package us.blindmint.codex.data.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import us.blindmint.codex.domain.util.ContentHasher
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ExternalFileImportHelperTest {

    @Test
    fun `sanitizeFileName strips directory traversal and invalid characters`() {
        assertEquals("01 Statement.pdf", ExternalFileImportHelper.sanitizeFileName("2026/01 Statement.pdf"))
        assertEquals("invoice.pdf", ExternalFileImportHelper.sanitizeFileName("../../secret\\invoice.pdf"))
        assertEquals("report_2026.pdf", ExternalFileImportHelper.sanitizeFileName("report:2026.pdf"))
        assertEquals("fallback", ExternalFileImportHelper.sanitizeFileName("...", fallbackBase = "fallback"))
        assertEquals("fallback", ExternalFileImportHelper.sanitizeFileName(null, fallbackBase = "fallback"))
    }

    @Test
    fun `ensureSupportedExtension infers PDF from MIME type or magic bytes when extension missing`() {
        val pdfHeader = "%PDF-1.7\n%binary".toByteArray()
        assertEquals(
            "attachment.pdf",
            ExternalFileImportHelper.ensureSupportedExtension("attachment", "application/pdf", ByteArray(0))
        )
        assertEquals(
            "12345.pdf",
            ExternalFileImportHelper.ensureSupportedExtension("12345", "application/octet-stream", pdfHeader)
        )
        assertEquals(
            "statement.pdf",
            ExternalFileImportHelper.ensureSupportedExtension("statement.pdf", "application/octet-stream", ByteArray(0))
        )
    }

    @Test
    fun `ensureSupportedExtension distinguishes EPUB from CBZ in ZIP archives`() {
        val epubFile = File.createTempFile("test_epub_", ".tmp").apply { deleteOnExit() }
        ZipOutputStream(epubFile.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("mimetype"))
            zip.write("application/epub+zip".toByteArray())
            zip.closeEntry()
        }
        val epubHeader = epubFile.readBytes().take(128).toByteArray()
        assertEquals(
            "book.epub",
            ExternalFileImportHelper.ensureSupportedExtension("book", "application/octet-stream", epubHeader, epubFile)
        )

        val cbzFile = File.createTempFile("test_cbz_", ".tmp").apply { deleteOnExit() }
        ZipOutputStream(cbzFile.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("001.jpg"))
            zip.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
            zip.closeEntry()
        }
        val cbzHeader = cbzFile.readBytes().take(128).toByteArray()
        assertEquals(
            "chapter.cbz",
            ExternalFileImportHelper.ensureSupportedExtension("chapter", "application/octet-stream", cbzHeader, cbzFile)
        )
    }

    @Test
    fun `sniffExtensionFromBytes detects RAR, 7z, FB2, FODT, and HTML`() {
        assertEquals("cbr", ExternalFileImportHelper.sniffExtensionFromBytes(byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07, 0x00)))
        assertEquals("cb7", ExternalFileImportHelper.sniffExtensionFromBytes(byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C)))
        assertEquals("fb2", ExternalFileImportHelper.sniffExtensionFromBytes("<?xml version=\"1.0\"?><FictionBook>".toByteArray()))
        assertEquals("fodt", ExternalFileImportHelper.sniffExtensionFromBytes("<office:document xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\">".toByteArray()))
        assertEquals("html", ExternalFileImportHelper.sniffExtensionFromBytes("<!DOCTYPE html><html></html>".toByteArray()))
        assertNull(ExternalFileImportHelper.sniffExtensionFromBytes(byteArrayOf(0x00, 0x01, 0x02)))
    }

    @Test
    fun `copyAndComputePartialHash matches computeHashFromStream on first 64KB and copies all bytes`() {
        val payload = ByteArray(100_000) { (it % 251).toByte() }
        val output = ByteArrayOutputStream()
        val result = ContentHasher.copyAndComputePartialHash(ByteArrayInputStream(payload), output)

        assertEquals(payload.size.toLong(), result.totalBytes)
        assertEquals(payload.toList(), output.toByteArray().toList())
        assertEquals(1024, result.headerBytes.size)
        val expectedHash = ContentHasher.computeHashFromStream(ByteArrayInputStream(payload.copyOf(65536)))
        assertEquals(expectedHash, result.partialHash)
    }
}
