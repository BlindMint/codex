package us.blindmint.codex.ui.browse.opds

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import us.blindmint.codex.domain.opds.OpdsEntry
import us.blindmint.codex.domain.opds.OpdsLink
import us.blindmint.codex.domain.util.ContentHasher
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class OpdsCatalogClassificationTest {

    @Test
    fun openAccessAcquisitionEntry_isClassifiedAsBookNotCategory() {
        val openAccessBook = OpdsEntry(
            id = "urn:uuid:1234",
            title = "Pride and Prejudice",
            author = "Jane Austen",
            summary = null,
            published = null,
            language = "en",
            publisher = null,
            rights = null,
            links = listOf(
                OpdsLink(
                    href = "/ebooks/1342.epub",
                    rel = "http://opds-spec.org/acquisition/open-access",
                    type = "application/epub+zip"
                ),
                OpdsLink(
                    href = "/covers/1342.jpg",
                    rel = "http://opds-spec.org/image/thumbnail",
                    type = "image/jpeg"
                )
            )
        )

        assertTrue(isBookEntry(openAccessBook))
        assertFalse(
            isCategoryEntry(
                entry = openAccessBook,
                baseUrl = "https://books.example.com/opds",
                currentFeedUrl = "https://books.example.com/opds"
            )
        )
    }

    @Test
    fun subsectionEntry_isClassifiedAsCategoryNotBook() {
        val category = OpdsEntry(
            id = "cat:scifi",
            title = "Science Fiction",
            author = null,
            summary = null,
            published = null,
            language = null,
            publisher = null,
            rights = null,
            links = listOf(
                OpdsLink(
                    href = "/opds/scifi",
                    rel = "subsection",
                    type = "application/atom+xml;profile=opds-catalog"
                )
            )
        )

        assertFalse(isBookEntry(category))
        assertTrue(
            isCategoryEntry(
                entry = category,
                baseUrl = "https://books.example.com/opds",
                currentFeedUrl = "https://books.example.com/opds"
            )
        )
    }

    @Test
    fun contentHasher_filePartialHashMatchesStreamCopyPartialHash() = runBlocking {
        val data = ByteArray(100_000) { (it * 31).toByte() }
        val tempFile = File.createTempFile("opds_hash_test", ".epub")
        try {
            tempFile.writeBytes(data)
            val fileHash = ContentHasher.computePartialHash(tempFile)
            val streamResult = ContentHasher.copyAndComputePartialHash(
                ByteArrayInputStream(data),
                ByteArrayOutputStream()
            )
            assertEquals(streamResult.partialHash, fileHash)
        } finally {
            tempFile.delete()
        }
    }
}
