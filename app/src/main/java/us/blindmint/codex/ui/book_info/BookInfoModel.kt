/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.book_info

import android.database.sqlite.SQLiteConstraintException
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import us.blindmint.codex.R
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.domain.library.category.Category
import us.blindmint.codex.data.repository.OpdsRefreshRepository
import us.blindmint.codex.domain.repository.BookRepository
import us.blindmint.codex.domain.repository.HistoryRepository
import us.blindmint.codex.domain.repository.OpdsRepository
import us.blindmint.codex.presentation.core.util.showToast
import us.blindmint.codex.ui.browse.BrowseScreen
import us.blindmint.codex.ui.history.HistoryScreen
import us.blindmint.codex.ui.library.LibraryScreen
import javax.inject.Inject

@HiltViewModel
class BookInfoModel @Inject constructor(
    private val bookRepository: BookRepository,
    private val historyRepository: HistoryRepository,
    private val opdsRefreshRepository: OpdsRefreshRepository,
    private val opdsRepository: OpdsRepository
) : ViewModel() {

    private val mutex = Mutex()

    private val _state = MutableStateFlow(BookInfoState())
    val state = _state.asStateFlow()

    private var eventJob = SupervisorJob()
    private var resetJob: Job? = null

    fun onEvent(event: BookInfoEvent) {
        viewModelScope.launch(eventJob + Dispatchers.Main) {
            when (event) {
                is BookInfoEvent.OnShowDetailsBottomSheet -> {
                    _state.update {
                        it.copy(
                            bottomSheet = BookInfoScreen.DETAILS_BOTTOM_SHEET
                        )
                    }
                }

                is BookInfoEvent.OnDismissBottomSheet -> {
                    _state.update {
                        it.copy(
                            bottomSheet = null
                        )
                    }
                }

                is BookInfoEvent.OnShowTitleDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.TITLE_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionTitleDialog -> {
                    launch {
                        _state.update {
                            it.copy(
                                book = it.book.copy(
                                    title = event.title
                                )
                            )
                        }
                        bookRepository.updateBook(_state.value.book)

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.title_changed)
                                .showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnShowAuthorDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.AUTHOR_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionAuthorDialog -> {
                    launch {
                        val authorString = (event.author as? us.blindmint.codex.domain.ui.UIText.StringValue)?.value
                            ?: if (event.author is us.blindmint.codex.domain.ui.UIText.StringResource) "" else ""
                        _state.update {
                            it.copy(
                                book = it.book.copy(
                                    authors = if (authorString.isNotEmpty()) listOf(authorString) else emptyList()
                                )
                            )
                        }
                        bookRepository.updateBook(_state.value.book)

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.author_changed)
                                .showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnShowDescriptionDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.DESCRIPTION_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionDescriptionDialog -> {
                    launch {
                        _state.update {
                            it.copy(
                                book = it.book.copy(
                                    description = event.description
                                )
                            )
                        }
                        bookRepository.updateBook(_state.value.book)

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.description_changed)
                                .showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnShowPathDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.PATH_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionPathDialog -> {
                    launch(Dispatchers.IO) {
                        val currentBook = _state.value.book
                        val existing = bookRepository.getBookByFilePath(event.path)
                        if (existing != null && existing.id != currentBook.id) {
                            withContext(Dispatchers.Main) {
                                "Another book already uses this file path"
                                    .showToast(context = event.context)
                            }
                            return@launch
                        }

                        val updatedBook = currentBook.copy(filePath = event.path)
                        try {
                            bookRepository.updateBook(updatedBook)
                        } catch (e: SQLiteConstraintException) {
                            Log.w("BookInfoModel", "File path conflict for ${event.path}", e)
                            withContext(Dispatchers.Main) {
                                "Another book already uses this file path"
                                    .showToast(context = event.context)
                            }
                            return@launch
                        } catch (e: Exception) {
                            Log.e("BookInfoModel", "Failed to update file path", e)
                            withContext(Dispatchers.Main) {
                                "Failed to update file path"
                                    .showToast(context = event.context)
                            }
                            return@launch
                        }

                        _state.update {
                            it.copy(
                                book = updatedBook,
                                editedBook = it.editedBook?.copy(filePath = event.path),
                                dialog = null
                            )
                        }

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.path_changed)
                                .showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnShowDeleteDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.DELETE_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnShowResetProgressDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.RESET_PROGRESS_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionDeleteDialog -> {
                    launch {
                        _state.update {
                            it.copy(
                                dialog = null,
                                bottomSheet = null
                            )
                        }

                        bookRepository.deleteBooks(listOf(_state.value.book))

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)
                        BrowseScreen.refreshListChannel.trySend(Unit)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.book_deleted)
                                .showToast(context = event.context)
                        }

                        event.navigateBack()
                    }
                }

                is BookInfoEvent.OnActionResetProgressDialog -> {
                    launch {
                        _state.update {
                            it.copy(
                                dialog = null
                            )
                        }
                        onEvent(BookInfoEvent.OnResetReadingProgress(event.context))
                    }
                }

                is BookInfoEvent.OnShowMoveDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.MOVE_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionMoveDialog -> {
                    launch {
                        _state.update {
                            it.copy(
                                dialog = null,
                                bottomSheet = null
                            )
                        }

                        _state.update {
                            it.copy(
                                book = it.book.copy(
                                    category = event.category
                                )
                            )
                        }
                        bookRepository.updateBook(_state.value.book)

                        LibraryScreen.refreshListChannel.trySend(0)
                        LibraryScreen.scrollToPageCompositionChannel.trySend(
                            Category.entries.dropLastWhile {
                                it != event.category
                            }.size - 1
                        )
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.book_moved)
                                .showToast(context = event.context)
                        }

                        event.navigateToLibrary()
                    }
                }

                is BookInfoEvent.OnClearProgressHistory -> {
                    launch(Dispatchers.IO) {
                        bookRepository.deleteProgressHistory(_state.value.book)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.progress_history_cleared)
                                .showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnResetReadingProgress -> {
                    launch(Dispatchers.IO) {
                        val updatedBook = applyProgressReset(
                            book = _state.value.book,
                            resetNormalReading = true,
                            resetSpeedReading = true
                        )
                        bookRepository.updateBook(updatedBook)
                        _state.update {
                            it.copy(
                                book = updatedBook,
                                dialog = null
                            )
                        }

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.reading_progress_reset).showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnActionResetReadingProgress -> {
                    launch(Dispatchers.IO) {
                        val finalBook = applyProgressReset(
                            book = _state.value.book,
                            resetNormalReading = event.resetNormalReading,
                            resetSpeedReading = event.resetSpeedReading
                        )

                        bookRepository.updateBook(finalBook)
                        _state.update {
                            it.copy(
                                book = finalBook,
                                dialog = null
                            )
                        }

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.reading_progress_reset).showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnDismissDialog -> {
                    _state.update {
                        it.copy(
                            dialog = null
                        )
                    }
                }

                is BookInfoEvent.OnShowTagsDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.TAGS_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionTagsDialog -> {
                    launch(Dispatchers.IO) {
                        val updatedBook = _state.value.book.copy(tags = event.tags)
                        bookRepository.updateBook(updatedBook)
                        _state.update {
                            it.copy(
                                book = updatedBook,
                                editedBook = it.editedBook?.copy(tags = event.tags)
                            )
                        }

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            "Tags updated".showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnResetTags -> {
                    withContext(Dispatchers.Main) {
                        event.context.getString(R.string.reset_no_original)
                            .showToast(context = event.context)
                    }
                }

                is BookInfoEvent.OnShowSeriesDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.SERIES_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionSeriesDialog -> {
                    launch(Dispatchers.IO) {
                        val updatedBook = _state.value.book.copy(series = event.series)
                        bookRepository.updateBook(updatedBook)
                        _state.update {
                            it.copy(
                                book = updatedBook,
                                editedBook = it.editedBook?.copy(series = event.series)
                            )
                        }

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            "Series updated".showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnResetSeries -> {
                    withContext(Dispatchers.Main) {
                        event.context.getString(R.string.reset_no_original)
                            .showToast(context = event.context)
                    }
                }

                is BookInfoEvent.OnShowLanguagesDialog -> {
                    _state.update {
                        it.copy(
                            dialog = BookInfoScreen.LANGUAGES_DIALOG
                        )
                    }
                }

                is BookInfoEvent.OnActionLanguagesDialog -> {
                    launch(Dispatchers.IO) {
                        val updatedBook = _state.value.book.copy(languages = event.languages)
                        bookRepository.updateBook(updatedBook)
                        _state.update {
                            it.copy(
                                book = updatedBook,
                                editedBook = it.editedBook?.copy(languages = event.languages)
                            )
                        }

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)

                        withContext(Dispatchers.Main) {
                            "Languages updated".showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnResetLanguages -> {
                    withContext(Dispatchers.Main) {
                        event.context.getString(R.string.reset_no_original)
                            .showToast(context = event.context)
                    }
                }

                is BookInfoEvent.OnRefreshMetadataFromOpds -> {
                    launch(Dispatchers.IO) {
                        val currentBook = _state.value.book
                        if (currentBook.opdsSourceUrl == null) {
                            withContext(Dispatchers.Main) {
                                "This book has no OPDS source".showToast(context = event.context)
                            }
                            return@launch
                        }

                        try {
                            val refreshedBook = opdsRefreshRepository.refreshBookMetadata(currentBook) { uuid, isbn ->
                                // Find OPDS entry by UUID or ISBN from the book's OPDS source
                                try {
                                    val feed = opdsRepository.fetchFeed(currentBook.opdsSourceUrl!!)
                                    feed.entries.firstOrNull { entry ->
                                        (uuid != null && entry.id == uuid) ||
                                        (isbn != null && entry.identifiers.any { it == isbn })
                                    }
                                } catch (e: Exception) {
                                    null
                                }
                            }
                            if (refreshedBook != null) {
                                _state.update {
                                    it.copy(book = refreshedBook)
                                }
                                bookRepository.updateBook(refreshedBook)
                            }

                            LibraryScreen.refreshListChannel.trySend(0)
                            HistoryScreen.refreshListChannel.trySend(0)

                            withContext(Dispatchers.Main) {
                                "Metadata refreshed from OPDS".showToast(context = event.context)
                            }
                        } catch (e: Exception) {
                            withContext(Dispatchers.Main) {
                                "Failed to refresh metadata: ${e.message}".showToast(context = event.context)
                            }
                        }
                    }
                }

                is BookInfoEvent.OnToggleFavorite -> {
                    launch(Dispatchers.IO) {
                        val currentBook = _state.value.book
                        val updatedBook = currentBook.copy(isFavorite = !currentBook.isFavorite)
                        bookRepository.updateBook(updatedBook)
                        _state.update {
                            it.copy(
                                book = updatedBook,
                                editedBook = it.editedBook?.copy(isFavorite = updatedBook.isFavorite)
                            )
                        }
                        LibraryScreen.refreshListChannel.trySend(0)
                    }
                }

                is BookInfoEvent.OnUpdateEditedBook -> {
                    _state.update {
                        it.copy(
                            editedBook = event.updatedBook
                        )
                    }
                }

                is BookInfoEvent.OnConfirmSaveChanges -> {
                    launch(Dispatchers.IO) {
                        val draft = _state.value.editedBook ?: return@launch
                        val latest = bookRepository.getBooksById(listOf(_state.value.book.id)).firstOrNull()
                            ?: _state.value.book
                        // Merge only editable metadata fields onto the latest book so category,
                        // favorite status, cover, and reading progress are never clobbered.
                        val bookToSave = mergeEditedMetadata(latest = latest, draft = draft)
                        bookRepository.updateBook(bookToSave)

                        _state.update {
                            it.copy(
                                book = bookToSave,
                                editedBook = null
                            )
                        }

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)
                        BrowseScreen.refreshListChannel.trySend(Unit)

                        withContext(Dispatchers.Main) {
                            event.context.getString(R.string.metadata_saved)
                                .showToast(context = event.context)
                        }
                    }
                }

                is BookInfoEvent.OnCancelChanges -> {
                    _state.update {
                        it.copy(editedBook = null)
                    }
                }

                is BookInfoEvent.OnChangeCategory -> {
                    launch(Dispatchers.IO) {
                        val updatedBook = _state.value.book.copy(category = event.category)
                        bookRepository.updateBook(updatedBook)

                        _state.update {
                            it.copy(
                                book = updatedBook,
                                editedBook = it.editedBook?.copy(category = event.category)
                            )
                        }

                        LibraryScreen.refreshListChannel.trySend(0)
                        HistoryScreen.refreshListChannel.trySend(0)
                        BrowseScreen.refreshListChannel.trySend(Unit)
                    }
                }
            }
        }
    }

    fun init(
        bookId: Int,
        changePath: Boolean,
        navigateBack: () -> Unit
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val book = bookRepository.getBooksById(listOf(bookId)).firstOrNull()

            if (book == null) {
                navigateBack()
                return@launch
            }

            eventJob.cancel()
            resetJob?.cancel()
            eventJob.join()
            resetJob?.join()
            eventJob = SupervisorJob()

            _state.update {
                BookInfoState(
                    book = book
                )
            }

            if (changePath) {
                onEvent(BookInfoEvent.OnShowPathDialog)
            }
        }
    }

    fun resetScreen() {
        resetJob = viewModelScope.launch(Dispatchers.Main) {
            eventJob.cancel()
            eventJob = SupervisorJob()

            yield()
            _state.update { BookInfoState() }
        }
    }

    private suspend inline fun <T> MutableStateFlow<T>.update(function: (T) -> T) {
        mutex.withLock {
            yield()
            this.value = function(this.value)
        }
    }

    companion object {
        internal fun applyProgressReset(
            book: Book,
            resetNormalReading: Boolean,
            resetSpeedReading: Boolean
        ): Book {
            var updated = book
            if (resetNormalReading) {
                updated = updated.copy(
                    scrollIndex = 0,
                    scrollOffset = 0,
                    progress = 0f,
                    currentPage = 0,
                    lastPageRead = 0
                )
            }
            if (resetSpeedReading) {
                updated = updated.copy(
                    speedReaderWordIndex = 0,
                    speedReaderHasBeenOpened = false
                )
            }
            return updated
        }

        internal fun mergeEditedMetadata(latest: Book, draft: Book): Book {
            return latest.copy(
                title = draft.title,
                authors = draft.authors,
                description = draft.description,
                tags = draft.tags,
                series = draft.series,
                languages = draft.languages
            )
        }
    }
}