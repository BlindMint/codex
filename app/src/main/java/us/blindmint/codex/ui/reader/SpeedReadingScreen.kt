/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.reader

import android.os.Parcelable
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.LaunchedEffect
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.parcelize.Parcelize
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import us.blindmint.codex.domain.navigator.Screen
import us.blindmint.codex.presentation.core.util.LocalActivity
import us.blindmint.codex.presentation.core.util.calculateProgress
import us.blindmint.codex.presentation.navigator.LocalNavigator
import us.blindmint.codex.domain.reader.FontWithName
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.Font
import us.blindmint.codex.presentation.reader.SpeedReadingScaffold
import us.blindmint.codex.domain.reader.SpeedReadingVerticalIndicatorType
import us.blindmint.codex.presentation.reader.SpeedReadingSettingsBottomSheet
import us.blindmint.codex.presentation.reader.MissingBookFileDialog
import us.blindmint.codex.ui.library.LibraryScreen
import us.blindmint.codex.ui.history.HistoryScreen
import us.blindmint.codex.ui.main.MainEvent
import androidx.compose.animation.animateColorAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job

@Parcelize
data class SpeedReadingScreen(
    val bookId: Int,
    val sessionId: Long = System.currentTimeMillis()  // Forces new ViewModel instance
) : Screen, Parcelable {

    override fun isSameRouteAs(other: Screen): Boolean {
        return other is SpeedReadingScreen && other.bookId == bookId
    }

    @Composable
    override fun Content() {
        val navigator = LocalNavigator.current
        val speedReaderModel = hiltViewModel<SpeedReaderModel>()
        val mainModel = hiltViewModel<us.blindmint.codex.ui.main.MainModel>()
        val settingsModel = hiltViewModel<us.blindmint.codex.ui.settings.SettingsModel>()

        val activity = LocalActivity.current
        val view = LocalView.current

        val mainState = mainModel.state.collectAsStateWithLifecycle()
        val settingsState = settingsModel.state.collectAsStateWithLifecycle()

        // Lock status bar appearance to prevent icon color shift when bottom sheets open
        // Use LaunchedEffect with colorPreset as key to ensure it re-runs and overrides Theme.kt
        LaunchedEffect(settingsState.value.selectedColorPreset) {
            val window = activity.window
            val insetsController = WindowCompat.getInsetsController(window, view)
            // Calculate luminance to determine if theme is dark
            val r = settingsState.value.selectedColorPreset.backgroundColor.red
            val g = settingsState.value.selectedColorPreset.backgroundColor.green
            val b = settingsState.value.selectedColorPreset.backgroundColor.blue
            val luminance = 0.299f * r + 0.587f * g + 0.114f * b
            val isDarkTheme = luminance <= 0.5f
            insetsController.isAppearanceLightStatusBars = !isDarkTheme
        }

        // Read settings directly from mainState so opening Speed Reader never triggers
        // 24 redundant DataStore writes on startup.
        val currentMainState = mainState.value
        val wpm = currentMainState.speedReadingWpm
        val accentColor = remember(currentMainState.speedReadingAccentColor) {
            Color(currentMainState.speedReadingAccentColor.toInt())
        }
        val horizontalBarsColor = remember(currentMainState.speedReadingHorizontalBarsColor) {
            val colorValue = currentMainState.speedReadingHorizontalBarsColor.toInt()
            if (colorValue == 0) Color(0xFF424242) else Color(colorValue)
        }

        // Local debounced slider state only for focal point position
        val coroutineScope = rememberCoroutineScope()
        val localFocalPointPosition = remember { mutableFloatStateOf(currentMainState.speedReadingFocalPointPosition) }
        val focalPointDebounceJob = remember { mutableStateOf<Job?>(null) }

        LaunchedEffect(currentMainState.speedReadingFocalPointPosition) {
            localFocalPointPosition.floatValue = currentMainState.speedReadingFocalPointPosition
        }

        val localOnFocalPointPositionChange = { newValue: Float ->
            localFocalPointPosition.floatValue = newValue
            focalPointDebounceJob.value?.cancel()
            focalPointDebounceJob.value = coroutineScope.launch {
                delay(300)
                mainModel.onEvent(MainEvent.OnChangeSpeedReadingFocalPointPosition(newValue))
            }
        }

        // Settings visibility state
        val speedReadingSettingsVisible = remember { mutableStateOf(false) }

        // Handle cleanup when exiting speed reader
        val onExitWithSystemBars = remember {
            {
                navigator.pop()
            }
        }

        DisposableEffect(Unit) {
            onDispose {
                speedReaderModel.onLeave()
                LibraryScreen.silentRefreshChannel.trySend(Unit)
                HistoryScreen.refreshListChannel.trySend(0)
                val window = activity.window
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val insetsController = WindowCompat.getInsetsController(window, view)
                insetsController.show(WindowInsetsCompat.Type.systemBars())
            }
        }

        // Load the book for speed reading
        androidx.compose.runtime.LaunchedEffect(bookId) {
            speedReaderModel.loadBook(bookId, activity) {
                navigator.pop()
            }
        }

        // Calculate progress for display
        val book = speedReaderModel.book.value
        val words = speedReaderModel.words.value
        val totalWords = speedReaderModel.totalWords.intValue
        val isLoading = speedReaderModel.isLoading.value
        val isReadyForDisplay = speedReaderModel.isReadyForDisplay.value
        val errorMessage = speedReaderModel.errorMessage.value

        // Use empty book as fallback when book hasn't loaded yet
        val displayBook = book ?: us.blindmint.codex.presentation.core.constants.provideEmptyBook()

        val bottomBarPadding = androidx.compose.runtime.remember(mainState.value.bottomBarPadding) {
            (mainState.value.bottomBarPadding * 4f).dp
        }

        // Animate color changes for smooth transitions, matching ReaderScreen behavior
        val backgroundColor = animateColorAsState(
            targetValue = settingsState.value.selectedColorPreset.backgroundColor
        )
        val fontColor = animateColorAsState(
            targetValue = settingsState.value.selectedColorPreset.fontColor
        )

        val bookProgress = androidx.compose.runtime.remember(
            speedReaderModel.currentWordIndex.intValue, totalWords
        ) {
            val progress = if (totalWords > 0) speedReaderModel.currentWordIndex.intValue.toFloat() / totalWords else 0f
            "${progress.calculateProgress(2)}%"
        }

        // Screen-size-aware focal point position defaults
        val configuration = LocalConfiguration.current
        val isTablet = configuration.smallestScreenWidthDp >= 600
        val screenAwareFocalPointPosition = remember(localFocalPointPosition.floatValue, isTablet) {
            if (localFocalPointPosition.floatValue == 0.38f) {
                if (isTablet) 0.45f else 0.38f
            } else {
                localFocalPointPosition.floatValue
            }
        }

        val speedReaderFontFamily = remember(
            currentMainState.speedReadingCustomFontEnabled,
            currentMainState.speedReadingSelectedFontFamily,
            currentMainState.customFonts
        ) {
            if (currentMainState.speedReadingCustomFontEnabled && currentMainState.speedReadingSelectedFontFamily.startsWith("custom_")) {
                val customFontName = currentMainState.speedReadingSelectedFontFamily.removePrefix("custom_")
                val customFont = currentMainState.customFonts.find { it.name == customFontName }
                customFont?.let {
                    try {
                        FontWithName(
                            id = "speed_reader_custom_${it.name}",
                            fontName = us.blindmint.codex.domain.ui.UIText.StringValue(it.name),
                            font = FontFamily(Font(java.io.File(it.filePath)))
                        )
                    } catch (_: Exception) {
                        us.blindmint.codex.presentation.core.constants.provideFonts().first()
                    }
                } ?: us.blindmint.codex.presentation.core.constants.provideFonts().first()
            } else {
                us.blindmint.codex.presentation.core.constants.provideFonts().run {
                    find {
                        it.id == currentMainState.speedReadingSelectedFontFamily
                    } ?: get(0)
                }
            }
        }

        if (speedReaderModel.isFileMissing.value) {
            MissingBookFileDialog(
                bookTitle = displayBook.title,
                navigateBack = onExitWithSystemBars
            )
        } else {
        SpeedReadingScaffold(
            words = words,
            book = displayBook,
            bookTitle = displayBook.title,
            chapterTitle = null, // Speed reader doesn't track chapters
            currentWordIndex = speedReaderModel.currentWordIndex.intValue,
            totalWords = totalWords,
            initialWordIndex = speedReaderModel.initialWordIndex.intValue,
            backgroundColor = backgroundColor.value,
            fontColor = fontColor.value,
            isLoading = !isReadyForDisplay,
            accentCharacterEnabled = currentMainState.speedReadingAccentCharacterEnabled,
            accentColor = accentColor,
            fontFamily = speedReaderFontFamily.font,
            sentencePauseMs = if (currentMainState.speedReadingManualSentencePauseEnabled) {
                currentMainState.speedReadingSentencePauseDuration
            } else {
                // Automatic pause calculation based on WPM
                val baseWpm = 300f
                val basePause = 350f
                val minPause = 50f
                (basePause * (baseWpm / wpm.coerceAtLeast(1)) + minPause).toInt().coerceIn(50, 1000)
            },
            wordSize = currentMainState.speedReadingWordSize,
            accentOpacity = currentMainState.speedReadingAccentOpacity,
            horizontalBarsColor = horizontalBarsColor,
            horizontalBarsOpacity = currentMainState.speedReadingHorizontalBarsOpacity,
            focalPointPosition = screenAwareFocalPointPosition,
            osdHeight = currentMainState.speedReadingOsdHeight,
            osdSeparation = currentMainState.speedReadingOsdSeparation,
            errorMessage = errorMessage,
            autoHideOsd = currentMainState.speedReadingAutoHideOsd,
            centerWord = currentMainState.speedReadingCenterWord,
            focusIndicators = currentMainState.speedReadingFocusIndicators,
            progress = bookProgress,
            bottomBarPadding = bottomBarPadding,
            showWpmIndicator = true,
            wpm = wpm,
            onWpmChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingWpm(it)) },
            osdEnabled = currentMainState.speedReadingOsdEnabled,
            onExitSpeedReading = onExitWithSystemBars,
            onShowSpeedReadingSettings = {
                speedReadingSettingsVisible.value = true
            },
            onNavigateWord = { _ ->
                // Speed reading handles word navigation internally
            },
            onWordPicked = { newWordIndex ->
                val computedProgress = if (totalWords > 0) {
                    (newWordIndex.toFloat() / totalWords).coerceIn(0f, 1f)
                } else 0f
                speedReaderModel.updateProgress(computedProgress, newWordIndex)
            },
            onChangeProgress = { progress, wordIndex ->
                speedReaderModel.updateProgress(progress, wordIndex)
            },
            onSaveProgress = { progress, wordIndex ->
                speedReaderModel.updateProgress(progress, wordIndex)
            },
            onPlayPause = {},
            keepScreenOn = currentMainState.speedReadingKeepScreenOn,
            isReadyForDisplay = isReadyForDisplay
        )
        }

        // Speed reading settings bottom sheet
        SpeedReadingSettingsBottomSheet(
            show = speedReadingSettingsVisible.value && !speedReaderModel.isFileMissing.value,
            onDismiss = {
                speedReadingSettingsVisible.value = false
            },
            wpm = wpm,
            onWpmChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingWpm(it)) },
            manualSentencePauseEnabled = currentMainState.speedReadingManualSentencePauseEnabled,
            onManualSentencePauseEnabledChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingManualSentencePauseEnabled(it)) },
            sentencePauseDuration = currentMainState.speedReadingSentencePauseDuration,
            onSentencePauseDurationChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingSentencePauseDuration(it)) },
            osdEnabled = currentMainState.speedReadingOsdEnabled,
            onOsdEnabledChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingOsdEnabled(it)) },
            wordSize = currentMainState.speedReadingWordSize,
            onWordSizeChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingWordSize(it)) },
            accentCharacterEnabled = currentMainState.speedReadingAccentCharacterEnabled,
            onAccentCharacterEnabledChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingAccentCharacterEnabled(it)) },
            accentColor = accentColor,
            onAccentColorChange = {
                mainModel.onEvent(MainEvent.OnChangeSpeedReadingAccentColor(it.toArgb().toLong() and 0xFFFFFFFFL))
            },
            accentOpacity = currentMainState.speedReadingAccentOpacity,
            onAccentOpacityChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingAccentOpacity(it)) },
            showVerticalIndicators = currentMainState.speedReadingShowVerticalIndicators,
            onShowVerticalIndicatorsChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingShowVerticalIndicators(it)) },
            verticalIndicatorsSize = currentMainState.speedReadingVerticalIndicatorsSize,
            onVerticalIndicatorsSizeChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingVerticalIndicatorsSize(it)) },
            showHorizontalBars = currentMainState.speedReadingShowHorizontalBars,
            onShowHorizontalBarsChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingShowHorizontalBars(it)) },
            horizontalBarsThickness = currentMainState.speedReadingHorizontalBarsThickness,
            onHorizontalBarsThicknessChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingHorizontalBarsThickness(it)) },
            horizontalBarsLength = currentMainState.speedReadingHorizontalBarsLength,
            onHorizontalBarsLengthChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingHorizontalBarsLength(it)) },
            horizontalBarsDistance = currentMainState.speedReadingHorizontalBarsDistance,
            onHorizontalBarsDistanceChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingHorizontalBarsDistance(it)) },
            horizontalBarsColor = horizontalBarsColor,
            onHorizontalBarsColorChange = {
                mainModel.onEvent(MainEvent.OnChangeSpeedReadingHorizontalBarsColor(it.toArgb().toLong() and 0xFFFFFFFFL))
            },
            horizontalBarsOpacity = currentMainState.speedReadingHorizontalBarsOpacity,
            onHorizontalBarsOpacityChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingHorizontalBarsOpacity(it)) },
            focalPointPosition = screenAwareFocalPointPosition,
            onFocalPointPositionChange = localOnFocalPointPositionChange,
            osdHeight = currentMainState.speedReadingOsdHeight,
            onOsdHeightChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingOsdHeight(it)) },
            osdSeparation = currentMainState.speedReadingOsdSeparation,
            onOsdSeparationChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingOsdSeparation(it)) },
            autoHideOsd = currentMainState.speedReadingAutoHideOsd,
            onAutoHideOsdChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingAutoHideOsd(it)) },
            centerWord = currentMainState.speedReadingCenterWord,
            onCenterWordChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingCenterWord(it)) },
            focusIndicators = currentMainState.speedReadingFocusIndicators,
            onFocusIndicatorsChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingFocusIndicators(it)) },
            verticalIndicatorType = runCatching {
                SpeedReadingVerticalIndicatorType.valueOf(currentMainState.speedReadingVerticalIndicatorType)
            }.getOrDefault(SpeedReadingVerticalIndicatorType.LINE),
            onVerticalIndicatorTypeChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingVerticalIndicatorType(it.name)) },
            customFontEnabled = currentMainState.speedReadingCustomFontEnabled,
            onCustomFontEnabledChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingCustomFontEnabled(it)) },
            selectedFontFamily = currentMainState.speedReadingSelectedFontFamily,
            onFontFamilyChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingSelectedFontFamily(it)) },
            keepScreenOn = currentMainState.speedReadingKeepScreenOn,
            onKeepScreenOnChange = { mainModel.onEvent(MainEvent.OnChangeSpeedReadingKeepScreenOn(it)) }
        )
    }
}
