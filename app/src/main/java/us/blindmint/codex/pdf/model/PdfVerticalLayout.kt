/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.pdf.model

import kotlin.math.abs
import kotlin.math.max

data class PdfVerticalPageMetric(
    val pageIndex: Int,
    val widthPx: Float,
    val heightPx: Float,
    val unzoomedTopPx: Float
)

data class PdfVerticalPageFrame(
    val pageIndex: Int,
    val topPx: Float,
    val bottomPx: Float,
    val widthPx: Float,
    val heightPx: Float,
    val zoomedWidthPx: Float,
    val zoomedHeightPx: Float
)

/**
 * Computes vertical-scroll PDF page geometry at any zoom factor while keeping
 * the visual inter-page gap constant at [pageSpacingPx] screen pixels.
 */
class PdfVerticalLayout(
    val pages: List<PdfVerticalPageMetric>,
    val pageSpacingPx: Float
) {
    val maxPageWidthPx: Float = pages.maxOfOrNull { it.widthPx } ?: 0f

    private val totalUnzoomedPageHeightPx: Float =
        pages.lastOrNull()?.let { it.unzoomedTopPx + it.heightPx } ?: 0f

    fun isEmpty(): Boolean = pages.isEmpty()

    fun pageTopPx(positionIndex: Int, zoom: Float): Float {
        val page = pages[positionIndex]
        return page.unzoomedTopPx * zoom + positionIndex * pageSpacingPx
    }

    fun pageBottomPx(positionIndex: Int, zoom: Float): Float {
        val page = pages[positionIndex]
        return (page.unzoomedTopPx + page.heightPx) * zoom + positionIndex * pageSpacingPx
    }

    fun pageFrameByPageIndex(pageIndex: Int, zoom: Float): PdfVerticalPageFrame? {
        val positionIndex = pages.indexOfFirst { it.pageIndex == pageIndex }
        return if (positionIndex >= 0) frameAt(positionIndex, zoom) else null
    }

    fun totalContentHeightPx(zoom: Float): Float {
        if (pages.isEmpty()) return 0f
        return totalUnzoomedPageHeightPx * zoom + (pages.size - 1) * pageSpacingPx
    }

    fun maxScrollPx(zoom: Float, viewportHeightPx: Float): Float {
        return max(0f, totalContentHeightPx(zoom) - viewportHeightPx)
    }

    fun clampScrollPx(scrollPx: Float, zoom: Float, viewportHeightPx: Float): Float {
        return scrollPx.coerceIn(0f, maxScrollPx(zoom, viewportHeightPx))
    }

    fun visibleFrames(
        scrollPx: Float,
        zoom: Float,
        viewportHeightPx: Float,
        preloadMarginPx: Float = 0f
    ): List<PdfVerticalPageFrame> {
        if (pages.isEmpty()) return emptyList()
        val minY = scrollPx - preloadMarginPx
        val maxY = scrollPx + viewportHeightPx + preloadMarginPx
        val result = mutableListOf<PdfVerticalPageFrame>()
        for (i in pages.indices) {
            val top = pageTopPx(i, zoom)
            val bottom = pageBottomPx(i, zoom)
            if (bottom >= minY && top <= maxY) {
                result += frameAt(i, zoom, top, bottom)
            }
        }
        return result
    }

    fun centerPageIndex(scrollPx: Float, zoom: Float, viewportHeightPx: Float): Int? {
        if (pages.isEmpty()) return null
        val centerY = scrollPx + viewportHeightPx / 2f
        var bestPageIndex: Int? = null
        var bestDistance = Float.MAX_VALUE
        for (i in pages.indices) {
            val top = pageTopPx(i, zoom)
            val bottom = pageBottomPx(i, zoom)
            val pageCenter = (top + bottom) / 2f
            val distance = abs(pageCenter - centerY)
            if (distance < bestDistance) {
                bestDistance = distance
                bestPageIndex = pages[i].pageIndex
            }
        }
        return bestPageIndex
    }

    /**
     * Adjusts [currentScrollPx] when changing zoom from [oldZoom] to [newZoom] around
     * screen Y coordinate [focusY], while also applying vertical finger drag [panY].
     * Keeps inter-page gaps constant at [pageSpacingPx] without jumping across pages.
     */
    fun adjustScrollForZoom(
        currentScrollPx: Float,
        oldZoom: Float,
        newZoom: Float,
        focusY: Float,
        panY: Float,
        viewportHeightPx: Float
    ): Float {
        if (pages.isEmpty()) return 0f
        val safeOldZoom = oldZoom.coerceAtLeast(0.01f)
        val safeNewZoom = newZoom.coerceAtLeast(0.01f)
        val docY = currentScrollPx + focusY

        val newDocY = when {
            docY <= 0f -> docY
            docY >= totalContentHeightPx(safeOldZoom) -> {
                totalContentHeightPx(safeNewZoom) + (docY - totalContentHeightPx(safeOldZoom))
            }
            else -> mapDocumentY(docY, safeOldZoom, safeNewZoom)
        }

        return clampScrollPx(newDocY - focusY - panY, safeNewZoom, viewportHeightPx)
    }

    private fun mapDocumentY(docY: Float, oldZoom: Float, newZoom: Float): Float {
        for (i in pages.indices) {
            val oldTop = pageTopPx(i, oldZoom)
            val oldBottom = pageBottomPx(i, oldZoom)
            if (docY <= oldBottom) {
                val localUnzoomedY = (docY - oldTop) / oldZoom
                return pageTopPx(i, newZoom) + localUnzoomedY * newZoom
            }
            if (i < pages.lastIndex) {
                val nextOldTop = pageTopPx(i + 1, oldZoom)
                if (docY < nextOldTop) {
                    val gapOffset = docY - oldBottom
                    return pageBottomPx(i, newZoom) + gapOffset
                }
            }
        }
        return totalContentHeightPx(newZoom)
    }

    private fun frameAt(
        positionIndex: Int,
        zoom: Float,
        topPx: Float = pageTopPx(positionIndex, zoom),
        bottomPx: Float = pageBottomPx(positionIndex, zoom)
    ): PdfVerticalPageFrame {
        val page = pages[positionIndex]
        return PdfVerticalPageFrame(
            pageIndex = page.pageIndex,
            topPx = topPx,
            bottomPx = bottomPx,
            widthPx = page.widthPx,
            heightPx = page.heightPx,
            zoomedWidthPx = page.widthPx * zoom,
            zoomedHeightPx = page.heightPx * zoom
        )
    }

    companion object {
        val EMPTY = PdfVerticalLayout(emptyList(), 0f)

        fun fromPageLayouts(
            totalPages: Int,
            pageLayouts: Map<Int, PdfPageLayout>,
            pageSpacingPx: Float
        ): PdfVerticalLayout {
            var unzoomedTop = 0f
            val metrics = ArrayList<PdfVerticalPageMetric>(pageLayouts.size)
            for (pageIndex in 0 until totalPages) {
                val layout = pageLayouts[pageIndex] ?: continue
                metrics += PdfVerticalPageMetric(
                    pageIndex = pageIndex,
                    widthPx = layout.displayWidthPx,
                    heightPx = layout.displayHeightPx,
                    unzoomedTopPx = unzoomedTop
                )
                unzoomedTop += layout.displayHeightPx
            }
            return PdfVerticalLayout(metrics, pageSpacingPx)
        }
    }
}
