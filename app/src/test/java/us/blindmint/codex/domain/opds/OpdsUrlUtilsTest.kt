package us.blindmint.codex.domain.opds

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpdsUrlUtilsTest {

    @Test
    fun shouldSendCredentials_allowsOnlyExactSameOriginAndBlocksDowngrades() {
        val origin = "https://books.example.com/opds"

        assertTrue(OpdsUrlUtils.shouldSendCredentials("https://books.example.com/download/1.epub", origin))
        assertTrue(OpdsUrlUtils.shouldSendCredentials("https://BOOKS.EXAMPLE.COM:443/covers/1.jpg", origin))

        // Third-party domain blocked
        assertFalse(OpdsUrlUtils.shouldSendCredentials("https://cdn.other.com/download/1.epub", origin))
        assertFalse(OpdsUrlUtils.shouldSendCredentials("http://placeholder.com/search", origin))

        // HTTPS -> HTTP downgrade blocked
        assertFalse(OpdsUrlUtils.shouldSendCredentials("http://books.example.com/download/1.epub", origin))

        // Different port blocked
        assertFalse(OpdsUrlUtils.shouldSendCredentials("https://books.example.com:8443/download/1.epub", origin))
    }

    @Test
    fun resolveUrl_resolvesRelativeAndRootRelativeUrlsWithoutCorruptingDots() {
        assertEquals(
            "https://books.example.com/opds/book.v1.epub",
            OpdsUrlUtils.resolveUrl("https://books.example.com/opds/feed.xml", "book.v1.epub")
        )
        assertEquals(
            "https://books.example.com/covers/img.jpg",
            OpdsUrlUtils.resolveUrl("https://books.example.com/opds/v1/feed", "/covers/img.jpg")
        )
        assertEquals(
            "https://cdn.example.org/file.pdf",
            OpdsUrlUtils.resolveUrl("https://books.example.com/opds", "https://cdn.example.org/file.pdf")
        )
    }

    @Test
    fun buildSearchUrl_supportsOpenSearchAndOpdsV2TemplatesWithUrlEncoding() {
        val base = "https://books.example.com/opds/v2"

        assertEquals(
            "https://books.example.com/opds/search?q=dune+messiah",
            OpdsUrlUtils.buildSearchUrl(base, "/opds/search?q={searchTerms}", "dune messiah")
        )
        assertEquals(
            "https://books.example.com/opds/publications?query=sci%26fi",
            OpdsUrlUtils.buildSearchUrl(base, "/opds/publications{?query}", "sci&fi")
        )
        assertEquals(
            "https://books.example.com/opds/publications?lang=en&query=test",
            OpdsUrlUtils.buildSearchUrl(base, "/opds/publications?lang=en{&query}", "test")
        )
    }
}
