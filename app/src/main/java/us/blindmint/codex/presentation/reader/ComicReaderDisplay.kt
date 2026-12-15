/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.presentation.reader

import android.graphics.Bitmap
import android.util.Log
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.LinkedHashMap
import kotlin.math.max

private const val TAG = "ImageBasedReader"
private const val SLIDER_TAG = "CodexComicSlider"
private const val MAX_CACHED_PAGES = 50
private const val PREFETCH_PAGES = 5

/**
 * Non-blocking long-press detector.
 *
 * Observes pointer events via [PointerEventPass.Initial] without consuming them, so it never
 * interferes with concurrent gesture handlers (detectTransformGestures, detectTapGestures) or
 * parent scrollables (LazyColumn).  Fires [onLongPress] with the original down position when the
 * pointer has been held still for the system long-press timeout.
 */
private suspend fun PointerInputScope.detectLongPressNonBlocking(
    onLongPress: (position: Offset) -> Unit
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val startPos = down.position

        val cancelled = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis.toLong()) {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: return@withTimeoutOrNull true
                if (!change.pressed) return@withTimeoutOrNull true
                if ((change.position - startPos).getDistance() > viewConfiguration.touchSlop) {
                    return@withTimeoutOrNull true
                }
            }
            @Suppress("UNREACHABLE_CODE") true
        }

        if (cancelled == null) {
            onLongPress(startPos)
        }
    }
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

internal fun resolveComicTapTargetPage(
    currentPage: Int,
    totalPages: Int,
    isRtl: Boolean,
    isLeftTap: Boolean,
    invertHorizontal: Boolean = false
): Int? {
    if (totalPages <= 0) return null
    val effectiveLeftTap = if (invertHorizontal) !isLeftTap else isLeftTap
    val delta = when {
        effectiveLeftTap && isRtl -> 1
        effectiveLeftTap && !isRtl -> -1
        !effectiveLeftTap && isRtl -> -1
        else -> 1
    }
    return (currentPage + delta).takeIf { it in 0 until totalPages }
}

@OptIn(FlowPreview::class)
@Composable
fun ComicReaderDisplay(
    bookTitle: String,
    currentPage: Int,
    initialPage: Int = 0,
    onPageChanged: (Int) -> Unit,
    totalPages: Int,
    contentPadding: PaddingValues,
    backgroundColor: Color,
    readingDirection: String,
    readerMode: String,
    comicScaleType: Int,
    showMenu: Boolean,
    showPageIndicator: Boolean,
    listState: LazyListState,
    onLoadingComplete: () -> Unit,
    onScrollRestorationComplete: () -> Unit,
    onMenuToggle: () -> Unit,
    onPageSelected: (Int) -> Unit,
    loadPage: suspend (Int) -> ImageBitmap?,
    modifier: Modifier = Modifier,
    comicTapZone: Int = 0,
    comicInvertTaps: String = "NONE",
    onLongPress: ((pageIndex: Int, bitmapX: Float, bitmapY: Float) -> Unit)? = null,
    invertColors: Boolean = false
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val isRTL = readingDirection == "RTL"
    val isVertical = readingDirection == "VERTICAL" || readerMode == "WEBTOON"
    val tapNavigationEnabled = comicTapZone != 5
    val invertHorizontalTaps = comicInvertTaps == "HORIZONTAL" || comicInvertTaps == "BOTH"

    val contentScale = remember(comicScaleType) {
        when (comicScaleType) {
            1 -> ContentScale.Fit
            2 -> ContentScale.Crop
            3 -> ContentScale.FillWidth
            4 -> ContentScale.FillHeight
            5 -> ContentScale.None
            6 -> ContentScale.Fit
            else -> ContentScale.Fit
        }
    }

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

    val pagerState = rememberPagerState(
        initialPage = initialPage.coerceIn(0, maxOf(0, totalPages - 1)),
        pageCount = { maxOf(1, totalPages) }
    )

    val lazyListState = listState

    var verticalZoomScale by remember { mutableFloatStateOf(1f) }
    var verticalOffsetX by remember { mutableFloatStateOf(0f) }
    var verticalOffsetY by remember { mutableFloatStateOf(0f) }

    var storedLogicalPage by remember { mutableIntStateOf(initialPage.coerceAtLeast(0)) }
    var programmaticScrollTarget by remember { mutableIntStateOf(-1) }
    var isRestoringPagerScroll by remember { mutableStateOf(false) }
    val latestCurrentPage by rememberUpdatedState(currentPage)

    LaunchedEffect(currentPage) {
        storedLogicalPage = currentPage
    }

    LaunchedEffect(isVertical, totalPages) {
        if (totalPages > 0 && storedLogicalPage >= 0) {
            val targetPage = storedLogicalPage.coerceIn(0, totalPages - 1)
            if (isVertical) {
                val visibleItems = lazyListState.layoutInfo.visibleItemsInfo
                val firstVisibleIndex = visibleItems.firstOrNull()?.index
                val isAlreadyAtTop = firstVisibleIndex == targetPage
                if (!isAlreadyAtTop) {
                    programmaticScrollTarget = targetPage
                    lazyListState.scrollToItem(targetPage)
                    launch {
                        kotlinx.coroutines.delay(100)
                        programmaticScrollTarget = -1
                    }
                }
                if (lazyListState.isScrollInProgress) {
                    snapshotFlow { lazyListState.isScrollInProgress }.first { !it }
                }
            } else {
                if (pagerState.currentPage != targetPage) {
                    isRestoringPagerScroll = true
                    try {
                        pagerState.scrollToPage(targetPage)
                    } finally {
                        isRestoringPagerScroll = false
                    }
                }
                if (pagerState.isScrollInProgress) {
                    snapshotFlow { pagerState.isScrollInProgress }.first { !it }
                }
            }
            onScrollRestorationComplete()
        }
    }

    suspend fun prefetchPages(page: Int) {
        for (offset in -PREFETCH_PAGES..PREFETCH_PAGES) {
            val targetPage = page + offset
            if (targetPage in 0 until totalPages) {
                withContext(Dispatchers.IO) {
                    loadPage(targetPage)
                }
            }
        }
    }

    LaunchedEffect(pagerState, isVertical) {
        snapshotFlow { pagerState.currentPage to isRestoringPagerScroll }
            .debounce(50)
            .collect { (page, restoring) ->
                if (!isVertical && !restoring && totalPages > 0) {
                    if (page != latestCurrentPage) {
                        onPageChanged(page)
                    }
                    prefetchPages(page)
                }
            }
    }

    LaunchedEffect(lazyListState, isVertical) {
        snapshotFlow { 
            lazyListState.firstVisibleItemIndex to programmaticScrollTarget
        }
            .debounce(500)
            .collect { (pageIndex, scrollTarget) ->
                if (isVertical && totalPages > 0) {
                    if (scrollTarget == -1 || scrollTarget == pageIndex) {
                        Log.d(SLIDER_TAG, "[\u2190 snapshotFlow] emitting onPageChanged($pageIndex) pageIndex=$pageIndex scrollTarget=$scrollTarget")
                        if (pageIndex != latestCurrentPage) {
                            onPageChanged(pageIndex)
                        }
                        prefetchPages(pageIndex)
                    } else {
                        Log.d(SLIDER_TAG, "[\u2190 snapshotFlow] SKIPPED: pageIndex=$pageIndex scrollTarget=$scrollTarget")
                    }
                }
            }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor)
    ) {
        if (totalPages > 0) {
            LaunchedEffect(currentPage, totalPages, isVertical) {
                Log.d(SLIDER_TAG, "[\u2B06 LaunchedEffect] fired: currentPage=$currentPage, totalPages=$totalPages, isRTL=$isRTL, isVertical=$isVertical")
                if (currentPage in 0 until totalPages && totalPages > 0) {
                    val targetPage = currentPage

                    if (!isVertical) {
                        if (pagerState.currentPage != targetPage) {
                            Log.d(SLIDER_TAG, "[\u2B06 LaunchedEffect] PAGER scroll to $targetPage")
                            isRestoringPagerScroll = true
                            try {
                                pagerState.scrollToPage(targetPage)
                            } finally {
                                isRestoringPagerScroll = false
                            }
                        }
                    } else {
                        val visibleItems = lazyListState.layoutInfo.visibleItemsInfo
                        val firstVisibleIndex = visibleItems.firstOrNull()?.index
                        val lastMeasuredIndex = visibleItems.lastOrNull()?.index ?: -1
                        val isAlreadyAtTop = firstVisibleIndex == targetPage
                        Log.d(SLIDER_TAG, "[\u2B06 LaunchedEffect] VERTICAL: targetPage=$targetPage, firstVisibleIndex=$firstVisibleIndex, lastMeasuredIndex=$lastMeasuredIndex, isAlreadyAtTop=$isAlreadyAtTop")
                        if (!isAlreadyAtTop) {
                            programmaticScrollTarget = targetPage
                            if (lastMeasuredIndex in 0 until targetPage) {
                                Log.d(SLIDER_TAG, "[\u2B06 LaunchedEffect] VERTICAL: target not measured yet, pre-scrolling to $lastMeasuredIndex first")
                                lazyListState.scrollToItem(lastMeasuredIndex)
                                kotlinx.coroutines.delay(200)
                            }
                            val currentLastMeasured = lazyListState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                            Log.d(SLIDER_TAG, "[\u2B06 LaunchedEffect] VERTICAL: scrollToItem($targetPage) (lastMeasuredNow=$currentLastMeasured)")
                            lazyListState.scrollToItem(targetPage)
                            launch {
                                kotlinx.coroutines.delay(200)
                                programmaticScrollTarget = -1
                            }
                        } else {
                            Log.d(SLIDER_TAG, "[\u2B06 LaunchedEffect] VERTICAL: skipping scroll (already at top)")
                        }
                    }
                }
            }

            Box(modifier = Modifier.fillMaxSize()) {
                if (!isVertical) {
                    HorizontalPager(
                        state = pagerState,
                        reverseLayout = isRTL,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            top = (WindowInsets.displayCutout.asPaddingValues()
                                .calculateTopPadding())
                                .coerceAtLeast(18.dp),
                            bottom = (WindowInsets.displayCutout.asPaddingValues()
                                .calculateBottomPadding())
                                .coerceAtLeast(18.dp),
                        )
                    ) { logicalPage ->
                        var pageImage by remember(logicalPage) { mutableStateOf<ImageBitmap?>(null) }

                        LaunchedEffect(logicalPage) {
                            if (pageImage == null) {
                                withContext(Dispatchers.IO) {
                                    pageImage = loadPage(logicalPage)
                                }
                            }
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(
                                    showMenu,
                                    pagerState,
                                    isRTL,
                                    totalPages,
                                    tapNavigationEnabled,
                                    invertHorizontalTaps
                                ) {
                                    awaitEachGesture {
                                        val down = awaitFirstDown(requireUnconsumed = false)
                                        if (pagerState.isScrollInProgress) return@awaitEachGesture
                                        val startPos = down.position
                                        var upPos = startPos
                                        var upTime = down.uptimeMillis

                                        do {
                                            val event = awaitPointerEvent()
                                            val change = event.changes.firstOrNull() ?: break
                                            if (!change.pressed) {
                                                upPos = change.position
                                                upTime = change.uptimeMillis
                                            }
                                        } while (event.changes.any { it.pressed })

                                        val distance = (upPos - startPos).getDistance()
                                        val duration = upTime - down.uptimeMillis

                                        if (distance < viewConfiguration.touchSlop && duration < viewConfiguration.longPressTimeoutMillis) {
                                            val width = size.width.toFloat()
                                            val height = size.height.toFloat()
                                            val isCenterTap = upPos.x in (width * 0.2f)..(width * 0.8f) &&
                                                upPos.y in (height * 0.2f)..(height * 0.8f)
                                            if (showMenu) {
                                                if (isCenterTap) {
                                                    onMenuToggle()
                                                }
                                            } else {
                                                when {
                                                    tapNavigationEnabled && upPos.x < width * 0.2f -> {
                                                        resolveComicTapTargetPage(
                                                            currentPage = pagerState.currentPage,
                                                            totalPages = totalPages,
                                                            isRtl = isRTL,
                                                            isLeftTap = true,
                                                            invertHorizontal = invertHorizontalTaps
                                                        )?.let { target ->
                                                            scope.launch {
                                                                pagerState.animateScrollToPage(target)
                                                            }
                                                        }
                                                    }

                                                    tapNavigationEnabled && upPos.x > width * 0.8f -> {
                                                        resolveComicTapTargetPage(
                                                            currentPage = pagerState.currentPage,
                                                            totalPages = totalPages,
                                                            isRtl = isRTL,
                                                            isLeftTap = false,
                                                            invertHorizontal = invertHorizontalTaps
                                                        )?.let { target ->
                                                            scope.launch {
                                                                pagerState.animateScrollToPage(target)
                                                            }
                                                        }
                                                    }

                                                    isCenterTap -> onMenuToggle()
                                                }
                                            }
                                        }
                                    }
                                }
                                .pointerInput(onLongPress, logicalPage, pageImage) {
                                    if (onLongPress == null) return@pointerInput
                                    detectLongPressNonBlocking { startPos ->
                                        val bitmapW = pageImage?.width?.toFloat() ?: return@detectLongPressNonBlocking
                                        val bitmapH = pageImage?.height?.toFloat() ?: return@detectLongPressNonBlocking
                                        val containerW = size.width.toFloat()
                                        val containerH = size.height.toFloat()
                                        val bitmapAspect = bitmapW / bitmapH
                                        val containerAspect = containerW / containerH
                                        val fitScale: Float
                                        val imgOffsetX: Float
                                        val imgOffsetY: Float

                                        if (bitmapAspect > containerAspect) {
                                            fitScale = containerW / bitmapW
                                            imgOffsetX = 0f
                                            imgOffsetY = (containerH - bitmapH * fitScale) / 2f
                                        } else {
                                            fitScale = containerH / bitmapH
                                            imgOffsetX = (containerW - bitmapW * fitScale) / 2f
                                            imgOffsetY = 0f
                                        }

                                        val bitmapX = (startPos.x - imgOffsetX) / fitScale
                                        val bitmapY = (startPos.y - imgOffsetY) / fitScale

                                        if (bitmapX in 0f..bitmapW && bitmapY in 0f..bitmapH) {
                                            onLongPress(logicalPage, bitmapX, bitmapY)
                                        }
                                    }
                                }
                        ) {
                            if (pageImage != null) {
                                Image(
                                    bitmap = pageImage!!,
                                    contentDescription = null,
                                    contentScale = contentScale,
                                    colorFilter = imageColorFilter,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                }
                            }
                        }
                    }
                } else {
	                    Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(showMenu, lazyListState) {
                                    detectCenterTapNonConsuming {
                                        if (!lazyListState.isScrollInProgress) {
                                            onMenuToggle()
                                        }
                                    }
                                }
                        ) {
	                        LazyColumn(
	                            state = lazyListState,
	                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                top = 0.dp,
                                bottom = if (isVertical) 0.dp else (WindowInsets.displayCutout.asPaddingValues()
                                    .calculateBottomPadding())
                                    .coerceAtLeast(18.dp),
                            )
                        ) {
                            itemsIndexed(
                                (0 until totalPages).toList(),
                                key = { _, page -> page }
                            ) { _, logicalPage ->
                                var pageImage by remember(logicalPage) { mutableStateOf<ImageBitmap?>(null) }

                                LaunchedEffect(logicalPage) {
                                    withContext(Dispatchers.IO) {
                                        pageImage = loadPage(logicalPage)
                                    }
                                }

                                if (pageImage != null) {
                                    val webtoonContentScale = if (contentScale == ContentScale.Fit) ContentScale.FillWidth else contentScale
	                                    Box(
	                                        modifier = Modifier
	                                            .fillMaxWidth()
	                                            .pointerInput(onLongPress, logicalPage, pageImage) {
	                                                if (onLongPress == null) return@pointerInput
	                                                detectLongPressNonBlocking { startPos ->
                                                    val bitmapW = pageImage?.width?.toFloat() ?: return@detectLongPressNonBlocking
                                                    val bitmapH = pageImage?.height?.toFloat() ?: return@detectLongPressNonBlocking
                                                    val containerW = size.width.toFloat()
                                                    val fitScale = containerW / bitmapW
                                                    val bitmapX = startPos.x / fitScale
                                                    val bitmapY = startPos.y / fitScale
                                                    if (bitmapX in 0f..bitmapW && bitmapY in 0f..bitmapH) {
                                                        onLongPress(logicalPage, bitmapX, bitmapY)
                                                    }
                                                }
                                            }
                                    ) {
                                        Image(
                                            bitmap = pageImage!!,
                                            contentDescription = null,
                                            contentScale = webtoonContentScale,
                                            colorFilter = imageColorFilter,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .graphicsLayer(
                                                    scaleX = verticalZoomScale,
                                                    scaleY = verticalZoomScale,
                                                    translationX = verticalOffsetX,
                                                    translationY = verticalOffsetY
                                                )
                                        )
                                    }
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(1200.dp)
                                            .padding(vertical = 16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (showPageIndicator && totalPages > 0) {
                PageIndicator(
                    currentPage = currentPage,
                    totalPages = totalPages,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
            }
        }
    }
}
