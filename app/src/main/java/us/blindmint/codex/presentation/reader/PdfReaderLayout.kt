/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.presentation.reader

import android.graphics.Bitmap
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableDefaults
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.SideEffect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.blindmint.codex.data.util.CachedFileFactory
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.domain.reader.ReaderPageState
import us.blindmint.codex.pdf.engine.PdfDocumentSession
import us.blindmint.codex.pdf.model.PdfCropBounds
import us.blindmint.codex.pdf.model.PdfPageGeometry
import us.blindmint.codex.pdf.model.PdfPageLayout
import us.blindmint.codex.pdf.model.PdfRenderRequest
import us.blindmint.codex.pdf.model.PdfSelectionBounds
import us.blindmint.codex.pdf.model.PdfSelectionState
import us.blindmint.codex.pdf.model.PdfTileBitmap
import us.blindmint.codex.pdf.model.PdfVerticalLayout
import us.blindmint.codex.pdf.model.PdfViewport
import us.blindmint.codex.pdf.model.createPageLayout
import us.blindmint.codex.pdf.model.visibleTileRequests
import us.blindmint.codex.pdf.render.PdfRenderController
import us.blindmint.codex.ui.reader.ReaderEvent
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private const val TAG = "CodexPdf"
private const val VERTICAL_PAGE_SPACING_PX = 12f

private data class PdfGestureCallbacks(
    val onTap: (tapX: Float, width: Float) -> Unit,
    val onLongPress: (tapX: Float, tapY: Float) -> Unit,
    val onZoomPan: (zoomFactor: Float, panX: Float, panY: Float) -> Unit,
    val onGestureEnd: () -> Unit,
    val totalContentHeight: Float = 0f
)

private data class PdfTransientZoom(
    val scale: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val active: Boolean = false
)

private enum class PdfSingleFingerDragMode {
    HorizontalPan,
    VerticalScroll
}

private suspend fun PointerInputScope.detectCenterTapNonConsuming(
    onCenterTap: () -> Unit
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startPos = down.position
        var upPos = startPos
        var upTime = down.uptimeMillis
        var maxDistance = 0f
        var consumed = down.isConsumed
        var multiTouch = false

        do {
            val event = awaitPointerEvent(PointerEventPass.Final)
            if (event.changes.size > 1) {
                multiTouch = true
            }
            consumed = consumed || event.changes.any { it.isConsumed }

            val change = event.changes.firstOrNull { it.id == down.id }
                ?: event.changes.firstOrNull()
            if (change != null) {
                maxDistance = max(maxDistance, (change.position - startPos).getDistance())
                if (!change.pressed) {
                    upPos = change.position
                    upTime = change.uptimeMillis
                }
            }
        } while (event.changes.any { it.pressed })

        val width = size.width.toFloat()
        val height = size.height.toFloat()
        val isCenterTap = upPos.x in (width * 0.2f)..(width * 0.8f) &&
            upPos.y in (height * 0.2f)..(height * 0.8f)
        val duration = upTime - down.uptimeMillis

        if (
            !multiTouch &&
            !consumed &&
            maxDistance < viewConfiguration.touchSlop &&
            duration < viewConfiguration.longPressTimeoutMillis &&
            isCenterTap
        ) {
            onCenterTap()
        }
    }
}

private fun Modifier.pdfGestureInterop(callbacks: PdfGestureCallbacks): Modifier {
    return this.pointerInteropFilter {
        val gestureState = PdfGestureInteropStateHolder.state ?: return@pointerInteropFilter false
        gestureState.handleMotionEvent(it, callbacks)
    }
}

private object PdfGestureInteropStateHolder {
    var state: PdfGestureInteropState? = null
}

private class PdfGestureInteropState {
    private var accumulatedPanX = 0f
    private var accumulatedPanY = 0f
    private var gestureDetector: GestureDetector? = null
    private var scaleDetector: ScaleGestureDetector? = null
    private var lastX = 0f
    private var lastY = 0f

    var lastScaleFocusX = 0f
    var lastScaleFocusY = 0f

    var callbacks: PdfGestureCallbacks? = null
    var widthProvider: (() -> Float)? = null
    var contextProvider: (() -> android.content.Context)? = null
    // In paged mode the HorizontalPager must handle single-finger swipes when not
    // zoomed, so we only consume events when a pinch is in progress or the view is
    // already zoomed.  In vertical mode we always consume (original behaviour).
    var isZoomed: Boolean = false
    var isPagedMode: Boolean = false

    fun handleMotionEvent(event: MotionEvent, currentCallbacks: PdfGestureCallbacks): Boolean {
        callbacks = currentCallbacks
        ensureDetectors()
        gestureDetector?.onTouchEvent(event)
        scaleDetector?.onTouchEvent(event)

        val isMultiTouch = event.pointerCount > 1 || scaleDetector?.isInProgress == true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                lastScaleFocusX = event.x
                lastScaleFocusY = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (scaleDetector?.isInProgress != true && event.pointerCount == 1) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    val context = contextProvider?.invoke() ?: return true
                    val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
                    if (abs(dx) > slop || abs(dy) > slop) {
                        callbacks?.onZoomPan?.invoke(1f, dx, dy)
                    }
                    lastX = event.x
                    lastY = event.y
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                scalingInProgress = false
                callbacks?.onGestureEnd?.invoke()
                accumulatedPanX = 0f
                accumulatedPanY = 0f
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = event.actionIndex
                val remainingIndex = if (upIndex == 0) 1 else 0
                if (remainingIndex < event.pointerCount) {
                    lastX = event.getX(remainingIndex)
                    lastY = event.getY(remainingIndex)
                    lastScaleFocusX = event.getX(remainingIndex)
                    lastScaleFocusY = event.getY(remainingIndex)
                }
            }
        }

        // In paged mode pass single-finger events through to the pager when not
        // zoomed so that horizontal swipe navigation keeps working.
        return if (isPagedMode) isMultiTouch || isZoomed else true
    }

    // Set to true from onScaleBegin so that onLongPress (which fires after ~500 ms
    // of the *first* finger being held down) is ignored during a pinch gesture.
    private var scalingInProgress = false

    private fun ensureDetectors() {
        if (gestureDetector != null && scaleDetector != null) return
        val context = contextProvider?.invoke() ?: return
        gestureDetector = GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    callbacks?.onTap?.invoke(e.x, widthProvider?.invoke() ?: 0f)
                    return true
                }

                override fun onLongPress(e: MotionEvent) {
                    if (!scalingInProgress) {
                        callbacks?.onLongPress?.invoke(e.x, e.y)
                    }
                }
            }
        )
        scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    scalingInProgress = true
                    lastScaleFocusX = detector.focusX
                    lastScaleFocusY = detector.focusY
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    lastScaleFocusX = detector.focusX
                    lastScaleFocusY = detector.focusY
                    callbacks?.onZoomPan?.invoke(detector.scaleFactor, 0f, 0f)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    scalingInProgress = false
                }
            }
        )
    }
}

@Composable
fun PdfReaderLayout(
    book: Book,
    currentPage: Int,
    initialPage: Int = 0,
    onPageChanged: (Int) -> Unit,
    backgroundColor: Color,
    readingDirection: String = "LTR",
    comicScaleType: Int = 1,
    modifier: Modifier = Modifier,
    showMenu: Boolean = false,
    showPageIndicator: Boolean = true,
    onLoadingComplete: () -> Unit = {},
    onScrollRestorationComplete: () -> Unit = {},
    onMenuToggle: () -> Unit = {},
    onTotalPagesLoaded: (Int) -> Unit = {},
    onPageSelected: (Int) -> Unit = {},
    onTextSelected: (ReaderEvent.OnTextSelected) -> Unit = {},
    invertColors: Boolean = false
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val currentOnTextSelected by rememberUpdatedState(onTextSelected)

    var session by remember { mutableStateOf<PdfDocumentSession?>(null) }
    var renderController by remember { mutableStateOf<PdfRenderController?>(null) }
    var totalPages by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var viewport by remember { mutableStateOf<PdfViewport?>(null) }
    var committedZoom by remember { mutableFloatStateOf(1f) }
    var committedPanX by remember { mutableFloatStateOf(0f) }
    var committedPanY by remember { mutableFloatStateOf(0f) }
    var transientZoom by remember { mutableStateOf(PdfTransientZoom()) }
    var verticalScrollPx by remember { mutableFloatStateOf(0f) }
    var pagedIndex by remember { mutableIntStateOf(initialPage) }
    var selectionState by remember { mutableStateOf(PdfSelectionState()) }
    var lastReadingDirection by remember { mutableStateOf(readingDirection) }
    var hasRestoredInitialPage by remember(book.id) { mutableStateOf(false) }

    val pageGeometries = remember { mutableStateMapOf<Int, PdfPageGeometry>() }
    val pageCropBounds = remember { mutableStateMapOf<Int, PdfCropBounds>() }
    val pageLayouts = remember { mutableStateMapOf<Int, PdfPageLayout>() }
    val pageBitmaps = remember { mutableStateMapOf<Int, Bitmap>() }
    val pageTiles = remember { mutableStateMapOf<Int, List<PdfTileBitmap>>() }
    val activeBitmapVersions = remember { mutableStateMapOf<Int, Int>() }
    val pageStates = remember { mutableStateMapOf<Int, ReaderPageState>() }

    var currentPageLayout by remember { mutableStateOf<PdfPageLayout?>(null) }

    LaunchedEffect(viewport, pageLayouts, committedZoom, pagedIndex) {
        currentPageLayout = pageLayouts[pagedIndex] ?: pageLayouts[currentPage]
    }

    val isVertical = readingDirection == "VERTICAL"

    var pageLayoutsVersion by remember { mutableIntStateOf(0) }
    val verticalLayout = remember(pageLayoutsVersion, totalPages) {
        PdfVerticalLayout.fromPageLayouts(
            totalPages = totalPages,
            pageLayouts = pageLayouts,
            pageSpacingPx = VERTICAL_PAGE_SPACING_PX
        )
    }

    @Suppress("UNUSED_VARIABLE")
    val _unusedComicScaleType = comicScaleType

    val imageColorFilter: ColorFilter? = if (invertColors) {
        ColorFilter.colorMatrix(
            ColorMatrix(
                floatArrayOf(
                    -1f, 0f, 0f, 0f, 255f,
                    0f, -1f, 0f, 0f, 255f,
                    0f, 0f, -1f, 0f, 255f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
        )
    } else {
        null
    }

    val effectiveZoom = committedZoom * transientZoom.scale
    val effectivePanX = committedPanX + transientZoom.panX
    val effectivePanY = committedPanY + transientZoom.panY
    val interopState = remember { PdfGestureInteropState() }

    DisposableEffect(Unit) {
        interopState.contextProvider = { context }
        interopState.widthProvider = { viewport?.widthPx?.toFloat() ?: 0f }
        PdfGestureInteropStateHolder.state = interopState
        onDispose {
            if (PdfGestureInteropStateHolder.state === interopState) {
                PdfGestureInteropStateHolder.state = null
            }
        }
    }

    SideEffect {
        Log.d(
            TAG,
            "state: isLoading=$isLoading totalPages=$totalPages viewport=$viewport pagedIndex=$pagedIndex currentPage=$currentPage hasSession=${session != null} hasController=${renderController != null} layouts=${pageLayouts.size} bitmaps=${pageBitmaps.size}"
        )
        // Keep gesture interop flags in sync after every recomposition so the
        // handler always sees the latest zoom / mode state without needing to
        // re-run the DisposableEffect.
        interopState.isZoomed = effectiveZoom > 1.02f
        interopState.isPagedMode = !isVertical
    }

    val visibleBitmapCount = if (isVertical) {
        1
    } else {
        if (pageBitmaps[pagedIndex] != null) 1 else 0
    }

    LaunchedEffect(readingDirection) {
        if (lastReadingDirection != readingDirection) {
            lastReadingDirection = readingDirection
            committedZoom = 1f
            committedPanX = 0f
            committedPanY = 0f
            transientZoom = PdfTransientZoom()
        }
    }

    suspend fun ensureGeometry(pageIndex: Int): PdfPageGeometry? {
        pageGeometries[pageIndex]?.let { return it }
        val activeSession = session ?: return null
        val geometry = activeSession.loadPageGeometry(pageIndex)
        pageGeometries[pageIndex] = geometry
        return geometry
    }

    suspend fun ensureCropBounds(pageIndex: Int): PdfCropBounds? {
        pageCropBounds[pageIndex]?.let { return it }
        val activeSession = session ?: return null
        val cropBounds = activeSession.estimateCropBounds(pageIndex)
        pageCropBounds[pageIndex] = cropBounds
        return cropBounds
    }

    fun updatePageLayout(pageIndex: Int, zoom: Float = committedZoom): PdfPageLayout? {
        val currentViewport = viewport ?: return null
        val geometry = pageGeometries[pageIndex] ?: return null
        val layout = geometry.createPageLayout(
            viewport = currentViewport,
            zoomScale = zoom,
            fitWidth = isVertical,
            cropLeftRatio = 0f,
            cropTopRatio = 0f,
            cropRightRatio = 1f,
            cropBottomRatio = 1f
        )
        pageLayouts[pageIndex] = layout
        pageLayoutsVersion += 1
        return layout
    }

    LaunchedEffect(viewport, isVertical, totalPages, pageGeometries.size) {
        val currentViewport = viewport ?: return@LaunchedEffect
        if (totalPages <= 0 || pageGeometries.isEmpty()) return@LaunchedEffect
        for (index in 0 until totalPages) {
            val geometry = pageGeometries[index] ?: continue
            pageLayouts[index] = geometry.createPageLayout(
                viewport = currentViewport,
                zoomScale = 1f,
                fitWidth = isVertical,
                cropLeftRatio = 0f,
                cropTopRatio = 0f,
                cropRightRatio = 1f,
                cropBottomRatio = 1f
            )
        }
        pageLayoutsVersion += 1
    }

    LaunchedEffect(currentPage, isVertical, totalPages, pageLayoutsVersion, viewport) {
        if (totalPages <= 0) return@LaunchedEffect
        val targetPage = currentPage.coerceIn(0, totalPages - 1)
        if (isVertical) {
            val target = verticalLayout.pageFrameByPageIndex(targetPage, effectiveZoom) ?: return@LaunchedEffect
            val vpHeight = viewport?.heightPx?.toFloat() ?: return@LaunchedEffect
            // Only snap when the target page is not already visible — prevents fighting
            // with user-initiated scrolling and layout-load-triggered recompositions.
            val isAlreadyVisible =
                target.topPx < verticalScrollPx + vpHeight &&
                target.bottomPx > verticalScrollPx
            if (!isAlreadyVisible) {
                verticalScrollPx = verticalLayout.clampScrollPx(target.topPx, effectiveZoom, vpHeight)
            }
            if (!hasRestoredInitialPage) {
                hasRestoredInitialPage = true
                onScrollRestorationComplete()
            }
        } else {
            if (targetPage != pagedIndex) {
                pagedIndex = targetPage
            }
            if (!hasRestoredInitialPage) {
                hasRestoredInitialPage = true
                onScrollRestorationComplete()
            }
        }
    }

    suspend fun renderPage(pageIndex: Int, zoom: Float = committedZoom, panX: Float = committedPanX, panY: Float = committedPanY) {
        val activeController = renderController ?: run {
            pageStates[pageIndex] = ReaderPageState.Error("No render controller")
            return
        }
        val currentViewport = viewport ?: run {
            pageStates[pageIndex] = ReaderPageState.Error("No viewport")
            return
        }
        pageStates[pageIndex] = ReaderPageState.Loading
        try {
            // Layouts are always kept at zoom=1.0 so that the graphicsLayer visual
            // scale (effectiveZoom) is applied on top without doubling up.
            val layoutZoom = 1f
            val layout = pageLayouts[pageIndex] ?: updatePageLayout(pageIndex, layoutZoom)
            val result = activeController.render(
                PdfRenderRequest(
                    pageIndex = pageIndex,
                    viewport = currentViewport,
                    zoomScale = zoom,
                    invertColors = false
                )
            )
            // Tile rects are in zoom=1.0 display space but the render matrix uses zoom=N.
            // This causes the device offset/scissor to capture the wrong (more-zoomed)
            // page region, which overlays the base image and makes the content appear to
            // zoom in an extra time after the render delay.
            // Skip tile updates when zoomed; the base bitmap re-rendered at committedZoom
            // provides sufficient quality. At zoom=1.0 the coordinate spaces match.
            val shouldUpdateTiles = layout != null && zoom <= 1.02f
            if (shouldUpdateTiles) {
                pageTiles[pageIndex] = activeController.getVisibleTiles(
                    layout!!.visibleTileRequests(
                        viewport = currentViewport,
                        zoomScale = zoom,
                        panX = panX,
                        panY = panY,
                        invertColors = false
                    )
                )
            }
            val bitmap = result.bitmap
            val oldBitmap = pageBitmaps.put(pageIndex, bitmap)
            activeBitmapVersions[pageIndex] = (activeBitmapVersions[pageIndex] ?: 0) + 1
            if (oldBitmap != null && oldBitmap !== bitmap && !oldBitmap.isRecycled) {
                withContext(Dispatchers.Main) {
                    withFrameNanos { }
                    oldBitmap.recycle()
                }
            }
            pageStates[pageIndex] = ReaderPageState.Ready
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            pageStates[pageIndex] = ReaderPageState.Error(e.message ?: "Unknown error", e)
        }
    }



    // bitmapX / bitmapY are pixel coordinates in the rendered bitmap at committedZoom.
    // Callers are responsible for inverting the graphicsLayer transform from screen
    // coordinates to page-local display coordinates, then multiplying by committedZoom.
    fun handlePdfLongPress(
        pageIndex: Int,
        bitmapX: Float,
        bitmapY: Float
    ) {
        val activeSession = session ?: return
        val currentViewport = viewport ?: return

        scope.launch {
            val selection = withContext(Dispatchers.IO) {
                activeSession.findWordAtBitmapPoint(
                    pageIndex = pageIndex,
                    bitmapX = bitmapX,
                    bitmapY = bitmapY,
                    viewport = currentViewport,
                    zoomScale = committedZoom
                )
            }

            if (selection != null) {
                selectionState = PdfSelectionState(
                    selectedText = selection.word,
                    paragraphText = selection.lineText,
                    bounds = PdfSelectionBounds(
                        pageIndex = pageIndex,
                        left = selection.left,
                        top = selection.top,
                        right = selection.right,
                        bottom = selection.bottom
                    )
                )
                currentOnTextSelected(
                    ReaderEvent.OnTextSelected(
                        selectedText = selection.word,
                        paragraphText = selection.lineText
                    )
                )
            }
        }
    }

    LaunchedEffect(book.id) {
        isLoading = true
        errorMessage = null
        pageBitmaps.values.forEach(Bitmap::recycle)
        pageBitmaps.clear()
        pageTiles.clear()
        activeBitmapVersions.clear()
        pageGeometries.clear()
        pageCropBounds.clear()
        pageLayouts.clear()
        committedZoom = 1f
        committedPanX = 0f
        committedPanY = 0f
        transientZoom = PdfTransientZoom()
        verticalScrollPx = 0f
        pagedIndex = initialPage

        try {
            withContext(Dispatchers.IO) {
                val cachedFile = CachedFileFactory.fromBook(context, book) ?: run {
                    errorMessage = "Failed to access PDF file"
                    return@withContext emptyList<PdfPageLayout>()
                }
                val rawFile = cachedFile.rawFile ?: run {
                    errorMessage = "Failed to cache PDF file"
                    return@withContext emptyList<PdfPageLayout>()
                }
                val newSession = PdfDocumentSession.open(rawFile.absolutePath)
                val pageCount = newSession.countPages()
                val geometries = mutableMapOf<Int, PdfPageGeometry>()
                val crops = mutableMapOf<Int, PdfCropBounds>()
                val layouts = mutableListOf<PdfPageLayout>()
                for (index in 0 until pageCount) {
                    val geometry = newSession.loadPageGeometry(index)
                    val crop = newSession.estimateCropBounds(index)
                    geometries[index] = geometry
                    crops[index] = crop
                    viewport?.let { currentViewport ->
                        layouts += geometry.createPageLayout(
                            viewport = currentViewport,
                            zoomScale = 1f,
                            fitWidth = isVertical,
                            cropLeftRatio = 0f,
                            cropTopRatio = 0f,
                            cropRightRatio = 1f,
                            cropBottomRatio = 1f
                        )
                    }
                }
                withContext(Dispatchers.Main) {
                    session = newSession
                    renderController = PdfRenderController(newSession)
                    totalPages = pageCount
                    pageGeometries.putAll(geometries)
                    pageCropBounds.putAll(crops)
                    layouts.forEach { pageLayouts[it.pageIndex] = it }
                    pageLayoutsVersion += 1
                    Log.d(TAG, "Prepared PDF session for '${book.title}' with $pageCount pages and ${layouts.size} layouts")
	                    onTotalPagesLoaded(pageCount)
	                    onLoadingComplete()
	                }
	                layouts
	            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Failed to open PDF", e)
            errorMessage = "Failed to load PDF: ${e.message}"
        } finally {
            isLoading = false
        }
    }

    LaunchedEffect(viewport, totalPages, pageLayoutsVersion, verticalScrollPx, isVertical, pagedIndex, committedZoom, transientZoom.active) {
        val currentViewport = viewport ?: return@LaunchedEffect
        if (totalPages <= 0) return@LaunchedEffect
        if (isVertical && transientZoom.active) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            if (isVertical) {
                val preloadMargin = currentViewport.heightPx.toFloat()
                val visibleFrames = verticalLayout.visibleFrames(
                    scrollPx = verticalScrollPx,
                    zoom = committedZoom,
                    viewportHeightPx = currentViewport.heightPx.toFloat(),
                    preloadMarginPx = preloadMargin
                )
                visibleFrames.forEach { renderPage(it.pageIndex) }
                if (visibleFrames.isNotEmpty()) {
                    val currentVisible = verticalLayout.centerPageIndex(
                        scrollPx = verticalScrollPx,
                        zoom = committedZoom,
                        viewportHeightPx = currentViewport.heightPx.toFloat()
                    )
                    if (currentVisible != null && currentVisible != currentPage) {
                        withContext(Dispatchers.Main) {
                            onPageChanged(currentVisible)
                        }
                    }
                }
            } else {
                listOf(
                    pagedIndex,
                    pagedIndex - 1,
                    pagedIndex + 1,
                    pagedIndex - 2,
                    pagedIndex + 2
                )
                    .filter { it in 0 until totalPages }
                    .distinct()
                    .forEach { renderPage(it) }
            }
        }
    }

    DisposableEffect(book.id) {
        onDispose {
            session?.close()
            session = null
            renderController?.clear()
            renderController = null
            pageBitmaps.values.forEach(Bitmap::recycle)
            pageBitmaps.clear()
            pageTiles.clear()
            activeBitmapVersions.clear()
            pageStates.clear()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor)
            .onSizeChanged { size ->
                if (size.width > 0 && size.height > 0) {
                    viewport = PdfViewport(size.width, size.height)
                }
            }
    ) {
        SideEffect {
            Log.d(
                TAG,
                "render-branch: isLoading=$isLoading error=${errorMessage != null} totalPages=$totalPages viewportReady=${viewport != null} activePagedBitmap=${pageBitmaps[pagedIndex] != null}"
            )
        }

        when {
            errorMessage != null -> Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = errorMessage!!,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(16.dp)
                )
            }

            totalPages <= 0 || viewport == null -> Box(modifier = Modifier.fillMaxSize())

            else -> {
                if (isVertical) {
                    val verticalScrollableState = rememberScrollableState { delta ->
                        val vpHeight = viewport?.heightPx?.toFloat() ?: return@rememberScrollableState 0f
                        val previousScroll = verticalScrollPx
                        verticalScrollPx = verticalLayout.clampScrollPx(
                            scrollPx = verticalScrollPx - delta,
                            zoom = effectiveZoom,
                            viewportHeightPx = vpHeight
                        )
                        previousScroll - verticalScrollPx
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .clipToBounds()
                            .pointerInput(showMenu) {
                                detectCenterTapNonConsuming {
                                    onMenuToggle()
                                }
                            }
                            .verticalZoomPanGesture(
                                isZoomed = { effectiveZoom > 1.02f },
                                onZoomPan = { zoomFactor, panX, panY, focusY ->
                                    val oldZoom = committedZoom * transientZoom.scale
                                    val nextScale = (transientZoom.scale * zoomFactor).coerceIn(1f / committedZoom, 5f / committedZoom)
                                    val newEffectiveZoom = committedZoom * nextScale
                                    val vp = viewport
                                    if (vp != null) {
                                        verticalScrollPx = verticalLayout.adjustScrollForZoom(
                                            currentScrollPx = verticalScrollPx,
                                            oldZoom = oldZoom,
                                            newZoom = newEffectiveZoom,
                                            focusY = focusY,
                                            panY = panY,
                                            viewportHeightPx = vp.heightPx.toFloat()
                                        )
                                    }
                                    val totalPanX = committedPanX + transientZoom.panX + panX
                                    val clampedPanX = if (newEffectiveZoom > 1.02f && vp != null) {
                                        val maxPanXLocal = max(0f, (verticalLayout.maxPageWidthPx * newEffectiveZoom - vp.widthPx) / 2f)
                                        totalPanX.coerceIn(-maxPanXLocal, maxPanXLocal)
                                    } else {
                                        0f
                                    }
                                    transientZoom = PdfTransientZoom(
                                        scale = nextScale,
                                        panX = clampedPanX - committedPanX,
                                        panY = 0f,
                                        active = true
                                    )
                                },
                                onGestureEnd = {
                                    val oldZoom = committedZoom * transientZoom.scale
                                    val committedScale = oldZoom.coerceIn(1f, 5f)
                                    val totalPanX = committedPanX + transientZoom.panX
                                    val vp = viewport
                                    val panX = if (committedScale > 1.02f && vp != null) {
                                        val maxPanXLocal = max(0f, (verticalLayout.maxPageWidthPx * committedScale - vp.widthPx) / 2f)
                                        totalPanX.coerceIn(-maxPanXLocal, maxPanXLocal)
                                    } else {
                                        0f
                                    }
                                    if (vp != null) {
                                        verticalScrollPx = verticalLayout.adjustScrollForZoom(
                                            currentScrollPx = verticalScrollPx,
                                            oldZoom = oldZoom,
                                            newZoom = committedScale,
                                            focusY = vp.heightPx / 2f,
                                            panY = 0f,
                                            viewportHeightPx = vp.heightPx.toFloat()
                                        )
                                    }
                                    committedZoom = committedScale
                                    committedPanX = panX
                                    committedPanY = 0f
                                    transientZoom = PdfTransientZoom()
                                }
                            )
                            .scrollable(
                                state = verticalScrollableState,
                                orientation = Orientation.Vertical,
                                enabled = true,
                                flingBehavior = ScrollableDefaults.flingBehavior()
                            )
                    ) {
                        val vpW = viewport!!.widthPx.toFloat()
                        val vpH = viewport!!.heightPx.toFloat()
                        verticalLayout.visibleFrames(
                            scrollPx = verticalScrollPx,
                            zoom = effectiveZoom,
                            viewportHeightPx = vpH
                        ).forEach { frame ->
                            val pageLeftPx = (vpW - frame.zoomedWidthPx) / 2f + effectivePanX
                            PdfPageSurface(
                                pageIndex = frame.pageIndex,
                                pageBitmap = pageBitmaps[frame.pageIndex],
                                tiles = pageTiles[frame.pageIndex].orEmpty(),
                                bitmapVersion = activeBitmapVersions[frame.pageIndex] ?: 0,
                                pageLayout = pageLayouts[frame.pageIndex],
                                selectionState = selectionState,
                                uiScale = effectiveZoom,
                                uiPanX = 0f,
                                uiPanY = 0f,
                                transformOrigin = TransformOrigin(0f, 0f),
                                modifier = Modifier
                                    .offset {
                                        IntOffset(
                                            x = pageLeftPx.roundToInt(),
                                            y = (frame.topPx - verticalScrollPx).roundToInt()
                                        )
                                    }
                                    .wrapContentSize(align = Alignment.TopStart, unbounded = true)
                                    .requiredSize(
                                        width = with(density) { frame.widthPx.toDp() },
                                        height = with(density) { frame.heightPx.toDp() }
                                    ),
                                contentWidthPx = frame.widthPx,
                                contentHeightPx = frame.heightPx,
                                colorFilter = imageColorFilter,
                                enableTapGestures = false,
                                onTap = { _, _, _, _ -> },
                                onLongPress = { _, _ -> }
                            )
                        }
                    }
                } else {
                    val pagerState = rememberPagerState(
                        initialPage = pagedIndex,
                        pageCount = { totalPages }
                    )

                    LaunchedEffect(pagerState.currentPage) {
                        if (pagerState.currentPage != pagedIndex) {
                            pagedIndex = pagerState.currentPage
                            // Reset zoom so each new page starts unzoomed.
                            committedZoom = 1f
                            committedPanX = 0f
                            committedPanY = 0f
                            transientZoom = PdfTransientZoom()
                            onPageChanged(pagerState.currentPage)
                            onPageSelected(pagerState.currentPage)
                        }
                    }

                    LaunchedEffect(pagedIndex) {
                        if (pagerState.currentPage != pagedIndex) {
                            pagerState.animateScrollToPage(pagedIndex)
                        }
                    }

                    fun onPagedZoomPan(zoomDelta: Float, panDelta: Offset) {
                        val newScale = (transientZoom.scale * zoomDelta)
                            .coerceIn(1f / committedZoom, 5f / committedZoom)
                        val newEffectiveZoom = committedZoom * newScale
                        val totalPanX = committedPanX + transientZoom.panX + panDelta.x
                        val totalPanY = committedPanY + transientZoom.panY + panDelta.y
                        val (clampedTotalPanX, clampedTotalPanY) = if (
                            newEffectiveZoom > 1.02f && currentPageLayout != null && viewport != null
                        ) {
                            val layout = currentPageLayout!!
                            val vp = viewport!!
                            val maxPanXLocal = max(0f, (layout.displayWidthPx * newEffectiveZoom - vp.widthPx) / 2f)
                            val maxPanYLocal = max(0f, (layout.displayHeightPx * newEffectiveZoom - vp.heightPx) / 2f)
                            totalPanX.coerceIn(-maxPanXLocal, maxPanXLocal) to
                                totalPanY.coerceIn(-maxPanYLocal, maxPanYLocal)
                        } else {
                            0f to 0f
                        }
                        transientZoom = PdfTransientZoom(
                            scale = newScale,
                            panX = clampedTotalPanX - committedPanX,
                            panY = clampedTotalPanY - committedPanY,
                            active = true
                        )
                    }

                    fun commitPagedGesture() {
                        val committedScale = (committedZoom * transientZoom.scale).coerceIn(1f, 5f)
                        val totalPanX = committedPanX + transientZoom.panX
                        val totalPanY = committedPanY + transientZoom.panY
                        val (newPanX, newPanY) = if (
                            committedScale > 1.02f && currentPageLayout != null && viewport != null
                        ) {
                            val layout = currentPageLayout!!
                            val vp = viewport!!
                            val maxPanXLocal = max(0f, (layout.displayWidthPx * committedScale - vp.widthPx) / 2f)
                            val maxPanYLocal = max(0f, (layout.displayHeightPx * committedScale - vp.heightPx) / 2f)
                            totalPanX.coerceIn(-maxPanXLocal, maxPanXLocal) to
                                totalPanY.coerceIn(-maxPanYLocal, maxPanYLocal)
                        } else {
                            0f to 0f
                        }
                        committedZoom = committedScale
                        committedPanX = newPanX
                        committedPanY = newPanY
                        transientZoom = PdfTransientZoom()
                    }

                    Box(modifier = Modifier.fillMaxSize()) {
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier
                                .fillMaxSize()
                                // The pager owns the full viewport, so it continues to
                                // receive a fresh drag after a pinch has ended.
                                .pagedZoomPanGesture(
                                    isZoomed = { committedZoom * transientZoom.scale > 1.02f },
                                    onZoomPan = ::onPagedZoomPan,
                                    onGestureEnd = ::commitPagedGesture
                                ),
                            userScrollEnabled = committedZoom <= 1.02f,
                            beyondViewportPageCount = 1
                        ) { pageIndex ->
                            val pageLayout = pageLayouts[pageIndex]
                            if (pageLayout != null) {
                                LaunchedEffect(pageIndex) {
                                    renderPage(pageIndex)
                                }
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(backgroundColor)
                                ) {
                                    // Only apply zoom/pan to the current page; adjacent
                                    // pages visible during swipe animation stay at 1:1.
                                    val isCurrentPage = pageIndex == pagedIndex
                                    PdfPageSurface(
                                        pageIndex = pageIndex,
                                        pageBitmap = pageBitmaps[pageIndex],
                                        tiles = pageTiles[pageIndex].orEmpty(),
                                        bitmapVersion = activeBitmapVersions[pageIndex] ?: 0,
                                        pageLayout = pageLayout,
                                        selectionState = selectionState,
                                        uiScale = if (isCurrentPage) effectiveZoom else 1f,
                                        uiPanX = if (isCurrentPage) effectivePanX else 0f,
                                        uiPanY = if (isCurrentPage) effectivePanY else 0f,
                                        modifier = Modifier
                                            .align(Alignment.Center)
                                            .padding(horizontal = 2.dp),
                                        contentWidthPx = pageLayout.displayWidthPx,
                                        contentHeightPx = pageLayout.displayHeightPx,
                                        colorFilter = imageColorFilter,
	                                        onTap = { tapX, tapY, width, height ->
                                                val isCenterTap = tapX in (width * 0.2f)..(width * 0.8f) &&
                                                    tapY in (height * 0.2f)..(height * 0.8f)
	                                            when {
	                                                !showMenu && effectiveZoom <= 1.02f && tapX < width * 0.2f && pageIndex > 0 -> {
	                                                    scope.launch { pagerState.animateScrollToPage(pageIndex - 1) }
	                                                }
	                                                !showMenu && effectiveZoom <= 1.02f && tapX > width * 0.8f && pageIndex < totalPages - 1 -> {
	                                                    scope.launch { pagerState.animateScrollToPage(pageIndex + 1) }
	                                                }
	                                                isCenterTap -> onMenuToggle()
	                                            }
	                                        },
                                        onLongPress = { x, y ->
                                            // Only handle for the current page; adjacent pages
                                            // shown during swipe animation stay interactive but
                                            // should not trigger selection.
                                            if (isCurrentPage) {
                                                val dw = pageLayout.displayWidthPx
                                                val dh = pageLayout.displayHeightPx
                                                val effZoom = committedZoom * transientZoom.scale
                                                val effPanX = committedPanX + transientZoom.panX
                                                val effPanY = committedPanY + transientZoom.panY
                                                // (x,y) are in PdfPageSurface outer-Box layout coords.
                                                // Invert the inner content-Box graphicsLayer transform
                                                // (offset+scale around center) to get page display
                                                // coords, then scale to bitmap pixels.
                                                val lx = (x - dw / 2f - effPanX) / effZoom + dw / 2f
                                                val ly = (y - dh / 2f - effPanY) / effZoom + dh / 2f
                                                handlePdfLongPress(pageIndex, lx * committedZoom, ly * committedZoom)
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }

                if (showPageIndicator) {
                    PageIndicator(
                        currentPage = if (isVertical) currentPage else pagedIndex,
                        totalPages = totalPages,
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
            }
        }
    }
}

/**
 * Handles zoom and pan gestures for paged PDF reading using PointerEventPass.Initial
 * so events are intercepted before HorizontalPager's scrollable (which uses Main pass).
 *
 * - Pinch: consumed, triggers zoom
 * - Single-finger drag when already zoomed: consumed, triggers pan
 * - Single-finger drag when not zoomed: passes through to HorizontalPager for page navigation
 */
@Composable
private fun Modifier.pagedZoomPanGesture(
    isZoomed: () -> Boolean,
    onZoomPan: (zoomDelta: Float, panDelta: Offset) -> Unit,
    onGestureEnd: () -> Unit
): Modifier {
    // Pointer-input coroutines can outlive recomposition. Read the latest
    // predicate and callbacks without restarting an in-progress gesture.
    val currentIsZoomed by rememberUpdatedState(isZoomed)
    val currentOnZoomPan by rememberUpdatedState(onZoomPan)
    val currentOnGestureEnd by rememberUpdatedState(onGestureEnd)

    return this.pointerInput(Unit) {
        awaitEachGesture {
            var gestureActive = false
            val down = awaitFirstDown(requireUnconsumed = false)
            var lastCentroid = Offset.Zero
            var lastSpan = 0f
            var isPinchGesture = false
            // Separate position tracker for single-finger pan, initialised when we
            // first enter single-finger mode to avoid a jump from the initial DOWN.
            var lastSinglePosition: Offset? = null

            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pointers = event.changes.filter { it.pressed }
                val count = pointers.size

                when {
                    count >= 2 -> {
                        // Two-finger pinch — consume and handle zoom
                        lastSinglePosition = null  // reset single-finger tracker on re-pinch
                        if (!isPinchGesture) {
                            isPinchGesture = true
                            gestureActive = true
                            val p1 = pointers[0].position
                            val p2 = pointers[1].position
                            lastCentroid = (p1 + p2) / 2f
                            lastSpan = (p1 - p2).getDistance()
                        }
                        val p1 = pointers[0].position
                        val p2 = pointers[1].position
                        val centroid = (p1 + p2) / 2f
                        val span = (p1 - p2).getDistance()
                        val zoomDelta = if (lastSpan > 0) span / lastSpan else 1f
                        val panDelta = centroid - lastCentroid
                        currentOnZoomPan(zoomDelta, panDelta)
                        lastCentroid = centroid
                        lastSpan = span
                        pointers.forEach { it.consume() }
                    }
                    count == 1 && (isPinchGesture || currentIsZoomed()) -> {
                        // Single finger after pinch, or single finger on an already-zoomed page: pan
                        val pointer = pointers[0]
                        val prev = lastSinglePosition ?: pointer.position  // first frame: zero delta
                        lastSinglePosition = pointer.position
                        val delta = pointer.position - prev
                        if (delta != Offset.Zero) {
                            gestureActive = true
                            currentOnZoomPan(1f, delta)
                        }
                        pointer.consume()
                    }
                    count == 1 && !isPinchGesture -> {
                        // Single finger, not zoomed, no pinch started — let HorizontalPager handle
                        break
                    }
                    else -> break
                }

                if (event.changes.none { it.pressed }) break
            }

            if (gestureActive) currentOnGestureEnd()
        }
    }
}

@Composable
private fun Modifier.verticalZoomPanGesture(
    isZoomed: () -> Boolean,
    onZoomPan: (zoomFactor: Float, panX: Float, panY: Float, focusY: Float) -> Unit,
    onGestureEnd: () -> Unit
): Modifier {
    // See pagedZoomPanGesture: observe recomposed state without restarting an
    // active gesture.
    val currentIsZoomed by rememberUpdatedState(isZoomed)
    val currentOnZoomPan by rememberUpdatedState(onZoomPan)
    val currentOnGestureEnd by rememberUpdatedState(onGestureEnd)

    return this.pointerInput(Unit) {
        awaitEachGesture {
            var gestureActive = false
            val down = awaitFirstDown(requireUnconsumed = false)
            var lastCentroid = Offset.Zero
            var lastSpan = 0f
            var isPinchGesture = false
            var lastSinglePosition: Offset? = null
            var singleFingerStart: Offset? = down.position
            var singleFingerDragMode: PdfSingleFingerDragMode? = null

            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val pointers = event.changes.filter { it.pressed }
                val count = pointers.size

                when {
                    count >= 2 -> {
                        lastSinglePosition = null
                        singleFingerStart = null
                        singleFingerDragMode = null
                        if (!isPinchGesture) {
                            isPinchGesture = true
                            gestureActive = true
                            val p1 = pointers[0].position
                            val p2 = pointers[1].position
                            lastCentroid = (p1 + p2) / 2f
                            lastSpan = (p1 - p2).getDistance()
                        }
                        val p1 = pointers[0].position
                        val p2 = pointers[1].position
                        val centroid = (p1 + p2) / 2f
                        val span = (p1 - p2).getDistance()
                        val zoomDelta = if (lastSpan > 0) span / lastSpan else 1f
                        val panDelta = centroid - lastCentroid
                        currentOnZoomPan(zoomDelta, panDelta.x, panDelta.y, centroid.y)
                        lastCentroid = centroid
                        lastSpan = span
                        pointers.forEach { it.consume() }
                    }
                    count == 1 && (isPinchGesture || currentIsZoomed()) -> {
                        val pointer = pointers[0]
                        val prev = lastSinglePosition
                        if (prev == null) {
                            lastSinglePosition = pointer.position
                            if (singleFingerStart == null) {
                                singleFingerStart = pointer.position
                            }
                            continue
                        }
                        lastSinglePosition = pointer.position
                        val delta = pointer.position - prev
                        val start = singleFingerStart ?: prev
                        val totalDelta = pointer.position - start

                        if (singleFingerDragMode == null) {
                            if (totalDelta.getDistance() < viewConfiguration.touchSlop) {
                                continue
                            }
                            singleFingerDragMode = if (abs(totalDelta.x) > abs(totalDelta.y)) {
                                PdfSingleFingerDragMode.HorizontalPan
                            } else {
                                PdfSingleFingerDragMode.VerticalScroll
                            }
                        }

                        if (singleFingerDragMode == PdfSingleFingerDragMode.HorizontalPan && delta.x != 0f) {
                            gestureActive = true
                            currentOnZoomPan(1f, delta.x, 0f, pointer.position.y)
                            pointer.consume()
                        }
                    }
                    count == 1 && !isPinchGesture -> {
                        break
                    }
                    else -> break
                }

                if (event.changes.none { it.pressed }) break
            }

            if (gestureActive) {
                currentOnGestureEnd()
            }
        }
    }
}

@Composable
private fun PdfPageSurface(
    pageIndex: Int,
    pageBitmap: Bitmap?,
    tiles: List<PdfTileBitmap>,
    bitmapVersion: Int,
    pageLayout: PdfPageLayout?,
    selectionState: PdfSelectionState,
    uiScale: Float,
    uiPanX: Float,
    uiPanY: Float,
    modifier: Modifier,
    contentWidthPx: Float?,
    contentHeightPx: Float?,
    colorFilter: ColorFilter?,
    transformOrigin: TransformOrigin = TransformOrigin.Center,
    enableTapGestures: Boolean = true,
    onTap: (tapX: Float, tapY: Float, width: Float, height: Float) -> Unit,
    onLongPress: (tapX: Float, tapY: Float) -> Unit
) {
    val density = LocalDensity.current
    Box(
        modifier = modifier
            .background(Color.Transparent)
            .then(
                if (enableTapGestures) Modifier.pointerInput(onTap, onLongPress) {
                detectTapGestures(
                    onTap = { offset ->
                        onTap(
                            offset.x,
                            offset.y,
                            size.width.toFloat(),
                            size.height.toFloat()
                        )
                    },
                    onLongPress = { offset ->
                        onLongPress(offset.x, offset.y)
                    }
                )
                } else Modifier
            )
    ) {
        val bitmap = pageBitmap
        if (bitmap != null && pageLayout != null) {
            val imageBitmap = remember(bitmapVersion) { bitmap.asImageBitmap() }
            val contentOffsetX = uiPanX
            val contentOffsetY = uiPanY
            Box(
                modifier = Modifier
                    .offset { IntOffset(contentOffsetX.toInt(), contentOffsetY.toInt()) }
                    .width(with(density) { contentWidthPx!!.toDp() })
                    .height(with(density) { contentHeightPx!!.toDp() })
                    .graphicsLayer(
                        scaleX = uiScale,
                        scaleY = uiScale,
                        transformOrigin = transformOrigin,
                        clip = true
                    )
            ) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    colorFilter = colorFilter,
                    modifier = Modifier.fillMaxSize()
                )
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val widthScale = if (pageLayout.displayWidthPx == 0f) 1f else size.width / pageLayout.displayWidthPx
                    val heightScale = if (pageLayout.displayHeightPx == 0f) 1f else size.height / pageLayout.displayHeightPx
                    tiles.forEach { tile ->
                        val image = tile.bitmap.asImageBitmap()
                        drawImage(
                            image = image,
                            dstOffset = IntOffset(
                                x = (tile.request.tileRect.leftPx * widthScale).toInt(),
                                y = (tile.request.tileRect.topPx * heightScale).toInt()
                            ),
                            dstSize = IntSize(
                                width = (tile.request.tileRect.widthPx * widthScale).toInt().coerceAtLeast(1),
                                height = (tile.request.tileRect.heightPx * heightScale).toInt().coerceAtLeast(1)
                            ),
                            colorFilter = colorFilter
                        )
                    }

                    if (selectionState.bounds?.pageIndex == pageIndex) {
                        val bounds = selectionState.bounds ?: return@Canvas
                        drawRect(
                            color = Color(0x6633B5E5),
                            topLeft = Offset(bounds.left * widthScale, bounds.top * heightScale),
                            size = Size(
                                width = ((bounds.right - bounds.left) * widthScale).coerceAtLeast(1f),
                                height = ((bounds.bottom - bounds.top) * heightScale).coerceAtLeast(1f)
                            )
                        )
                    }
                }
            }
        } else {
            Text(
                text = "Loading PDF page...",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 16.dp)
            )
        }
    }
}
