/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.domain.navigator

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

@HiltViewModel(assistedFactory = Navigator.Factory::class)
class Navigator @AssistedInject constructor(
    private val savedStateHandle: SavedStateHandle,
    @Assisted private val initialScreen: Screen
) : ViewModel() {

    val items = savedStateHandle.getStateFlow<ArrayList<Screen>>("items", arrayListOf(initialScreen))

    private fun setItems(newItems: List<Screen>) {
        // Always store a concrete java.util.ArrayList so Bundle marshals @Parcelize Screens via
        // ParcelableArrayList instead of attempting Java Serialization on SingletonList/Arrays$ArrayList.
        savedStateHandle["items"] = ArrayList(newItems)
    }

    val lastItem = items.map {
        it.lastOrNull() ?: initialScreen
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = initialScreen
    )

    val lastEvent = savedStateHandle.getStateFlow("stack_event", StackEvent.Default)
    private fun changeStackEvent(stackEvent: StackEvent) {
        savedStateHandle["stack_event"] = stackEvent
    }

    fun push(
        targetScreen: Screen,
        popping: Boolean = false,
        saveInBackStack: Boolean = true
    ) {
        // Use items.value directly for the duplicate check instead of lastItem.value,
        // because lastItem is derived via stateIn() and may be stale after a synchronous pop()
        val currentStack = items.value
        val currentTop = currentStack.lastOrNull()

        if (currentTop != null && currentTop.isSameRouteAs(targetScreen)) {
            return
        }

        val updatedStack = ArrayList(currentStack)
        if (!saveInBackStack && updatedStack.isNotEmpty()) {
            updatedStack.removeAt(updatedStack.lastIndex)
        }

        changeStackEvent(
            if (popping) StackEvent.Pop
            else StackEvent.Default
        )

        // Re-check after potential pop from saveInBackStack = false
        val newTop = updatedStack.lastOrNull()
        if (newTop != null && newTop.isSameRouteAs(targetScreen)) {
            updatedStack.removeAt(updatedStack.lastIndex)
        }
        updatedStack.add(targetScreen)
        setItems(updatedStack)
    }

    /**
     * Switches between top-level navigation tabs without unbounded backstack growth.
     * Keeps at most [root, tabScreen] (or [root] when returning to the root tab).
     */
    fun switchTab(tabScreen: Screen) {
        val currentStack = items.value
        val currentTop = currentStack.lastOrNull()
        if (currentTop != null && currentTop.isSameRouteAs(tabScreen)) {
            return
        }

        changeStackEvent(StackEvent.Default)
        val root = currentStack.firstOrNull() ?: initialScreen
        if (root.isSameRouteAs(tabScreen)) {
            setItems(listOf(root))
        } else {
            setItems(listOf(root, tabScreen))
        }
    }

    fun pop(popping: Boolean = true) {
        val currentStack = items.value
        if (currentStack.size > 1) {
            changeStackEvent(
                if (popping) StackEvent.Pop
                else StackEvent.Default
            )
            setItems(currentStack.dropLast(1))
        }
    }

    /**
     * Atomically pops all screens above the root and pushes [targetScreen].
     * Uses a single savedStateHandle write to avoid intermediate state emissions
     * that would cause AnimatedContent to compose/dispose transient screens.
     */
    fun popToRootAndPush(targetScreen: Screen) {
        changeStackEvent(StackEvent.Default)
        val root = items.value.firstOrNull() ?: initialScreen
        if (root.isSameRouteAs(targetScreen)) {
            setItems(listOf(root))
        } else {
            setItems(listOf(root, targetScreen))
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(startScreen: Screen): Navigator
    }
}