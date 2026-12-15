package us.blindmint.codex.presentation.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComicReaderNavigationTest {

    @Test
    fun `LTR tap zones move backward on left tap and forward on right tap`() {
        assertEquals(0, resolveComicTapTargetPage(currentPage = 1, totalPages = 176, isRtl = false, isLeftTap = true))
        assertEquals(2, resolveComicTapTargetPage(currentPage = 1, totalPages = 176, isRtl = false, isLeftTap = false))
        assertNull(resolveComicTapTargetPage(currentPage = 0, totalPages = 176, isRtl = false, isLeftTap = true))
        assertNull(resolveComicTapTargetPage(currentPage = 175, totalPages = 176, isRtl = false, isLeftTap = false))
    }

    @Test
    fun `RTL tap zones move forward on left tap and backward on right tap`() {
        assertEquals(2, resolveComicTapTargetPage(currentPage = 1, totalPages = 176, isRtl = true, isLeftTap = true))
        assertEquals(0, resolveComicTapTargetPage(currentPage = 1, totalPages = 176, isRtl = true, isLeftTap = false))
        assertNull(resolveComicTapTargetPage(currentPage = 175, totalPages = 176, isRtl = true, isLeftTap = true))
        assertNull(resolveComicTapTargetPage(currentPage = 0, totalPages = 176, isRtl = true, isLeftTap = false))
    }

    @Test
    fun `horizontal tap inversion swaps left and right tap actions in both LTR and RTL`() {
        assertEquals(2, resolveComicTapTargetPage(currentPage = 1, totalPages = 176, isRtl = false, isLeftTap = true, invertHorizontal = true))
        assertEquals(0, resolveComicTapTargetPage(currentPage = 1, totalPages = 176, isRtl = false, isLeftTap = false, invertHorizontal = true))
        assertEquals(0, resolveComicTapTargetPage(currentPage = 1, totalPages = 176, isRtl = true, isLeftTap = true, invertHorizontal = true))
        assertEquals(2, resolveComicTapTargetPage(currentPage = 1, totalPages = 176, isRtl = true, isLeftTap = false, invertHorizontal = true))
    }
}
