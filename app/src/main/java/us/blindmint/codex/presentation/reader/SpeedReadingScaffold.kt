/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.presentation.reader

import android.annotation.SuppressLint
import android.util.Log
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import us.blindmint.codex.domain.ui.UIText
import us.blindmint.codex.R
import androidx.compose.material3.Scaffold
import androidx.compose.ui.res.painterResource
import us.blindmint.codex.presentation.core.components.progress_indicator.CircularProgressIndicator
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.Spring.DampingRatioMediumBouncy
import androidx.compose.animation.core.Spring.StiffnessMedium
import androidx.compose.animation.core.animateFloatAsState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import us.blindmint.codex.domain.reader.SpeedReaderWord
import us.blindmint.codex.domain.reader.FocusIndicatorsType
import us.blindmint.codex.presentation.core.components.common.AnimatedVisibility
import us.blindmint.codex.presentation.core.components.placeholder.ErrorPlaceholder
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import us.blindmint.codex.presentation.core.util.LocalActivity


@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SpeedReadingScaffold(
    words: List<SpeedReaderWord>,
    book: us.blindmint.codex.domain.library.book.Book,
    bookTitle: String,
    chapterTitle: String?,
    currentWordIndex: Int,
    totalWords: Int,
    initialWordIndex: Int = -1,
    backgroundColor: Color,
    fontColor: Color,
    accentCharacterEnabled: Boolean,
    accentColor: Color,
    fontFamily: FontFamily,
    sentencePauseMs: Int,
    wordSize: Int,
    accentOpacity: Float,
    horizontalBarsColor: Color,
    horizontalBarsOpacity: Float,
    focalPointPosition: Float,
    progress: String,
    bottomBarPadding: Dp,
    showWpmIndicator: Boolean,
    wpm: Int,
    isLoading: Boolean = false,
    osdHeight: Float = 0.2f,
    osdSeparation: Float = 0.5f,
    autoHideOsd: Boolean = true,
    centerWord: Boolean = false,
    focusIndicators: String = "OFF",
    errorMessage: UIText? = null,
    onWpmChange: (Int) -> Unit,
    osdEnabled: Boolean,
    onExitSpeedReading: () -> Unit,
    onShowSpeedReadingSettings: () -> Unit,
    onWordPicked: (Int) -> Unit,
    onNavigateWord: (Int) -> Unit,
    onChangeProgress: (Float, Int) -> Unit,
    onSaveProgress: (Float, Int) -> Unit,
    onPlayPause: () -> Unit,
    keepScreenOn: Boolean = true,
    isReadyForDisplay: Boolean = false
) {
    var alwaysShowPlayPause by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var showLastWordDialog by remember { mutableStateOf(false) }
    var navigateWordCallback: ((Int) -> Unit)? by remember { mutableStateOf(null) }
    var showWordPicker by remember { mutableStateOf(false) }
    var wordPickerRefreshKey by remember { mutableIntStateOf(0) }
    // Calculate current progress from word index and total words
    val currentProgress = remember(currentWordIndex, totalWords) {
        if (totalWords > 0) {
            if (currentWordIndex >= totalWords - 1) 1f
            else currentWordIndex.toFloat() / totalWords
        } else 0f
    }

    val activity = LocalActivity.current

    var selectedWordIndex by remember { mutableIntStateOf(-1) } // Start invalid, set when ready
    var liveWordIndex by remember { mutableIntStateOf(-1) }
    var realTimeProgress by remember { mutableFloatStateOf(currentProgress) } // Live progress updates

    // Debounce WPM updates to prevent excessive screen re-renders
    val coroutineScope = rememberCoroutineScope()
    var localWpm by remember { mutableIntStateOf(wpm) }
    var debounceJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    // Update local WPM when parent changes (e.g., loading settings)
    LaunchedEffect(wpm) {
        localWpm = wpm
    }

    // Debounce WPM updates during slider dragging without triggering a startup write
    LaunchedEffect(localWpm) {
        debounceJob?.cancel()
        if (localWpm != wpm) {
            debounceJob = coroutineScope.launch {
                delay(300) // 300ms debounce
                onWpmChange(localWpm)
            }
        }
    }

    // Local WPM change handler for immediate UI responsiveness
    val localOnWpmChange = { newWpm: Int ->
        localWpm = newWpm
    }

    // Store parent callbacks to avoid name collision
    val parentOnChangeProgress = onChangeProgress

    // Update realTimeProgress when currentProgress changes (for UI display)
    LaunchedEffect(currentProgress) {
        realTimeProgress = currentProgress
    }

    // Control system bar visibility and screen timeout independently; always clean up on dispose
    LaunchedEffect(isPlaying, keepScreenOn) {
        val window = activity.window
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        insetsController.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        if (isPlaying) {
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        }

        if (isPlaying && keepScreenOn) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    DisposableEffect(activity) {
        onDispose {
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Initialize selectedWordIndex based on initial word index when words load
    // Only run when isReadyForDisplay is true to prevent stale data from previous book
    LaunchedEffect(words, initialWordIndex, isReadyForDisplay) {
        // Guard against stale data from previous book
        if (!isReadyForDisplay) {
            return@LaunchedEffect
        }

        if (words.isNotEmpty() && initialWordIndex >= 0) {
            val wordIndex = initialWordIndex.coerceIn(0, words.size - 1)
            selectedWordIndex = wordIndex
            liveWordIndex = wordIndex
        }
    }

    @SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
      Scaffold(
          topBar = {
              if (!isLoading && selectedWordIndex >= 0) {
                  // Show minimal top bar when PAUSED (system bars visible)
                  // Hide when PLAYING for immersive reading
                  if (!isPlaying) {
                      androidx.compose.material3.TopAppBar(
                          title = {},
                            navigationIcon = {
                                androidx.compose.material3.IconButton(onClick = {
                                    if (words.isNotEmpty()) {
                                        val wordIndex = if (liveWordIndex >= 0) {
                                            liveWordIndex.coerceIn(0, words.lastIndex)
                                        } else {
                                            (realTimeProgress * words.size).toInt().coerceIn(0, words.lastIndex)
                                        }
                                        val progressToSave = wordIndex.toFloat() / words.size
                                        onSaveProgress(progressToSave, wordIndex)
                                    }
                                    onExitSpeedReading()
                                }) {
                                   androidx.compose.material3.Icon(
                                       imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                       contentDescription = "Back",
                                       tint = fontColor
                                   )
                               }
                           },
                           actions = {
                              androidx.compose.material3.IconButton(onClick = {
                                  if (isPlaying) {
                                      isPlaying = false
                                      onPlayPause()
                                  }
                                  onShowSpeedReadingSettings()
                              }) {
                                  androidx.compose.material3.Icon(
                                      imageVector = Icons.Filled.Settings,
                                      contentDescription = "Settings",
                                      tint = fontColor
                                  )
                              }
                          },
                          colors = androidx.compose.material3.TopAppBarDefaults.topAppBarColors(
                              containerColor = backgroundColor.copy(alpha = 0.9f)
                          )
                      )
                  }
            }
        },
        bottomBar = {
            if (!isLoading && !isPlaying && selectedWordIndex >= 0) {
                // Minimal bottom bar when PAUSED (just placeholder for Android nav bar area)
                // This ensures Android nav bar has space and doesn't overlay content
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(backgroundColor.copy(alpha = 0.9f))
                ) {
                    // Empty box - just reserves space for Android nav bar
                }
            }
        },
        containerColor = backgroundColor
    ) {
        // Don't use paddingValues to avoid content shifting when menu shows/hides
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(backgroundColor)
        ) {
            if (errorMessage != null) {
                // Show error message when file cannot be loaded
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface),
                    contentAlignment = Alignment.Center
                ) {
                    ErrorPlaceholder(
                        errorMessage = errorMessage.asString(),
                        icon = painterResource(id = R.drawable.skull_large),
                        actionTitle = "",
                        action = {}
                    )
                }
            } else if (isLoading || !isReadyForDisplay || words.isEmpty() || selectedWordIndex < 0) {
                // Show loading indicator until text is ready AND word index is set
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.surface),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(48.dp),
                        strokeWidth = 4.5.dp
                    )
                }
            } else {
                SpeedReadingContent(
                words = words,
                currentWordIndex = currentWordIndex,
                totalWords = totalWords,
                backgroundColor = backgroundColor,
                fontColor = fontColor,
                fontFamily = fontFamily,
                sentencePauseMs = sentencePauseMs,
                wordSize = wordSize,
                accentCharacterEnabled = accentCharacterEnabled,
                accentColor = accentColor,
                accentOpacity = accentOpacity,
                horizontalBarsColor = horizontalBarsColor,
                horizontalBarsOpacity = horizontalBarsOpacity,
                focalPointPosition = focalPointPosition,
                wpm = localWpm,
                isPlaying = isPlaying,
                onWpmChange = localOnWpmChange,
                onPlayPause = { isPlaying = !isPlaying },
                onNavigateWord = onNavigateWord,
                navigateWord = navigateWordCallback ?: {},
                onRegisterNavigationCallback = { callback ->
                    navigateWordCallback = callback
                },
                  playbackControlsEnabled = osdEnabled,
                 focusIndicators = FocusIndicatorsType.valueOf(focusIndicators),
                 centerWord = centerWord,
                 initialWordIndex = selectedWordIndex,
                 onShowWordPicker = {
                     wordPickerRefreshKey++
                     showWordPicker = true
                 },
                   onProgressUpdate = { progress, wordIndex ->
                       // Update real-time progress for UI display
                       realTimeProgress = progress
                       liveWordIndex = wordIndex
                       // Also update the underlying book progress
                       parentOnChangeProgress(progress, wordIndex)
                   },
                    onSaveProgress = { progress, wordIndex ->
                        // Immediate progress save for manual pauses (no throttling)
                        realTimeProgress = progress
                        liveWordIndex = wordIndex
                        onSaveProgress(progress, wordIndex)
                    },
                    onLastWordReached = {
                        isPlaying = false
                        showLastWordDialog = true
                    },
                    showBottomBar = !isPlaying
               )
            }
        }

        // Last word reached dialog
        if (showLastWordDialog) {
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { showLastWordDialog = false },
                title = { Text("End of Book Reached") },
                text = { Text("You have reached the last word. Start from the beginning?") },
                confirmButton = {
                    androidx.compose.material3.TextButton(
                        onClick = {
                            // Restart from beginning (single progress save)
                            selectedWordIndex = 0
                            liveWordIndex = 0
                            realTimeProgress = 0f
                            onSaveProgress(0f, 0)
                            showLastWordDialog = false
                            isPlaying = true
                        }
                    ) {
                        Text("Restart")
                    }
                },
                dismissButton = {
                    androidx.compose.material3.TextButton(
                        onClick = {
                            showLastWordDialog = false
                        }
                    ) {
                        Text("Dismiss")
                    }
                }
            )
        }

        // Word Picker Sheet - only show when not loading
        SpeedReadingWordPickerSheet(
            show = showWordPicker && !isLoading && words.isNotEmpty(),
            words = words,
            currentWordIndex = currentWordIndex,
            totalWords = totalWords,
            refreshKey = wordPickerRefreshKey,
            onDismiss = { showWordPicker = false },
            onConfirm = { progress, wordIndexInText ->
                if (isPlaying) {
                    isPlaying = false
                    onPlayPause()
                }
                selectedWordIndex = wordIndexInText
                liveWordIndex = wordIndexInText
                realTimeProgress = progress
                onSaveProgress(progress, wordIndexInText)
            }
        )
    }
}