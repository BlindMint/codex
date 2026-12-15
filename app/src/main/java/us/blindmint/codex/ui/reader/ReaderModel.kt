/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.reader

import android.app.SearchManager
import android.content.Intent
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.snapshotFlow
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import us.blindmint.codex.R
import us.blindmint.codex.domain.dictionary.DictionarySource
import us.blindmint.codex.domain.reader.Checkpoint
import us.blindmint.codex.domain.reader.ReaderText
import us.blindmint.codex.domain.reader.ReaderText.Chapter
import us.blindmint.codex.domain.reader.SearchResult
import us.blindmint.codex.domain.ui.UIText
import us.blindmint.codex.domain.use_case.book.GetBookById
import us.blindmint.codex.domain.use_case.book.GetText
import us.blindmint.codex.domain.use_case.book.UpdateBook
import us.blindmint.codex.domain.repository.BookRepository
import us.blindmint.codex.data.util.BookFileAvailability
import us.blindmint.codex.domain.use_case.bookmark.GetBookmarksByBookId
import us.blindmint.codex.domain.use_case.bookmark.InsertBookmark
import us.blindmint.codex.domain.use_case.bookmark.DeleteBookmark
import us.blindmint.codex.domain.use_case.bookmark.DeleteBookmarksByBookId
import us.blindmint.codex.domain.use_case.history.GetLatestHistory
import us.blindmint.codex.presentation.core.util.coerceAndPreventNaN
import us.blindmint.codex.presentation.core.util.launchActivity
import us.blindmint.codex.presentation.core.util.setBrightness
import us.blindmint.codex.presentation.core.util.showToast
import us.blindmint.codex.ui.history.HistoryScreen
import us.blindmint.codex.ui.library.LibraryScreen
import java.net.URLEncoder
import javax.inject.Inject
import kotlin.math.roundToInt

private const val READER = "READER, MODEL"

@HiltViewModel
class ReaderModel @Inject constructor(
    private val getBookById: GetBookById,
    private val updateBook: UpdateBook,
    private val getText: GetText,
    private val getLatestHistory: GetLatestHistory,
    private val getBookmarksByBookId: GetBookmarksByBookId,
    private val insertBookmark: InsertBookmark,
    private val deleteBookmark: DeleteBookmark,
    private val deleteBookmarksByBookId: DeleteBookmarksByBookId,
    private val bookRepository: BookRepository,
    private val bookFileAvailability: BookFileAvailability
) : ViewModel() {

    private val mutex = Mutex()

    private val _state = MutableStateFlow(ReaderState())
    val state = _state.asStateFlow()

    private var eventJob = SupervisorJob()
    private var resetJob: Job? = null

    // Flag to prevent resetScreen() from resetting state when init() is about to run.
    // When transitioning between ReaderScreens, DisposableEffect.onDispose calls resetScreen()
    // on the old screen and LaunchedEffect calls init() on the new screen. These race on
    // different threads (Main vs IO) and resetScreen can corrupt state mid-init.
    @Volatile
    private var isInitializing = false

    private var scrollJob: Job? = null
    private var comicProgressSaveJob: Job? = null
    private var progressJob: Job? = null
    private var searchJob: Job? = null
    private var activeListState: LazyListState? = null

    private fun currentListState(): LazyListState = activeListState ?: _state.value.listState

    private fun computeCumulativeChars(text: List<ReaderText>): Pair<List<Int>, Int> {
        val cumulativeChars = text.scan(0) { acc, readerText ->
            acc + when (readerText) {
                is ReaderText.Text -> readerText.line.text.length
                else -> 0
            }
        }
        val totalChars = cumulativeChars.lastOrNull() ?: 0
        return cumulativeChars to totalChars
    }

    private fun resolveInitialScrollPosition(
        book: us.blindmint.codex.domain.library.book.Book,
        textSize: Int
    ): Pair<Int, Int> {
        if (textSize <= 0) return 0 to 0
        val lastIndex = textSize - 1
        return if (book.scrollIndex > 0 || book.scrollOffset > 0) {
            book.scrollIndex.coerceIn(0, lastIndex) to book.scrollOffset.coerceAtLeast(0)
        } else if (book.progress > 0f) {
            (book.progress * lastIndex).toInt().coerceIn(0, lastIndex) to 0
        } else {
            0 to 0
        }
    }

    fun onEvent(event: ReaderEvent) {
        viewModelScope.launch(eventJob + Dispatchers.Main) {
            when (event) {
                is ReaderEvent.OnLoadText -> {
                    // Capture book id on Main before dispatching to IO to avoid
                    // race with resetScreen() which can reset state between dispatch
                    val currentBookId = _state.value.book.id
                    launch(Dispatchers.IO) {
                        val text = getText.execute(currentBookId)
                        yield()

                        if (text.isEmpty()) {
                            _state.update {
                                it.copy(
                                    isLoading = false,
                                    errorMessage = UIText.StringResource(R.string.error_could_not_get_text)
                                )
                            }
                            systemBarsVisibility(show = true, activity = event.activity)
                            return@launch
                        }

                        systemBarsVisibility(
                            show = !event.fullscreenMode,
                            activity = event.activity
                        )

                        val lastOpened = getLatestHistory.execute(currentBookId)?.time
                        yield()

                        // Invalidate word cache when new text is loaded
                        invalidateWordCache()

                        val (cumulativeChars, totalChars) = computeCumulativeChars(text)

                        _state.update {
                            it.copy(
                                showMenu = false,
                                book = it.book.copy(
                                    lastOpened = lastOpened
                                ),
                                text = text,
                                totalChars = totalChars,
                                cumulativeChars = cumulativeChars
                            )
                        }

                        yield()

                        // Read the book from state immediately after the update above,
                        // before any yield that could allow resetScreen to corrupt it
                        val bookForUpdate = _state.value.book
                        updateBook.execute(bookForUpdate)

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        launch {
                            val listState = currentListState()
                            snapshotFlow {
                                listState.layoutInfo.totalItemsCount
                            }.first { it > 0 }

                            val currentBook = _state.value.book
                            val (finalScrollIndex, finalScrollOffset) = resolveInitialScrollPosition(
                                book = currentBook,
                                textSize = _state.value.text.size
                            )

                            listState.requestScrollToItem(
                                finalScrollIndex,
                                finalScrollOffset
                            )
                            updateChapter(index = finalScrollIndex)

                            // Wait briefly for scroll layout before hiding loading
                            delay(200)

                            _state.update {
                                it.copy(
                                    isLoading = false,
                                    isScrollRestorationComplete = true,
                                    errorMessage = null
                                )
                            }

                            // Load bookmarks for the current book
                            launch(Dispatchers.IO) {
                                val bookmarks = getBookmarksByBookId.execute(currentBookId)
                                _state.update {
                                    it.copy(bookmarks = bookmarks)
                                }
                            }
                        }
                    }
                }

                is ReaderEvent.OnMenuVisibility -> {
                    launch {
                        if (_state.value.lockMenu) return@launch

                        yield()

                        systemBarsVisibility(
                            show = event.show || !event.fullscreenMode,
                            activity = event.activity
                        )
                        _state.update {
                            it.copy(
                                showMenu = event.show,
                                showSearch = event.show && it.searchBarPersistent,
                                checkpoint = currentListState().run {
                                    if (!event.show || !event.saveCheckpoint) return@run it.checkpoint

                                    Checkpoint(firstVisibleItemIndex, firstVisibleItemScrollOffset)
                                }
                            )
                        }
                    }
                }

                is ReaderEvent.OnChangeProgress -> {
                    launch(Dispatchers.IO) {
                        val currentBook = _state.value.book
                        _state.update {
                            it.copy(
                                book = it.book.copy(
                                    progress = event.progress,
                                    scrollIndex = event.firstVisibleItemIndex,
                                    scrollOffset = event.firstVisibleItemOffset
                                )
                            )
                        }

                        bookRepository.updateNormalReaderProgress(
                            bookId = currentBook.id,
                            scrollIndex = event.firstVisibleItemIndex,
                            scrollOffset = event.firstVisibleItemOffset,
                            progress = event.progress
                        )
                    }
                }

                is ReaderEvent.OnScrollToChapter -> {
                    launch {
                        _state.value.apply {
                            val chapterIndex = text.indexOf(event.chapter).takeIf { it != -1 }
                            if (chapterIndex == null) {
                                return@launch
                            }

                            currentListState().requestScrollToItem(chapterIndex)
                            updateChapter(index = chapterIndex)
                            onEvent(
                                ReaderEvent.OnChangeProgress(
                                    progress = calculateWordBasedProgress(chapterIndex),
                                    firstVisibleItemIndex = chapterIndex,
                                    firstVisibleItemOffset = 0
                                )
                            )
                        }
                    }
                }

                is ReaderEvent.OnScrollToBookmark -> {
                    launch {
                        _state.value.apply {
                            currentListState().requestScrollToItem(
                                event.scrollIndex,
                                event.scrollOffset
                            )
                            updateChapter(index = event.scrollIndex)
                            onEvent(
                                ReaderEvent.OnChangeProgress(
                                    progress = calculateWordBasedProgress(event.scrollIndex),
                                    firstVisibleItemIndex = event.scrollIndex,
                                    firstVisibleItemOffset = event.scrollOffset
                                )
                            )
                        }
                    }
                }

                is ReaderEvent.OnScroll -> {
                    _state.update {
                        it.copy(
                            book = it.book.copy(
                                progress = event.progress
                            )
                        )
                    }
                    scrollJob?.cancel()
                    scrollJob = launch {
                        if (!event.commit) {
                            delay(150)
                        }
                        yield()

                        val scrollTo = wordProgressToTextIndex(event.progress)
                        currentListState().requestScrollToItem(scrollTo)
                        updateChapter(scrollTo)

                        if (event.commit) {
                            val currentBook = _state.value.book
                            _state.update {
                                it.copy(
                                    book = it.book.copy(
                                        progress = event.progress,
                                        scrollIndex = scrollTo,
                                        scrollOffset = 0
                                    )
                                )
                            }
                            withContext(Dispatchers.IO) {
                                bookRepository.updateNormalReaderProgress(
                                    bookId = currentBook.id,
                                    scrollIndex = scrollTo,
                                    scrollOffset = 0,
                                    progress = event.progress
                                )
                            }
                        }
                    }
                }

                is ReaderEvent.OnRestoreCheckpoint -> {
                    launch {
                        _state.value.apply {
                            currentListState().requestScrollToItem(
                                checkpoint.index,
                                checkpoint.offset
                            )

                            updateChapter(checkpoint.index)
                            onEvent(
                                ReaderEvent.OnChangeProgress(
                                    progress = calculateWordBasedProgress(checkpoint.index),
                                    firstVisibleItemIndex = checkpoint.index,
                                    firstVisibleItemOffset = checkpoint.offset,
                                )
                            )
                        }
                    }
                }

                is ReaderEvent.OnLeave -> {
                    launch {
                        yield()

                        progressJob?.cancel()
                        progressJob = null
                        scrollJob?.cancel()
                        scrollJob = null
                        comicProgressSaveJob?.cancel()
                        comicProgressSaveJob = null

                        _state.update {
                            it.copy(
                                lockMenu = true
                            )
                        }

                        // Save position for text books, recomputing current progress from live scroll position
                        currentListState().apply {
                            if (
                                !_state.value.book.isPageBased &&
                                !_state.value.isLoading &&
                                layoutInfo.totalItemsCount >= 1 &&
                                _state.value.text.isNotEmpty() &&
                                _state.value.errorMessage == null
                            ) {
                                val currentBook = _state.value.book
                                val rawIndex = firstVisibleItemIndex
                                val scrollOffset = firstVisibleItemScrollOffset
                                val snappedIndex = findNearestParagraphStart(rawIndex)
                                val rawProgress = calculateWordBasedProgress(snappedIndex)
                                val isAtEnd = !canScrollForward && rawProgress > 0.9f
                                val currentProgress = if (isAtEnd) 1f else rawProgress

                                _state.update {
                                    it.copy(
                                        book = it.book.copy(
                                            progress = currentProgress,
                                            scrollIndex = snappedIndex,
                                            scrollOffset = scrollOffset
                                        )
                                    )
                                }

                                withContext(NonCancellable + Dispatchers.IO) {
                                    bookRepository.updateNormalReaderProgress(
                                        bookId = currentBook.id,
                                        scrollIndex = snappedIndex,
                                        scrollOffset = scrollOffset,
                                        progress = currentProgress
                                    )
                                }
                            }
                        }

                        // Save position for page-based books (comics and PDFs)
                        if (_state.value.book.isPageBased && !_state.value.isLoading && _state.value.isScrollRestorationComplete) {
                            val currentBook = _state.value.book
                            val totalComicPages = _state.value.totalComicPages
                            val currentComicPage = _state.value.currentComicPage

                            val newProgress = if (totalComicPages > 0) {
                                (currentComicPage + 1).toFloat() / totalComicPages
                            } else 0f

                            _state.update {
                                it.copy(
                                    book = it.book.copy(
                                        currentPage = currentComicPage,
                                        lastPageRead = currentComicPage,
                                        progress = newProgress
                                    )
                                )
                            }

                            withContext(NonCancellable + Dispatchers.IO) {
                                bookRepository.updateComicPdfProgress(
                                    bookId = currentBook.id,
                                    lastPageRead = currentComicPage,
                                    progress = newProgress
                                )
                            }
                        }

                        WindowCompat.getInsetsController(
                            event.activity.window,
                            event.activity.window.decorView
                        ).show(WindowInsetsCompat.Type.systemBars())
                        event.activity.setBrightness(brightness = null)

                        event.navigate()
                    }
                }

                is ReaderEvent.OnOpenTranslator -> {
                    launch {
                        val translatorIntent = Intent()
                        val browserIntent = Intent()

                        translatorIntent.type = "text/plain"
                        translatorIntent.action = Intent.ACTION_PROCESS_TEXT
                        browserIntent.action = Intent.ACTION_WEB_SEARCH

                        translatorIntent.putExtra(
                            Intent.EXTRA_PROCESS_TEXT,
                            event.textToTranslate
                        )
                        translatorIntent.putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                        browserIntent.putExtra(
                            SearchManager.QUERY,
                            "translate: ${event.textToTranslate.trim()}"
                        )

                        yield()

                        translatorIntent.launchActivity(
                            activity = event.activity,
                            createChooser = !event.translateWholeParagraph,
                            success = {
                                return@launch
                            }
                        )
                        browserIntent.launchActivity(
                            activity = event.activity,
                            success = {
                                return@launch
                            }
                        )

                        withContext(Dispatchers.Main) {
                            event.activity.getString(R.string.error_no_translator)
                                .showToast(context = event.activity, longToast = false)
                        }
                    }
                }

                is ReaderEvent.OnOpenShareApp -> {
                    launch {
                        val shareIntent = Intent()

                        shareIntent.action = Intent.ACTION_SEND
                        shareIntent.type = "text/plain"
                        shareIntent.putExtra(
                            Intent.EXTRA_SUBJECT,
                            event.activity.getString(R.string.app_name)
                        )
                        shareIntent.putExtra(
                            Intent.EXTRA_TEXT,
                            event.textToShare.trim()
                        )

                        yield()

                        shareIntent.launchActivity(
                            activity = event.activity,
                            createChooser = true,
                            success = {
                                return@launch
                            }
                        )

                        withContext(Dispatchers.Main) {
                            event.activity.getString(R.string.error_no_share_app)
                                .showToast(context = event.activity, longToast = false)
                        }
                    }
                }

                is ReaderEvent.OnOpenWebBrowser -> {
                    launch {
                        val browserIntent = Intent()

                        browserIntent.action = Intent.ACTION_WEB_SEARCH
                        browserIntent.putExtra(
                            SearchManager.QUERY,
                            event.textToSearch
                        )

                        yield()

                        browserIntent.launchActivity(
                            activity = event.activity,
                            success = {
                                return@launch
                            }
                        )

                        withContext(Dispatchers.Main) {
                            event.activity.getString(R.string.error_no_browser)
                                .showToast(context = event.activity, longToast = false)
                        }
                    }
                }

                is ReaderEvent.OnOpenDictionary -> {
                    launch {
                        val word = event.textToDefine.trim()
                        val encodedWord = URLEncoder.encode(word, "UTF-8")

                        // Try system dictionary app first if SYSTEM_DEFAULT is selected
                        if (event.dictionarySource == DictionarySource.SYSTEM_DEFAULT) {
                            val dictionaryIntent = Intent().apply {
                                type = "text/plain"
                                action = Intent.ACTION_PROCESS_TEXT
                                putExtra(Intent.EXTRA_PROCESS_TEXT, word)
                                putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                            }

                            yield()

                            dictionaryIntent.launchActivity(
                                activity = event.activity,
                                createChooser = true,
                                success = {
                                    return@launch
                                }
                            )

                            // Fallback to OneLook if no dictionary app found
                            val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                                data = "https://www.onelook.com/?w=$encodedWord".toUri()
                            }
                            fallbackIntent.launchActivity(
                                activity = event.activity,
                                success = {
                                    return@launch
                                }
                            )
                        } else {
                            // Use the selected web dictionary source
                            val urlTemplate = when (event.dictionarySource) {
                                DictionarySource.ONELOOK -> "https://www.onelook.com/?w=%s"
                                DictionarySource.WIKTIONARY -> "https://en.wiktionary.org/wiki/%s"
                                DictionarySource.GOOGLE_DEFINE -> "https://www.google.com/search?q=define+%s"
                                DictionarySource.MERRIAM_WEBSTER -> "https://www.merriam-webster.com/dictionary/%s"
                                DictionarySource.CUSTOM -> event.customDictionaryUrl.ifBlank { "https://www.onelook.com/?w=%s" }
                                else -> "https://www.onelook.com/?w=%s"
                            }

                            val url = urlTemplate.replace("%s", encodedWord)
                            val browserIntent = Intent(Intent.ACTION_VIEW).apply {
                                data = url.toUri()
                            }

                            yield()

                            browserIntent.launchActivity(
                                activity = event.activity,
                                success = {
                                    return@launch
                                }
                            )
                        }

                        withContext(Dispatchers.Main) {
                            event.activity.getString(R.string.error_no_dictionary)
                                .showToast(context = event.activity, longToast = false)
                        }
                    }
                }

                is ReaderEvent.OnShowSettingsBottomSheet -> {
                    _state.update {
                        it.copy(
                            bottomSheet = ReaderScreen.SETTINGS_BOTTOM_SHEET,
                            drawer = null,
                            showComicSettingsInMenu = event.showComicSettings
                        )
                    }
                }

                is ReaderEvent.OnDismissBottomSheet -> {
                    _state.update {
                        it.copy(
                            bottomSheet = null
                        )
                    }
                }

                // Text Selection Bottom Sheet Events
                is ReaderEvent.OnTextSelected -> {
                    val context = us.blindmint.codex.domain.reader.TextSelectionContext.fromSelection(
                        selectedText = event.selectedText,
                        paragraphText = event.paragraphText.ifEmpty { event.selectedText }
                    )
                    _state.update {
                        it.copy(
                            textSelectionContext = context,
                            bottomSheet = null,
                            drawer = null
                        )
                    }
                }

                is ReaderEvent.OnDismissTextSelection -> {
                    _state.update {
                        it.copy(
                            textSelectionContext = null
                        )
                    }
                }

                is ReaderEvent.OnExpandSelection -> {
                    _state.value.textSelectionContext?.let { currentContext ->
                        val expandedContext = currentContext.expandSelection(event.expandLeading)
                        _state.update {
                            it.copy(textSelectionContext = expandedContext)
                        }
                    }
                }

                is ReaderEvent.OnCopySelection -> {
                    val clipboardManager = android.content.ClipboardManager::class.java
                    // Copy is handled directly in the UI since we need context
                }

                is ReaderEvent.OnBookmarkSelection -> {
                    val listState = currentListState()
                    val scrollIndex = listState.firstVisibleItemIndex
                    val scrollOffset = listState.firstVisibleItemScrollOffset
                    val bookId = _state.value.book.id
                    val selectedText = _state.value.textSelectionContext?.selectedText.orEmpty()
                    val customName = event.customName
                    launch(Dispatchers.IO) {
                        val currentBookmark = us.blindmint.codex.domain.bookmark.Bookmark(
                            bookId = bookId,
                            scrollIndex = scrollIndex,
                            scrollOffset = scrollOffset,
                            timestamp = System.currentTimeMillis(),
                            selectedText = selectedText,
                            customName = customName,
                            pageNumber = scrollIndex
                        )
                        insertBookmark.execute(currentBookmark)

                        // Reload bookmarks to update the list
                        val bookmarks = getBookmarksByBookId.execute(bookId)
                        _state.update {
                            it.copy(
                                bookmarks = bookmarks,
                                textSelectionContext = null,  // Clear text selection after creating bookmark
                                drawer = "bookmarks_drawer"  // Auto-open bookmarks panel
                            )
                        }
                    }
                }

                is ReaderEvent.OnWebSearch -> {
                    launch {
                        val url = event.engine.buildUrl(event.query)
                        if (event.openInApp) {
                            _state.update {
                                it.copy(
                                    webViewUrl = url,
                                    textSelectionContext = null
                                )
                            }
                        } else {
                            _state.update {
                                it.copy(textSelectionContext = null)
                            }
                            val browserIntent = Intent(Intent.ACTION_VIEW).apply {
                                data = url.toUri()
                            }
                            browserIntent.launchActivity(
                                activity = event.activity,
                                success = { return@launch }
                            )
                            withContext(Dispatchers.Main) {
                                event.activity.getString(R.string.error_no_browser)
                                    .showToast(context = event.activity, longToast = false)
                            }
                        }
                    }
                }

                is ReaderEvent.OnDictionaryLookup -> {
                    launch {
                        val url = event.dictionary.buildUrl(event.word)
                        if (event.openInApp) {
                            _state.update {
                                it.copy(
                                    webViewUrl = url,
                                    textSelectionContext = null
                                )
                            }
                        } else {
                            _state.update {
                                it.copy(textSelectionContext = null)
                            }
                            val browserIntent = Intent(Intent.ACTION_VIEW).apply {
                                data = url.toUri()
                            }
                            browserIntent.launchActivity(
                                activity = event.activity,
                                success = { return@launch }
                            )
                            withContext(Dispatchers.Main) {
                                event.activity.getString(R.string.error_no_browser)
                                    .showToast(context = event.activity, longToast = false)
                            }
                        }
                    }
                }

                is ReaderEvent.OnOpenInAppWebView -> {
                    _state.update {
                        it.copy(
                            webViewUrl = event.url,
                            textSelectionContext = null
                        )
                    }
                }

                is ReaderEvent.OnDismissWebView -> {
                    _state.update {
                        it.copy(webViewUrl = null)
                    }
                }

                is ReaderEvent.OnShowChaptersDrawer -> {
                    _state.update {
                        it.copy(
                            drawer = ReaderScreen.CHAPTERS_DRAWER,
                            bottomSheet = null
                        )
                    }
                }

                is ReaderEvent.OnShowBookmarksDrawer -> {
                    _state.update {
                        it.copy(
                            drawer = ReaderScreen.CHAPTERS_DRAWER, // Now combined with chapters
                            bottomSheet = null
                        )
                    }
                }



                is ReaderEvent.OnDismissDrawer -> {
                    _state.update {
                        it.copy(
                            drawer = null
                        )
                    }
                }

                is ReaderEvent.OnShowSearch -> {
                    _state.update {
                        it.copy(
                            showSearch = true,
                            showMenu = true,
                            searchBarPersistent = true
                        )
                    }
                }

                is ReaderEvent.OnHideSearch -> {
                    searchJob?.cancel()
                    searchJob = null
                    _state.update {
                        it.copy(
                            showSearch = false,
                            searchBarPersistent = false,
                            searchQuery = "",
                            searchResults = emptyList(),
                            currentSearchResultIndex = -1
                        )
                    }
                }

                is ReaderEvent.OnSearchQueryChange -> {
                    // Update query immediately on main thread to keep text field responsive
                    _state.update {
                        it.copy(searchQuery = event.query)
                    }

                    searchJob?.cancel()
                    searchJob = launch(Dispatchers.Default) {
                        val results = if (event.query.isBlank()) {
                            emptyList()
                        } else {
                            delay(150)
                            ensureActive()
                            searchInText(event.query)
                        }

                        ensureActive()
                        if (_state.value.searchQuery != event.query) return@launch

                        _state.update {
                            it.copy(
                                searchResults = results,
                                currentSearchResultIndex = if (results.isNotEmpty()) 0 else -1
                            )
                        }

                        if (results.isNotEmpty()) {
                            withContext(Dispatchers.Main) {
                                scrollToSearchResult(0)
                            }
                        }
                    }
                }

                is ReaderEvent.OnNextSearchResult -> {
                    launch {
                        val results = _state.value.searchResults
                        val currentIndex = _state.value.currentSearchResultIndex
                        if (results.isEmpty()) return@launch

                        val nextIndex = (currentIndex + 1) % results.size
                        _state.update {
                            it.copy(currentSearchResultIndex = nextIndex)
                        }
                        scrollToSearchResult(nextIndex)
                    }
                }

                is ReaderEvent.OnPrevSearchResult -> {
                    launch {
                        val results = _state.value.searchResults
                        val currentIndex = _state.value.currentSearchResultIndex
                        if (results.isEmpty()) return@launch

                        val prevIndex = if (currentIndex <= 0) results.lastIndex else currentIndex - 1
                        _state.update {
                            it.copy(currentSearchResultIndex = prevIndex)
                        }
                        scrollToSearchResult(prevIndex)
                    }
                }

                is ReaderEvent.OnScrollToSearchResult -> {
                    launch {
                        val results = _state.value.searchResults
                        if (event.resultIndex in results.indices) {
                            _state.update {
                                it.copy(currentSearchResultIndex = event.resultIndex)
                            }
                            scrollToSearchResult(event.resultIndex)
                        }
                    }
                }

                is ReaderEvent.OnShowSearchPersistent -> {
                    _state.update {
                        it.copy(
                            showSearch = true,
                            searchBarPersistent = true,
                            showMenu = true
                        )
                    }
                }

                is ReaderEvent.OnHideSearchPersistent -> {
                    _state.update {
                        it.copy(
                            showSearch = false,
                            searchBarPersistent = false
                        )
                    }
                }

                is ReaderEvent.OnComicLoadingComplete -> {
                    // Comic/PDF content loaded, but wait for scroll restoration to complete
                    // before hiding loading animation - handled by OnComicScrollRestorationComplete
                }

                is ReaderEvent.OnComicScrollRestorationComplete -> {
                    // Only hide loading after scroll to saved position is complete
                    // Also enable database saves for page changes now that initial scroll is done
                    android.util.Log.d("ComicPageChanged", "OnComicScrollRestorationComplete received - enabling database saves")
                    _state.update {
                        it.copy(
                            isLoading = false,
                            isScrollRestorationComplete = true,
                            isComicScrollRestorationComplete = true,
                            errorMessage = null
                        )
                    }
                }

                is ReaderEvent.OnComicTotalPagesLoaded -> {
                    _state.update {
                        val clampedPage = if (event.totalPages > 0) {
                            it.currentComicPage.coerceIn(0, event.totalPages - 1)
                        } else {
                            it.currentComicPage
                        }
                        val progress = if (event.totalPages > 0) {
                            (clampedPage + 1).toFloat() / event.totalPages
                        } else {
                            it.book.progress
                        }
                        it.copy(
                            totalComicPages = event.totalPages,
                            currentComicPage = clampedPage,
                            book = if (it.book.isPageBased && clampedPage != it.currentComicPage) {
                                it.book.copy(
                                    currentPage = clampedPage,
                                    lastPageRead = clampedPage,
                                    progress = progress
                                )
                            } else {
                                it.book
                            }
                        )
                    }
                }

                is ReaderEvent.OnComicPageChanged -> {
                    android.util.Log.d("ComicBug", "[M4] OnComicPageChanged RECEIVED: event.currentPage=${event.currentPage}, isComicScrollRestorationComplete=${_state.value.isComicScrollRestorationComplete}")
                    launch(Dispatchers.IO) {
                        val scrollRestorationComplete = _state.value.isComicScrollRestorationComplete

                        android.util.Log.d("ComicBug", "[M5] OnComicPageChanged handling: event.currentPage=${event.currentPage}, scrollRestorationComplete=$scrollRestorationComplete")

                        if (!scrollRestorationComplete) {
                            android.util.Log.d("ComicBug", "[M5] IGNORING - scroll restoration not complete")
                            return@launch
                        }

                        val currentBook = _state.value.book
                        val totalComicPages = _state.value.totalComicPages
                        val newProgress = if (totalComicPages > 0) {
                            (event.currentPage + 1).toFloat() / totalComicPages
                        } else 0f

                        android.util.Log.d("ComicBug", "[M6] Updating state: currentComicPage=${event.currentPage}")
                        _state.update {
                            it.copy(
                                currentComicPage = event.currentPage,
                                book = it.book.copy(
                                    currentPage = event.currentPage,
                                    lastPageRead = event.currentPage,
                                    progress = newProgress
                                )
                            )
                        }

                        comicProgressSaveJob?.cancel()
                        comicProgressSaveJob = viewModelScope.launch(Dispatchers.IO) {
                            delay(500)
                            android.util.Log.d("ComicBug", "[M7] Debounced save to DB: lastPageRead=${event.currentPage}")
                            bookRepository.updateComicPdfProgress(
                                bookId = currentBook.id,
                                lastPageRead = event.currentPage,
                                progress = newProgress
                            )
                        }
                    }
                }

                is ReaderEvent.OnComicPageSelected -> {
                    android.util.Log.d("ComicBug", "[M1] OnComicPageSelected RECEIVED: event.page=${event.page}")
                    android.util.Log.d("ComicBug", "[M1] currentComicPage was=${_state.value.currentComicPage}, totalComicPages=${_state.value.totalComicPages}")
                    launch(Dispatchers.IO) {
                        val currentBook = _state.value.book
                        val totalComicPages = _state.value.totalComicPages
                        android.util.Log.d("ComicBug", "[M2] OnComicPageSelected handling: page=${event.page}, totalComicPages=$totalComicPages")
                        _state.update {
                            android.util.Log.d("ComicBug", "[M2] Updating state: currentComicPage=${event.page}, book.currentPage=${event.page}")
                            it.copy(
                                currentComicPage = event.page,
                                book = it.book.copy(
                                    currentPage = event.page,
                                    lastPageRead = event.page,
                                    progress = if (totalComicPages > 0) {
                                        (event.page + 1).toFloat() / totalComicPages
                                    } else 0f
                                )
                            )
                        }

                        val newProgress = if (totalComicPages > 0) {
                            (event.page + 1).toFloat() / totalComicPages
                        } else 0f

                        android.util.Log.d("ComicBug", "[M3] Saving to database: bookId=${currentBook.id}, lastPageRead=${event.page}, progress=$newProgress")
                        bookRepository.updateComicPdfProgress(
                            bookId = currentBook.id,
                            lastPageRead = event.page,
                            progress = newProgress
                        )
                        android.util.Log.d("ComicBug", "[M3] Database save complete")
                    }
                }

                is ReaderEvent.OnToggleInverseColor -> {
                    _state.update {
                        it.copy(isInverseColorEnabled = !it.isInverseColorEnabled)
                    }
                }

            }
        }
    }

    fun init(
        bookId: Int,
        fullscreenMode: Boolean,
        activity: ComponentActivity,
        navigateBack: () -> Unit,
        skipTextLoading: Boolean = false,
        reuseExistingText: Boolean = false
    ) {
        // Set flag before launching to prevent resetScreen() from corrupting state.
        // This is set on Main (from LaunchedEffect) before the IO coroutine dispatches,
        // and resetScreen checks it on Main after yield(), so ordering is guaranteed.
        isInitializing = true

        viewModelScope.launch(Dispatchers.IO) {
            try {
            // Cancel any pending reset immediately, before the async getBookById call.
            resetJob?.cancel()

            val book = getBookById.execute(bookId)

            if (book == null) {
                navigateBack()
                return@launch
            }

            if (!bookFileAvailability.isAvailable(book)) {
                _state.update {
                    ReaderState(
                        book = book,
                        isLoading = false,
                        isFileMissing = true
                    )
                }
                systemBarsVisibility(show = true, activity = activity)
                return@launch
            }

            // If reusing existing text, don't reset the ViewModel state
            if (!reuseExistingText) {
                progressJob?.cancel()
                progressJob = null
                scrollJob?.cancel()
                scrollJob = null
                searchJob?.cancel()
                searchJob = null
                comicProgressSaveJob?.cancel()
                comicProgressSaveJob = null
                eventJob.cancel()
                resetJob?.cancel()
                eventJob.join()
                resetJob?.join()
                eventJob = SupervisorJob()
            }

            // Skip text loading for page-based formats (comics and PDFs)
            if (!book.isPageBased) {
                val hasExistingText = _state.value.text.isNotEmpty() && _state.value.book.id == bookId

                if (hasExistingText) {
                    // Reuse existing text but update book (for fresh progress from database)
                    _state.update {
                        it.copy(
                            book = book,  // Always use fresh book from database (includes latest progress)
                            isLoading = false // Already loaded
                        )
                    }
                } else {
                    // Fresh initialization - defer exact bounds clamping until text loads
                    val (initialScrollIndex, initialScrollOffset) = if (book.scrollIndex > 0 || book.scrollOffset > 0) {
                        Pair(book.scrollIndex, book.scrollOffset.coerceAtLeast(0))
                    } else {
                        Pair(-1, 0)
                    }

                    _state.update {
                        ReaderState(
                            book = book,
                            initialScrollIndex = initialScrollIndex,
                            initialScrollOffset = initialScrollOffset
                        )
                    }

                    if (skipTextLoading) {
                        onEvent(
                            ReaderEvent.OnLoadText(
                                activity = activity,
                                fullscreenMode = fullscreenMode
                            )
                        )
                    } else {
                        // Load text directly under eventJob so resetScreen()/new init() cancels it cleanly
                        viewModelScope.launch(eventJob + Dispatchers.IO) {
                            val text = try {
                                getText.execute(bookId)
                            } catch (e: Exception) {
                                Log.e("READER", "Failed to load text for book $bookId", e)
                                emptyList<us.blindmint.codex.domain.reader.ReaderText>()
                            }

                            yield()

                            if (text.isEmpty()) {
                                _state.update {
                                    it.copy(
                                        isLoading = false,
                                        errorMessage = UIText.StringResource(R.string.error_could_not_get_text)
                                    )
                                }
                                systemBarsVisibility(show = true, activity = activity)
                                return@launch
                            }

                            systemBarsVisibility(
                                show = !fullscreenMode,
                                activity = activity
                            )

                            val lastOpened = getLatestHistory.execute(bookId)?.time
                            yield()

                            invalidateWordCache()
                            val (cumulativeChars, totalChars) = computeCumulativeChars(text)
                            val (finalInitialScrollIndex, finalInitialScrollOffset) = resolveInitialScrollPosition(
                                book = book,
                                textSize = text.size
                            )

                            _state.update {
                                it.copy(
                                    showMenu = false,
                                    book = it.book.copy(
                                        lastOpened = lastOpened
                                    ),
                                    text = text,
                                    totalChars = totalChars,
                                    cumulativeChars = cumulativeChars,
                                    isLoading = false,
                                    isScrollRestorationComplete = true,
                                    errorMessage = null,
                                    initialScrollIndex = finalInitialScrollIndex,
                                    initialScrollOffset = finalInitialScrollOffset
                                )
                            }

                            yield()

                            // Use captured book with lastOpened instead of _state.value.book,
                            // which can be corrupted by a concurrent resetScreen()
                            updateBook.execute(book.copy(lastOpened = lastOpened))

                            LibraryScreen.refreshListChannel.trySend(0)
                            HistoryScreen.refreshListChannel.trySend(0)

                            // Load bookmarks for the current book
                            launch(Dispatchers.IO) {
                                val bookmarks = getBookmarksByBookId.execute(bookId)
                                _state.update {
                                    it.copy(bookmarks = bookmarks)
                                }
                            }
                        }
                    }
                }
            } else {
                // For comics, keep loading state until comic pages are loaded
                systemBarsVisibility(
                    show = !fullscreenMode,
                    activity = activity
                )

                val lastOpened = getLatestHistory.execute(book.id)

                val effectivePageCount = book.pageCount ?: Int.MAX_VALUE
                val resumePage = book.lastPageRead.coerceIn(0, effectivePageCount)

                Log.d("ComicResume", "Loading comic: ${book.title}")
                Log.d("ComicResume", "  book.lastPageRead: ${book.lastPageRead}")
                Log.d("ComicResume", "  book.pageCount: ${book.pageCount}")
                Log.d("ComicResume", "  effectivePageCount: $effectivePageCount")
                Log.d("ComicResume", "  resumePage (coerced): $resumePage")

                _state.update {
                    ReaderState(
                        book = book.copy(
                            lastOpened = lastOpened?.time
                        ),
                        currentComicPage = resumePage,
                        showMenu = false,
                        isLoading = true,
                        isComicScrollRestorationComplete = false  // Will be set to true after initial scroll
                    )
                }
 
                updateBook.execute(book)
                LibraryScreen.refreshListChannel.trySend(0)
                HistoryScreen.refreshListChannel.trySend(0)
            }
            } finally {
                isInitializing = false
            }
        }
    }

    @OptIn(FlowPreview::class)
    fun updateProgress(listState: LazyListState) {
        activeListState = listState
        progressJob?.cancel()
        progressJob = null

        if (_state.value.isFileMissing) return
        // Skip if book is not loaded yet (empty/default book object)
        if (_state.value.book.id == -1 || _state.value.book.title.isBlank()) {
            Log.d("ReaderProgress", "Skipping progress update - book not loaded yet")
            return
        }

        // Skip progress tracking for page-based formats (comics, PDFs) - they have their own tracking
        if (_state.value.book.isPageBased) {
            return
        }

        progressJob = viewModelScope.launch(Dispatchers.Main) {
            snapshotFlow {
                listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
            }.distinctUntilChanged().debounce(300).collectLatest { (index, offset) ->
                // Skip if book is not loaded or is page-based (comics/PDFs have their own tracking)
                val currentBook = _state.value.book
                if (currentBook.id == -1 || currentBook.title.isBlank() || currentBook.isPageBased) {
                    return@collectLatest
                }

                // Snap to nearest paragraph start and calculate word-based progress for speed reader compatibility
                val snappedIndex = findNearestParagraphStart(index)

                // Check if user has scrolled to the very end of the book
                // If can't scroll forward, we're at the end - set progress to 100%
                // Guard: only snap to 100% if word-based progress is already past 90%
                // to avoid falsely showing 100% when the list hasn't been laid out yet
                val rawProgress = calculateWordBasedProgress(snappedIndex)
                val isAtEnd = !listState.canScrollForward && rawProgress > 0.9f
                val wordBasedProgress = if (isAtEnd) {
                    1f
                } else {
                    rawProgress
                }

                if (
                    wordBasedProgress == currentBook.progress &&
                    snappedIndex == currentBook.scrollIndex &&
                    offset == currentBook.scrollOffset
                ) {
                    return@collectLatest
                }
                val (currentChapter, currentChapterProgress) = calculateCurrentChapter(snappedIndex)

                Log.i(
                    READER,
                    "Changed progress|currentChapter: $wordBasedProgress; ${currentChapter?.title}"
                )

                _state.update {
                    it.copy(
                        book = it.book.copy(
                            progress = wordBasedProgress,
                            scrollIndex = snappedIndex,
                            scrollOffset = offset
                        ),
                        currentChapter = currentChapter,
                        currentChapterProgress = currentChapterProgress
                    )
                }

                withContext(Dispatchers.IO) {
                    bookRepository.updateNormalReaderProgress(
                        bookId = currentBook.id,
                        scrollIndex = snappedIndex,
                        scrollOffset = offset,
                        progress = wordBasedProgress
                    )
                }
            }
        }
    }

    fun findChapterIndexAndLength(index: Int): Pair<Int, Int> {
        return findCurrentChapter(index)?.let { chapter ->
            _state.value.text.run {
                val startIndex = indexOf(chapter).coerceIn(0, lastIndex)
                val endIndex = (indexOfFirst {
                    it is Chapter && indexOf(it) > startIndex
                }.takeIf { it != -1 }) ?: (lastIndex + 1)

                val currentIndexInChapter = (index - startIndex).coerceAtLeast(1)
                val chapterLength = endIndex - (startIndex + 1)
                currentIndexInChapter to chapterLength
            }
        } ?: (-1 to -1)
    }

    fun updateChapter(index: Int) {
        viewModelScope.launch {
            val (currentChapter, currentChapterProgress) = calculateCurrentChapter(index)
            _state.update {
                Log.i(
                    READER,
                    "Changed currentChapter|currentChapterProgress:" +
                            " ${currentChapter?.title}($currentChapterProgress)"
                )
                it.copy(
                    currentChapter = currentChapter,
                    currentChapterProgress = currentChapterProgress
                )
            }
        }
    }

    private fun calculateCurrentChapter(index: Int): Pair<Chapter?, Float> {
        val currentChapter = findCurrentChapter(index)
        val currentChapterProgress = currentChapter?.let { chapter ->
            _state.value.text.run {
                val startIndex = indexOf(chapter).coerceIn(0, lastIndex)
                val endIndex = (indexOfFirst {
                    it is Chapter && indexOf(it) > startIndex
                }.takeIf { it != -1 }) ?: (lastIndex + 1)

                val currentIndexInChapter = (index - startIndex).coerceAtLeast(1)
                val chapterLength = endIndex - (startIndex + 1)
                (currentIndexInChapter / chapterLength.toFloat())
            }
        }.coerceAndPreventNaN()

        return currentChapter to currentChapterProgress
    }

    private fun findCurrentChapter(index: Int): Chapter? {
        return try {
            for (textIndex in index downTo 0) {
                val readerText = _state.value.text.getOrNull(textIndex) ?: break
                if (readerText is Chapter) {
                    return readerText
                }
            }
            null
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    private fun calculateProgress(firstVisibleItemIndex: Int? = null): Float {
        return _state.value.run {
            if (
                isLoading ||
                listState.layoutInfo.totalItemsCount == 0 ||
                text.isEmpty() ||
                errorMessage != null
            ) {
                return book.progress
            }

            if ((firstVisibleItemIndex ?: listState.firstVisibleItemIndex) == 0) {
                return 0f
            }

            val lastVisibleItemIndex = listState.layoutInfo.visibleItemsInfo.last().index
            if (lastVisibleItemIndex >= text.lastIndex) {
                return 1f
            }

            return@run (firstVisibleItemIndex ?: listState.firstVisibleItemIndex)
                .div(text.lastIndex.toFloat())
                .coerceAndPreventNaN()
        }
    }

    // Count words without allocating intermediate lists
    private fun countWords(text: String): Int {
        if (text.isBlank()) return 0
        var count = 0
        var inWord = false
        for (char in text) {
            if (char.isWhitespace()) {
                inWord = false
            } else if (!inWord) {
                count++
                inWord = true
            }
        }
        return count
    }

    // Cache for word-based progress calculation - computed once when text loads
    private var cachedTotalWords: Int? = null
    private var cachedWordCounts: List<Int>? = null

    private fun invalidateWordCache() {
        cachedTotalWords = null
        cachedWordCounts = null
    }

    // Calculate word-based progress for speed reader compatibility
    private fun calculateWordBasedProgress(textItemIndex: Int): Float {
        val text = _state.value.text
        if (text.isEmpty()) return 0f

        // Build cache if not available
        if (cachedTotalWords == null || cachedWordCounts == null) {
            val wordCounts = mutableListOf<Int>()
            var runningTotal = 0
            for (readerText in text) {
                val wordCount = when (readerText) {
                    is ReaderText.Text -> countWords(readerText.line.text)
                    else -> 0
                }
                runningTotal += wordCount
                wordCounts.add(runningTotal)
            }
            cachedWordCounts = wordCounts
            cachedTotalWords = runningTotal
        }

        val totalWords = cachedTotalWords ?: return 0f
        if (totalWords == 0) return 0f

        // Use cached cumulative word counts for O(1) lookup
        val safeIndex = textItemIndex.coerceIn(0, text.lastIndex)
        val wordCount = cachedWordCounts?.getOrNull(safeIndex) ?: 0

        return wordCount.toFloat() / totalWords.toFloat()
    }

    // Inverse of calculateWordBasedProgress: maps a word-based progress fraction to a text item index.
    // Uses binary search on the cached cumulative word counts for O(log n) lookup.
    private fun wordProgressToTextIndex(progress: Float): Int {
        val text = _state.value.text
        if (text.isEmpty()) return 0

        // Ensure cache is built
        calculateWordBasedProgress(0)

        val totalWords = cachedTotalWords ?: return 0
        val wordCounts = cachedWordCounts ?: return 0
        if (totalWords == 0) return 0

        val targetWords = (progress * totalWords).toInt()

        // Binary search for the first index whose cumulative word count >= targetWords
        var low = 0
        var high = wordCounts.lastIndex
        while (low < high) {
            val mid = (low + high) / 2
            if (wordCounts[mid] < targetWords) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return low.coerceIn(0, text.lastIndex)
    }

    // Find the nearest paragraph start before the given index
    private fun findNearestParagraphStart(targetIndex: Int): Int {
        if (targetIndex <= 0) return targetIndex

        // Look backwards through text items to find a paragraph boundary
        // A paragraph boundary is typically a transition from one text item to another
        // We'll go back up to 3 text items to find a suitable paragraph start
        val searchStartItem = maxOf(0, targetIndex - 3)

        for (itemIndex in targetIndex downTo searchStartItem) {
            val textItem = _state.value.text.getOrNull(itemIndex)
            if (textItem is ReaderText.Text) {
                // Return the index of this text item (paragraph start)
                return itemIndex
            }
        }

        // If no paragraph boundary found, return the original target index
        return targetIndex
    }

    private suspend fun systemBarsVisibility(
        show: Boolean,
        activity: ComponentActivity
    ) {
        withContext(Dispatchers.Main) {
            WindowCompat.getInsetsController(
                activity.window,
                activity.window.decorView
            ).apply {
                systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (show) show(WindowInsetsCompat.Type.systemBars())
                else hide(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    private suspend fun searchInText(query: String): List<SearchResult> {
        val results = mutableListOf<SearchResult>()
        val queryLower = query.lowercase()
        val items = _state.value.text

        items.forEachIndexed { index, readerText ->
            if (index and 63 == 0) yield()
            val text = when (readerText) {
                is ReaderText.Text -> readerText.line.text
                is Chapter -> readerText.title
                else -> null
            }

            if (text != null && text.lowercase().contains(queryLower)) {
                // Find the matched text with context
                val (matchedText, beforeContext, afterContext) = extractContext(text, queryLower)
                results.add(SearchResult(
                    textIndex = index,
                    fullText = text,
                    matchedText = matchedText,
                    beforeContext = beforeContext,
                    afterContext = afterContext
                ))
            }
        }

        return results
    }

    private fun extractContext(text: String, queryLower: String): Triple<String, String, String> {
        val textLower = text.lowercase()
        val queryIndex = textLower.indexOf(queryLower)
        if (queryIndex == -1) return Triple(text, "", "")

        // Extract matched text (the actual query match)
        val matchedText = text.substring(
            queryIndex,
            (queryIndex + queryLower.length).coerceAtMost(text.length)
        )

        // Calculate context - aim for about 20-30 characters before and after
        val beforeStart = (queryIndex - 25).coerceAtLeast(0)
        val beforeContext = text.substring(beforeStart, queryIndex).trimStart()

        val afterEnd = (queryIndex + queryLower.length + 25).coerceAtMost(text.length)
        val afterContext = text.substring(queryIndex + queryLower.length, afterEnd).trimEnd()

        return Triple(matchedText, beforeContext, afterContext)
    }

    private suspend fun scrollToSearchResult(resultIndex: Int) {
        val results = _state.value.searchResults
        if (resultIndex !in results.indices) return

        val result = results[resultIndex]
        currentListState().requestScrollToItem(result.textIndex)
        updateChapter(result.textIndex)
    }

    fun resetScreen() {
        resetJob = viewModelScope.launch(Dispatchers.Main) {
            progressJob?.cancel()
            progressJob = null
            scrollJob?.cancel()
            scrollJob = null
            searchJob?.cancel()
            searchJob = null
            comicProgressSaveJob?.cancel()
            comicProgressSaveJob = null
            eventJob.cancel()
            eventJob = SupervisorJob()

            yield()
            // Skip the state reset if init() is in progress or about to run.
            // This prevents corrupting state during reader-to-reader transitions.
            if (isInitializing) {
                return@launch
            }
            activeListState = null
            // Silently update library so progress indicators reflect the last session
            // without showing the pull-to-refresh spinner animation
            LibraryScreen.silentRefreshChannel.trySend(Unit)
            HistoryScreen.refreshListChannel.trySend(0)
            invalidateWordCache()
            _state.update { ReaderState() }
        }
    }

    fun deleteBookmarkItem(bookmark: us.blindmint.codex.domain.bookmark.Bookmark) {
        viewModelScope.launch(Dispatchers.IO) {
            deleteBookmark.execute(bookmark)

            // Reload bookmarks to update the list
            val bookmarks = getBookmarksByBookId.execute(_state.value.book.id)
            _state.update {
                it.copy(bookmarks = bookmarks)
            }
        }
    }

    fun clearAllBookmarks() {
        viewModelScope.launch(Dispatchers.IO) {
            deleteBookmarksByBookId.execute(_state.value.book.id)

            // Clear bookmarks list in UI
            _state.update {
                it.copy(bookmarks = emptyList())
            }
        }
    }

    private suspend inline fun <T> MutableStateFlow<T>.update(function: (T) -> T) {
        mutex.withLock {
            yield()
            this.value = function(this.value)
        }
    }
}
