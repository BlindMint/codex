/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.pdf.render

import android.graphics.Bitmap
import android.util.Log
import androidx.collection.LruCache
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.blindmint.codex.pdf.engine.PdfDocumentSession
import us.blindmint.codex.pdf.model.PdfRenderRequest
import us.blindmint.codex.pdf.model.PdfRenderResult
import us.blindmint.codex.pdf.model.PdfTileBitmap
import us.blindmint.codex.pdf.model.PdfTileRect
import us.blindmint.codex.pdf.model.PdfTileRequest
import us.blindmint.codex.pdf.model.PdfViewport
import kotlin.concurrent.Volatile

private const val DEFAULT_TILE_CACHE_MAX_KB = 32 * 1024 // 32 MiB

private data class PdfTileCacheKey(
    val pageIndex: Int,
    val viewport: PdfViewport,
    val zoomScale: Float,
    val tileRect: PdfTileRect,
    val invertColors: Boolean
)

private fun PdfTileRequest.toCacheKey(): PdfTileCacheKey = PdfTileCacheKey(
    pageIndex = pageIndex,
    viewport = viewport,
    zoomScale = zoomScale,
    tileRect = tileRect,
    invertColors = invertColors
)

class PdfRenderController(
    private val session: PdfDocumentSession,
    private val cache: PdfBitmapCache = PdfBitmapCache(),
    maxTileCacheKb: Int = DEFAULT_TILE_CACHE_MAX_KB
) {
    private val mutex = Mutex()

    @Volatile
    private var isCleared = false

    private val tileCache = object : LruCache<PdfTileCacheKey, Bitmap>(maxTileCacheKb.coerceAtLeast(1024)) {
        override fun sizeOf(key: PdfTileCacheKey, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private var previewCacheHits = 0
    private var previewCacheMisses = 0
    private var tileCacheHits = 0
    private var tileCacheMisses = 0

    suspend fun render(request: PdfRenderRequest): PdfRenderResult = mutex.withLock {
        renderLocked(request)
    }

    private suspend fun renderLocked(request: PdfRenderRequest): PdfRenderResult {
        val cached = cache.get(request)
        if (cached != null && !cached.isRecycled) {
            previewCacheHits += 1
            return PdfRenderResult(
                pageIndex = request.pageIndex,
                bitmap = cached,
                request = request
            )
        }

        previewCacheMisses += 1

        val bitmap = session.renderPagePreview(
            pageIndex = request.pageIndex,
            viewport = request.viewport,
            zoomScale = request.zoomScale,
            invertColors = request.invertColors
        ) ?: error("Failed to render page ${request.pageIndex}")

        if (!isCleared) {
            cache.put(request, bitmap)
        }

        return PdfRenderResult(
            pageIndex = request.pageIndex,
            bitmap = bitmap,
            request = request
        )
    }

    suspend fun primeVisibleTiles(requests: List<PdfTileRequest>) {
        if (requests.isEmpty()) return

        requests.distinctBy { it.toCacheKey() }.forEach { tileRequest ->
            renderTile(tileRequest)
        }
    }

    suspend fun renderTile(request: PdfTileRequest): PdfTileBitmap = mutex.withLock {
        val cacheKey = request.toCacheKey()
        val cached = tileCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            tileCacheHits += 1
            return@withLock PdfTileBitmap(request = request, bitmap = cached)
        }

        tileCacheMisses += 1

        val bitmap = session.renderTile(request) ?: return@withLock PdfTileBitmap(
            request = request,
            bitmap = renderLocked(request.toPreviewFallbackRequest()).bitmap
        )
        if (!isCleared) {
            tileCache.put(cacheKey, bitmap)
        }

        PdfTileBitmap(request = request, bitmap = bitmap)
    }

    suspend fun getVisibleTiles(requests: List<PdfTileRequest>): List<PdfTileBitmap> {
        return requests.map { renderTile(it) }
    }

    fun clear() {
        isCleared = true
        Log.d(
            "CodexPdf",
            "PdfRenderController stats: previewHits=$previewCacheHits previewMisses=$previewCacheMisses tileHits=$tileCacheHits tileMisses=$tileCacheMisses"
        )
        cache.clear()
        tileCache.evictAll()
    }
}

private fun PdfTileRequest.toPreviewFallbackRequest(): PdfRenderRequest {
    return PdfRenderRequest(
        pageIndex = pageIndex,
        viewport = viewport,
        zoomScale = zoomScale,
        invertColors = invertColors
    )
}
