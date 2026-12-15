package us.blindmint.codex.presentation.reader

import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Test
import us.blindmint.codex.domain.reader.ReaderProgressCount
import us.blindmint.codex.domain.reader.ReaderText
import us.blindmint.codex.domain.reader.SearchResult
import us.blindmint.codex.domain.reader.TextSelectionContext

class ReaderSearchAndSelectionTest {

    @Test
    fun singleItemBook_doesNotCrashWithNaNInPercentageMode() {
        val text = listOf(ReaderText.Text(AnnotatedString("Only paragraph in book")))
        val result = SearchResult(
            textIndex = 0,
            fullText = "Only paragraph in book",
            matchedText = "Only",
            beforeContext = "",
            afterContext = " paragraph"
        )

        val label = calculateProgressForSearchResult(
            result = result,
            text = text,
            totalChars = 22,
            cumulativeChars = listOf(0, 22),
            progressCount = ReaderProgressCount.PERCENTAGE
        )

        assertEquals("0%", label)
    }

    @Test
    fun pageMode_usesPrecomputedCumulativeChars() {
        val text = listOf(
            ReaderText.Text(AnnotatedString("a".repeat(2500))),
            ReaderText.Text(AnnotatedString("b".repeat(2500)))
        )
        val cumulativeChars = listOf(0, 2500, 5000)
        val result = SearchResult(
            textIndex = 1,
            fullText = "b",
            matchedText = "b",
            beforeContext = "",
            afterContext = ""
        )

        val label = calculateProgressForSearchResult(
            result = result,
            text = text,
            totalChars = 5000,
            cumulativeChars = cumulativeChars,
            progressCount = ReaderProgressCount.PAGE
        )

        assertEquals("3 / 3", label)
    }

    @Test
    fun textSelectionContext_extractsVisibleParagraphContextAndExpands() {
        val paragraph = "The quick brown fox jumps over the lazy dog."
        val context = TextSelectionContext.fromSelection("brown fox", paragraph)

        assertEquals("brown fox", context.selectedText)
        assertEquals(listOf("The", "quick"), context.leadingContext)
        assertEquals(listOf("jumps", "over", "the"), context.trailingContext)

        val expandedLeading = context.expandSelection(expandLeading = true)
        assertEquals("quick brown fox", expandedLeading.selectedText)
        assertEquals(listOf("The"), expandedLeading.leadingContext)

        val expandedTrailing = expandedLeading.expandSelection(expandLeading = false)
        assertEquals("quick brown fox jumps", expandedTrailing.selectedText)
    }
}
