/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.presentation.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.collection.LruCache
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.blindmint.codex.data.parser.comic.ArchiveReader
import us.blindmint.codex.data.util.CachedFileFactory
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.presentation.core.util.LocalActivity
import us.blindmint.codex.presentation.core.components.common.StyledText
import us.blindmint.codex.ui.main.MainModel
import kotlin.math.min

private const val COMIC_LOAD_TIMEOUT_MS = 30_000L
private const val MAX_COMIC_CACHE_KB = 96 * 1024 // 96 MiB
private const val MIN_COMIC_CACHE_KB = 16 * 1024 // 16 MiB
private const val MAX_DECODE_DIMENSION_PX = 2560

private fun computeComicSampleSize(width: Int, height: Int, maxDim: Int): Int {
    if (width <= 0 || height <= 0) return 1
    var sampleSize = 1
    while (width / sampleSize > maxDim || height / sampleSize > maxDim) {
        sampleSize *= 2
    }
    return sampleSize
}

@Composable
fun ComicReaderLayout(
    book: Book,
    currentPage: Int,
    initialPage: Int = 0,
    onPageChanged: (Int) -> Unit,
    contentPadding: PaddingValues,
    backgroundColor: Color,
    fontColor: Color,
    comicReadingDirection: String,
    comicReaderMode: String,
    comicTapZone: Int,
    comicInvertTaps: String,
    comicScaleType: Int,
    comicProgressBar: Boolean,
    comicProgressBarPadding: Int,
    comicProgressBarAlignment: us.blindmint.codex.domain.util.HorizontalAlignment,
    comicProgressBarFontSize: Int,
    comicProgressCount: us.blindmint.codex.domain.reader.ReaderProgressCount,
    modifier: Modifier = Modifier,
    showMenu: Boolean = false,
    showPageIndicator: Boolean = true,
    onLoadingComplete: () -> Unit = {},
    onScrollRestorationComplete: () -> Unit = {},
    onMenuToggle: () -> Unit = {},
    onTotalPagesLoaded: (Int) -> Unit = {},
    onPageSelected: (Int) -> Unit = {},
    invertColors: Boolean = false
) {
    val context = LocalContext.current
    val mainModel = hiltViewModel<MainModel>()
    val scope = rememberCoroutineScope()

    var archiveHandle by remember { mutableStateOf<ArchiveReader.ArchiveHandle?>(null) }
    var totalPages by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    val loadedPages = remember(book.id) {
        val heapEighthKb = (Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt()
        val budgetKb = heapEighthKb.coerceIn(MIN_COMIC_CACHE_KB, MAX_COMIC_CACHE_KB)
        object : LruCache<Int, Pair<ImageBitmap, Int>>(budgetKb) {
            override fun sizeOf(key: Int, value: Pair<ImageBitmap, Int>): Int = value.second
        }
    }

    val loadMutex = remember { Mutex() }
    val listState = rememberLazyListState()

    suspend fun loadPage(pageIndex: Int): ImageBitmap? {
        loadedPages.get(pageIndex)?.first?.let { return it }

        return loadMutex.withLock {
            loadedPages.get(pageIndex)?.first?.let { return@withLock it }

            try {
                archiveHandle?.let { archive ->
                    if (pageIndex in 0 until archive.entries.size) {
                        val entry = archive.entries[pageIndex]
                        val bytes = archive.getInputStream(entry)?.use { it.readBytes() }
                            ?: return@withLock null

                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)

                        val options = BitmapFactory.Options().apply {
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                            inSampleSize = computeComicSampleSize(
                                bounds.outWidth,
                                bounds.outHeight,
                                MAX_DECODE_DIMENSION_PX
                            )
                        }
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                        if (bitmap != null) {
                            val imageBitmap = bitmap.asImageBitmap()
                            val sizeKb = (bitmap.allocationByteCount / 1024).coerceAtLeast(1)
                            loadedPages.put(pageIndex, imageBitmap to sizeKb)
                            return@withLock imageBitmap
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w("CodexComic", "Failed to load page $pageIndex: ${e.message}", e)
            }

            null
        }
    }

    LaunchedEffect(book.id) {
        isLoading = true
        errorMessage = null
        loadedPages.evictAll()
        archiveHandle?.close()
        archiveHandle = null
        totalPages = 0

        var archive: ArchiveReader.ArchiveHandle? = null
        try {
            withTimeout(COMIC_LOAD_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    val cachedFile = CachedFileFactory.fromBook(context, book)
                    if (cachedFile == null) {
                        errorMessage = "Failed to access comic file"
                        return@withContext
                    }

                    val archiveReader = ArchiveReader()
                    val opened = archiveReader.openArchive(cachedFile)
                    archive = opened

                    archiveHandle = opened
                    totalPages = opened.entries.size
                    onTotalPagesLoaded(opened.entries.size)

                    val startPage = initialPage.coerceIn(0, maxOf(0, opened.entries.size - 1))
                    for (i in startPage until min(startPage + 3, opened.entries.size)) {
                        loadPage(i)
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            errorMessage = "Loading timed out"
            archive?.close()
            if (archiveHandle === archive) archiveHandle = null
        } catch (e: kotlinx.coroutines.CancellationException) {
            archive?.close()
            if (archiveHandle === archive) archiveHandle = null
            throw e
        } catch (e: Exception) {
            errorMessage = "Failed to load comic: ${e.message}"
            archive?.close()
            if (archiveHandle === archive) archiveHandle = null
        } finally {
            isLoading = false
            onLoadingComplete()
        }
    }

    DisposableEffect(book.id) {
        onDispose {
            archiveHandle?.close()
            archiveHandle = null
            loadedPages.evictAll()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(backgroundColor)
    ) {
        if (isLoading) {
            Box(modifier = Modifier.fillMaxSize())
        } else if (errorMessage != null) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = errorMessage!!,
                    color = fontColor,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else if (totalPages > 0) {
            ComicReaderDisplay(
                bookTitle = book.title,
                currentPage = currentPage,
                initialPage = initialPage,
                onPageChanged = onPageChanged,
                totalPages = totalPages,
                contentPadding = contentPadding,
                backgroundColor = backgroundColor,
                readingDirection = comicReadingDirection,
                readerMode = comicReaderMode,
                comicScaleType = comicScaleType,
                comicTapZone = comicTapZone,
                comicInvertTaps = comicInvertTaps,
                showMenu = showMenu,
                showPageIndicator = showPageIndicator,
                listState = listState,
                onLoadingComplete = onLoadingComplete,
                onScrollRestorationComplete = onScrollRestorationComplete,
                onMenuToggle = onMenuToggle,
                onPageSelected = onPageSelected,
                loadPage = { pageIndex -> loadPage(pageIndex) },
                invertColors = invertColors
            )
        }
    }
}

@Composable
fun ComicProgressBar(
    currentPage: Int,
    totalPages: Int,
    modifier: Modifier = Modifier
) {
    if (totalPages > 0) {
        val percentage = ((currentPage + 1).toFloat() / totalPages * 100).toInt()
        val progressText = "$percentage% (${currentPage + 1}/$totalPages)"

        Box(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            StyledText(
                text = progressText,
                style = MaterialTheme.typography.labelSmall.copy(
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                ),
                maxLines = 1
            )
        }
    }
}