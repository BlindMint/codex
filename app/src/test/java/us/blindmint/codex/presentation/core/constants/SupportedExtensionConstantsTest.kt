package us.blindmint.codex.presentation.core.constants

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import us.blindmint.codex.data.parser.FormatDetector

class SupportedExtensionConstantsTest {

    @Test
    fun `provideExtensions contains only parseable formats and includes fodt`() {
        val extensions = provideExtensions()
        assertFalse(".opf must not be treated as a book file", ".opf" in extensions)
        assertFalse(".xml must not be treated as a book file", ".xml" in extensions)
        assertTrue(".fodt must be included", ".fodt" in extensions)

        extensions.forEach { ext ->
            val detected = FormatDetector.detect("sample$ext")
            assertNotEquals("Extension $ext must be supported by FormatDetector", FormatDetector.Format.UNKNOWN, detected)
        }
    }
}
