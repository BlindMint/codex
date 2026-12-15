/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.library

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.compose.ui.focus.FocusRequester
import us.blindmint.codex.domain.library.category.Category
import us.blindmint.codex.domain.library.category.CategoryWithBooks

@Immutable
sealed class LibraryEvent {
    data class OnRefreshList(
        val loading: Boolean,
        val hideSearch: Boolean
    ) : LibraryEvent()

    data class OnSearchVisibility(
        val show: Boolean
    ) : LibraryEvent()

    data class OnSearchQueryChange(
        val query: String
    ) : LibraryEvent()

    data object OnSearch : LibraryEvent()

    data class OnRequestFocus(
        val focusRequester: FocusRequester
    ) : LibraryEvent()

    data object OnClearSelectedBooks : LibraryEvent()

    data class OnSelectBook(
        val id: Int,
        val select: Boolean? = null
    ) : LibraryEvent()

    data object OnShowMoveDialog : LibraryEvent()

    data class OnActionMoveDialog(
        val selectedCategory: Category,
        val categories: List<CategoryWithBooks>,
        val context: Context
    ) : LibraryEvent()

    data object OnShowDeleteDialog : LibraryEvent()

    data class OnActionDeleteDialog(
        val context: Context
    ) : LibraryEvent()

    data object OnShowClearProgressHistoryDialog : LibraryEvent()

    data class OnActionClearProgressHistoryDialog(
        val context: Context
    ) : LibraryEvent()

    data object OnDismissDialog : LibraryEvent()

    data object OnShowSortMenu : LibraryEvent()

    data object OnDismissSortMenu : LibraryEvent()

    data class OnUpdateFilterState(val filterState: FilterState) : LibraryEvent()

    data object OnToggleSelectedBooksFavorite : LibraryEvent()

    data class OnSelectAllBooks(
        val visibleBookIds: Set<Int>
    ) : LibraryEvent()

    data object OnShowBulkEditDialog : LibraryEvent()

    data class OnActionBulkEditTags(
        val tags: List<String>,
        val context: Context
    ) : LibraryEvent()

    data class OnActionBulkEditSeries(
        val series: List<String>,
        val context: Context
    ) : LibraryEvent()

    data class OnActionBulkEditLanguages(
        val languages: List<String>,
        val context: Context
    ) : LibraryEvent()

    data class OnActionBulkEditAuthors(
        val authors: List<String>,
        val context: Context
    ) : LibraryEvent()

    data class OnActionBulkEditMetadata(
        val tags: List<String>? = null,
        val series: List<String>? = null,
        val languages: List<String>? = null,
        val authors: List<String>? = null,
        val context: Context
    ) : LibraryEvent()

    data class OnActionBulkEditCategory(
        val category: Category?,
        val context: Context
    ) : LibraryEvent()

    data object OnConfirmBulkEdit : LibraryEvent()

    data object OnCancelBulkEdit : LibraryEvent()
}