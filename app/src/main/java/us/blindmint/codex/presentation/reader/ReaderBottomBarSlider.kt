/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.presentation.reader

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.ui.reader.ReaderEvent

@Composable
fun ReaderBottomBarSlider(
    book: Book,
    lockMenu: Boolean,
    listState: LazyListState,
    scroll: (ReaderEvent.OnScroll) -> Unit,
    changeProgress: (ReaderEvent.OnChangeProgress) -> Unit
) {
    var isDragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(book.progress) }

    Slider(
        value = if (isDragging) dragValue else book.progress,
        enabled = !lockMenu,
        onValueChange = { newProgress ->
            if (listState.layoutInfo.totalItemsCount > 0) {
                isDragging = true
                dragValue = newProgress
                scroll(ReaderEvent.OnScroll(progress = newProgress, commit = false))
            }
        },
        onValueChangeFinished = {
            if (isDragging && listState.layoutInfo.totalItemsCount > 0) {
                val finalProgress = dragValue
                isDragging = false
                scroll(ReaderEvent.OnScroll(progress = finalProgress, commit = true))
            }
        },
        colors = SliderDefaults.colors(
            inactiveTrackColor = MaterialTheme.colorScheme.secondary.copy(0.15f),
            disabledActiveTrackColor = MaterialTheme.colorScheme.primary,
            disabledThumbColor = MaterialTheme.colorScheme.primary,
            disabledInactiveTrackColor = MaterialTheme.colorScheme.secondary.copy(0.15f),
        )
    )
}