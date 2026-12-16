package us.blindmint.codex.data.repository

import androidx.datastore.preferences.core.Preferences
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import us.blindmint.codex.data.local.data_store.DataStore

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CodexDirectorySanitizerTest {

    private val dummyDataStore = object : DataStore {
        override suspend fun <T> getNullableData(key: Preferences.Key<T>): T? = null
        override suspend fun getAllData(): Set<Preferences.Key<*>>? = emptySet()
        override suspend fun getAllPreferences(): Map<String, Any> = emptyMap()
        override suspend fun <T> putData(key: Preferences.Key<T>, value: T) {}
    }

    @Test
    fun `sanitizeFolderName rejects dot-only and blank names and strips invalid characters`() {
        val manager = CodexDirectoryManagerImpl(RuntimeEnvironment.getApplication(), dummyDataStore)

        assertEquals("Unknown", manager.sanitizeFolderName(""))
        assertEquals("Unknown", manager.sanitizeFolderName("   "))
        assertEquals("Unknown", manager.sanitizeFolderName("."))
        assertEquals("Unknown", manager.sanitizeFolderName(".."))
        assertEquals("Unknown", manager.sanitizeFolderName("..."))
        assertEquals("Author_Name", manager.sanitizeFolderName("Author/Name"))
        assertEquals("J. R. R. Tolkien", manager.sanitizeFolderName("  .J. R. R. Tolkien.  "))
    }
}
