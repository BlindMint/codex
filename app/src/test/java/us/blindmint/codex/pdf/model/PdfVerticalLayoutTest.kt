package us.blindmint.codex.pdf.model

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfVerticalLayoutTest {

    private fun sampleLayout(pageCount: Int = 5, widthPx: Float = 1000f, heightPx: Float = 1400f): PdfVerticalLayout {
        val layouts = (0 until pageCount).associateWith { index ->
            PdfPageLayout(
                pageIndex = index,
                displayWidthPx = widthPx,
                displayHeightPx = heightPx
            )
        }
        return PdfVerticalLayout.fromPageLayouts(
            totalPages = pageCount,
            pageLayouts = layouts,
            pageSpacingPx = 12f
        )
    }

    @Test
    fun `gap between adjacent pages stays constant across all zoom levels`() {
        val layout = sampleLayout(pageCount = 10, widthPx = 1000f, heightPx = 1400f)

        for (zoom in listOf(1f, 1.5f, 2f, 3.25f, 5f)) {
            for (i in 0 until 9) {
                val gap = layout.pageTopPx(i + 1, zoom) - layout.pageBottomPx(i, zoom)
                assertEquals("Gap after page $i at zoom $zoom", 12f, gap, 0.01f)
            }
            val expectedTotal = 10 * 1400f * zoom + 9 * 12f
            assertEquals(expectedTotal, layout.totalContentHeightPx(zoom), 0.01f)
        }
    }

    @Test
    fun `adjustScrollForZoom keeps focal page point anchored without jumping`() {
        val layout = sampleLayout(pageCount = 20, widthPx = 1000f, heightPx = 1400f)
        val viewportHeight = 1600f
        val focusY = 700f

        // Start scrolled near page 10 at 1x zoom.
        val initialScroll = layout.pageTopPx(10, 1f) - 200f
        val docYBefore = initialScroll + focusY
        val page10TopBefore = layout.pageTopPx(10, 1f)
        val localFractionBefore = (docYBefore - page10TopBefore) / (1400f * 1f)

        // Zoom in to 3.5x around focusY with zero finger pan.
        val zoomedScroll = layout.adjustScrollForZoom(
            currentScrollPx = initialScroll,
            oldZoom = 1f,
            newZoom = 3.5f,
            focusY = focusY,
            panY = 0f,
            viewportHeightPx = viewportHeight
        )

        val docYAfter = zoomedScroll + focusY
        val page10TopAfter = layout.pageTopPx(10, 3.5f)
        val localFractionAfter = (docYAfter - page10TopAfter) / (1400f * 3.5f)

        assertEquals(localFractionBefore, localFractionAfter, 0.001f)
        // Gap between page 10 and page 11 is still 12px at 3.5x.
        assertEquals(12f, layout.pageTopPx(11, 3.5f) - layout.pageBottomPx(10, 3.5f), 0.01f)
    }

    @Test
    fun `adjustScrollForZoom keeps gap point anchored when pinching on a gap`() {
        val layout = sampleLayout(pageCount = 10, widthPx = 1000f, heightPx = 1400f)
        val viewportHeight = 1600f
        val focusY = 800f

        // Place focusY 5px inside the gap between page 4 and page 5 at 1x.
        val gapPointBefore = layout.pageBottomPx(4, 1f) + 5f
        val initialScroll = gapPointBefore - focusY

        val zoomedScroll = layout.adjustScrollForZoom(
            currentScrollPx = initialScroll,
            oldZoom = 1f,
            newZoom = 4f,
            focusY = focusY,
            panY = 0f,
            viewportHeightPx = viewportHeight
        )

        val gapPointAfter = zoomedScroll + focusY
        assertEquals(layout.pageBottomPx(4, 4f) + 5f, gapPointAfter, 0.01f)
    }

    @Test
    fun `visibleFrames and centerPageIndex track zoomed pages accurately`() {
        val layout = sampleLayout(pageCount = 10, widthPx = 1000f, heightPx = 1000f)
        val zoom = 2.5f
        val viewportHeight = 1200f
        val scrollOnPage3 = layout.pageTopPx(3, zoom) + 100f

        val visible = layout.visibleFrames(scrollOnPage3, zoom, viewportHeight)
        assertEquals(listOf(3), visible.map { it.pageIndex })
        assertEquals(2500f, visible.first().zoomedWidthPx, 0.01f)
        assertEquals(2500f, visible.first().zoomedHeightPx, 0.01f)
        assertEquals(3, layout.centerPageIndex(scrollOnPage3, zoom, viewportHeight))
    }
}
