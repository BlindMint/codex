package us.blindmint.codex.domain.use_case.import_export

import androidx.compose.ui.graphics.Color
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import us.blindmint.codex.domain.library.display.LibraryLayout
import us.blindmint.codex.domain.library.sort.LibrarySortOrder
import us.blindmint.codex.domain.reader.ColorPreset
import us.blindmint.codex.domain.reader.CustomFont
import us.blindmint.codex.domain.repository.ColorPresetRepository
import us.blindmint.codex.domain.repository.DataStoreRepository
import us.blindmint.codex.domain.use_case.color_preset.GetColorPresets
import us.blindmint.codex.domain.use_case.color_preset.ReorderColorPresets
import us.blindmint.codex.presentation.core.constants.DataStoreConstants
import us.blindmint.codex.ui.main.MainState

@RunWith(RobolectricTestRunner::class)
class SettingsPersistenceAndImportExportTest {

    private class FakeDataStoreRepository : DataStoreRepository {
        val values = linkedMapOf<String, Any>()

        override suspend fun <T> putDataToDataStore(key: Preferences.Key<T>, value: T) {
            values[key.name] = value as Any
        }

        override suspend fun getAllSettings(): MainState = MainState.initialize(values)

        override suspend fun getAllRawData(): Map<String, Any> = values.toMap()
    }

    private class FakeColorPresetRepository(
        var presets: List<ColorPreset> = emptyList()
    ) : ColorPresetRepository {
        override suspend fun updateColorPreset(colorPreset: ColorPreset) {}
        override suspend fun selectColorPreset(colorPreset: ColorPreset) {}
        override suspend fun getColorPresets(): List<ColorPreset> = presets
        override suspend fun reorderColorPresets(orderedColorPresets: List<ColorPreset>) {
            presets = orderedColorPresets
        }
        override suspend fun deleteColorPreset(colorPreset: ColorPreset) {}
    }

    @Test
    fun mainStateInitialize_restoresAllTenPreviouslyOmittedSettings() {
        val data = mapOf<String, Any>(
            DataStoreConstants.LIBRARY_LAYOUT.name to LibraryLayout.LIST.name,
            DataStoreConstants.LIBRARY_AUTO_GRID_SIZE.name to false,
            DataStoreConstants.LIBRARY_GRID_SIZE.name to 4,
            DataStoreConstants.LIBRARY_LIST_SIZE.name to 2,
            DataStoreConstants.LIBRARY_SORT_ORDER.name to LibrarySortOrder.AUTHOR.name,
            DataStoreConstants.LIBRARY_SORT_ORDER_DESCENDING.name to false,
            DataStoreConstants.LIBRARY_SHOW_CATEGORY_TABS.name to false,
            DataStoreConstants.LIBRARY_ALWAYS_SHOW_DEFAULT_TAB.name to true,
            DataStoreConstants.LIBRARY_SHOW_BOOK_COUNT.name to false,
            DataStoreConstants.SPEED_READING_KEEP_SCREEN_ON.name to false
        )

        val state = MainState.initialize(data)

        assertEquals(LibraryLayout.LIST, state.libraryLayout)
        assertEquals(false, state.libraryAutoGridSize)
        assertEquals(4, state.libraryGridSize)
        assertEquals(2, state.libraryListSize)
        assertEquals(LibrarySortOrder.AUTHOR, state.librarySortOrder)
        assertEquals(false, state.librarySortOrderDescending)
        assertEquals(false, state.libraryShowCategoryTabs)
        assertEquals(true, state.libraryAlwaysShowDefaultTab)
        assertEquals(false, state.libraryShowBookCount)
        assertEquals(false, state.speedReadingKeepScreenOn)
    }

    @Test
    fun exportAndImportSettings_roundTripsIntegersFloatsCustomFontsAndColors() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val fakeRepo = FakeDataStoreRepository()
        val presetRepo = FakeColorPresetRepository(
            listOf(
                ColorPreset(
                    id = 1,
                    name = "Paper",
                    backgroundColor = Color.White,
                    fontColor = Color.Black,
                    isSelected = true
                )
            )
        )

        val managedFontPath = File(context.filesDir, "fonts/myserif.ttf").path
        val original = MainState(
            fontFamily = "custom_MySerif",
            customFonts = listOf(CustomFont("MySerif", managedFontPath)),
            fontSize = 24,
            lineHeight = 12,
            paragraphHeight = 7,
            paragraphIndentation = 3,
            sidePadding = 8,
            verticalPadding = 5,
            letterSpacing = 2,
            speedReadingWpm = 450,
            speedReadingSentencePauseDuration = 500,
            speedReadingWordSize = 56,
            speedReadingAccentColor = 0xFF112233L,
            speedReadingHorizontalBarsColor = 0xFF445566L,
            speedReadingKeepScreenOn = false
        )

        val exporter = ExportSettings(fakeRepo, GetColorPresets(presetRepo), context)
        val importer = ImportSettings(fakeRepo, ReorderColorPresets(presetRepo), context)

        val exportedJson = exporter.exportToJson(original)
        val result = importer.importFromJson(exportedJson)

        assertTrue(result.isSuccess)
        val restored = fakeRepo.getAllSettings()

        assertEquals("custom_MySerif", restored.fontFamily)
        assertEquals(listOf(CustomFont("MySerif", managedFontPath)), restored.customFonts)
        assertEquals(24, restored.fontSize)
        assertEquals(12, restored.lineHeight)
        assertEquals(7, restored.paragraphHeight)
        assertEquals(3, restored.paragraphIndentation)
        assertEquals(8, restored.sidePadding)
        assertEquals(5, restored.verticalPadding)
        assertEquals(2, restored.letterSpacing)
        assertEquals(450, restored.speedReadingWpm)
        assertEquals(500, restored.speedReadingSentencePauseDuration)
        assertEquals(56, restored.speedReadingWordSize)
        assertEquals(0xFF112233L, restored.speedReadingAccentColor)
        assertEquals(0xFF445566L, restored.speedReadingHorizontalBarsColor)
        assertEquals(false, restored.speedReadingKeepScreenOn)
        assertEquals(1, presetRepo.presets.size)
        assertEquals(Color.White, presetRepo.presets[0].backgroundColor)
    }

    @Test
    fun importSettings_rejectsCustomFontPathsOutsideManagedFontsDirectory() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val fakeRepo = FakeDataStoreRepository()
        val presetRepo = FakeColorPresetRepository()
        val importer = ImportSettings(fakeRepo, ReorderColorPresets(presetRepo), context)

        val validPath = File(context.filesDir, "fonts/good.ttf").path
        val traversalPath = File(context.filesDir, "fonts/../databases/book_db").path
        val arbitraryPath = File(context.filesDir, "databases/book_db").path

        assertTrue(isPathWithinDirectory(validPath, File(context.filesDir, "fonts")))
        assertFalse(isPathWithinDirectory(traversalPath, File(context.filesDir, "fonts")))
        assertFalse(isPathWithinDirectory(arbitraryPath, File(context.filesDir, "fonts")))

        val maliciousJson = """
            {
              "custom_fonts": [
                "Good|$validPath",
                "Traversal|$traversalPath",
                "Db|$arbitraryPath"
              ]
            }
        """.trimIndent()

        val result = importer.importFromJson(maliciousJson)
        assertTrue(result.isSuccess)

        val restored = fakeRepo.getAllSettings()
        assertEquals(listOf(CustomFont("Good", validPath)), restored.customFonts)
    }
}
