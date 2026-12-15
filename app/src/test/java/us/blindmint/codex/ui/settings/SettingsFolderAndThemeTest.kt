package us.blindmint.codex.ui.settings

import android.net.Uri
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import us.blindmint.codex.domain.ui.DarkTheme

@RunWith(RobolectricTestRunner::class)
class SettingsFolderAndThemeTest {

    @Test
    fun resolveEffectiveDarkTheme_respectsExplicitDarkAndLightOverSystemMode() {
        assertTrue(resolveEffectiveDarkTheme(DarkTheme.ON, isSystemInDarkMode = false))
        assertTrue(resolveEffectiveDarkTheme(DarkTheme.ON, isSystemInDarkMode = true))

        assertFalse(resolveEffectiveDarkTheme(DarkTheme.OFF, isSystemInDarkMode = true))
        assertFalse(resolveEffectiveDarkTheme(DarkTheme.OFF, isSystemInDarkMode = false))

        assertTrue(resolveEffectiveDarkTheme(DarkTheme.FOLLOW_SYSTEM, isSystemInDarkMode = true))
        assertFalse(resolveEffectiveDarkTheme(DarkTheme.FOLLOW_SYSTEM, isSystemInDarkMode = false))
    }

    @Test
    fun isBookInSafFolder_handlesFoldersNamedDocumentNestedSubfoldersAndPreventsSiblingCollisions() {
        val folderWithDocumentInName = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3AMy%2Fdocument%2FBooks"
        )
        val bookInDocumentFolder =
            "content://com.android.externalstorage.documents/tree/primary%3AMy%2Fdocument%2FBooks/document/primary%3AMy%2Fdocument%2FBooks%2Fdune.epub"
        assertTrue(isBookInSafFolder(bookInDocumentFolder, folderWithDocumentInName))

        val booksFolder = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3ABooks"
        )
        val bookInBooks =
            "content://com.android.externalstorage.documents/tree/primary%3ABooks/document/primary%3ABooks%2FSub%2Fbook.epub"
        val bookInBooks2 =
            "content://com.android.externalstorage.documents/tree/primary%3ABooks2/document/primary%3ABooks2%2Fbook.epub"
        assertTrue(isBookInSafFolder(bookInBooks, booksFolder))
        assertFalse(isBookInSafFolder(bookInBooks2, booksFolder))

        // Nested subfolder removal matches books imported via a parent tree URI
        val nestedSciFiFolder = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3ABooks%2FSciFi"
        )
        val bookImportedUnderParentTree =
            "content://com.android.externalstorage.documents/tree/primary%3ABooks/document/primary%3ABooks%2FSciFi%2Fdune.epub"
        val bookInOtherSubfolder =
            "content://com.android.externalstorage.documents/tree/primary%3ABooks/document/primary%3ABooks%2FSciFi2%2Fother.epub"
        assertTrue(isBookInSafFolder(bookImportedUnderParentTree, nestedSciFiFolder))
        assertFalse(isBookInSafFolder(bookInOtherSubfolder, nestedSciFiFolder))
    }
}
