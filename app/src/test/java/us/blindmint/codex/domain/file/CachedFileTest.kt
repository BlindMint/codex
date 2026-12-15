package us.blindmint.codex.domain.file

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CachedFileTest {
    private lateinit var provider: DirectoryProvider
    private lateinit var root: CachedFile

    @Before
    fun setUp() {
        provider = DirectoryProvider()
        ShadowContentResolver.registerProviderInternal("test.documents", provider)
        val tree = DocumentsContract.buildTreeDocumentUri("test.documents", "root")
        root = CachedFile(
            RuntimeEnvironment.getApplication(),
            DocumentsContract.buildDocumentUriUsingTree(tree, "root"),
            CachedFileBuilder("root", "/root", 0, 0, true)
        )
    }

    @Test
    fun `deep scan closes every cursor before opening another`() {
        // The old recursive walk kept all ancestor cursors open and could overflow the stack.
        provider.depth = 2000
        val files = mutableListOf<String>()
        root.forEachFile { files.add(it.name) }

        assertEquals(2001, files.size)
        assertEquals(1, provider.maxOpenCursors)
        assertEquals(0, provider.openCursors)
        assertEquals(2001, provider.queries)
    }

    @Test
    fun `cancellation propagates and closes the active cursor`() {
        provider.depth = 10
        var visits = 0
        try {
            root.forEachFile(checkCancellation = {
                if (visits > 0) throw CancellationException("Scan cancelled")
            }) { visits++ }
            fail("Cancellation must escape the scan")
        } catch (_: CancellationException) {
            assertEquals(1, visits)
            assertEquals(1, provider.queries)
            assertEquals(0, provider.openCursors)
        }
    }

    @Test
    fun `repeated directory ids do not cause an endless scan`() {
        provider.cycle = true
        val files = mutableListOf<String>()
        root.forEachFile { files.add(it.name) }
        assertEquals(listOf("book0.epub"), files)
        assertEquals(1, provider.queries)
        assertEquals(0, provider.openCursors)
    }

    @Test
    fun `list and walk still return file metadata and optional directories`() {
        provider.depth = 1
        val children = root.listFiles()
        assertEquals(2, children.size)
        val book = children.first { !it.isDirectory }
        assertEquals("/root/book0.epub", book.path)
        assertEquals(123L, book.size)
        assertEquals(456L, book.lastModified)
        assertEquals(setOf("book0.epub", "book1.epub"), root.walk().map { it.name }.toSet())
        val walked = root.walk(includeDirectories = true)
        assertEquals(3, walked.size)
        assertTrue(walked.any { it.isDirectory && it.name == "dir1" })
        assertEquals(0, provider.openCursors)
    }

    class DirectoryProvider : ContentProvider() {
        var depth = 0
        var cycle = false
        var queries = 0
        var openCursors = 0
        var maxOpenCursors = 0

        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): Cursor {
            check(uri.lastPathSegment == "children") { "Unexpected metadata query: $uri" }
            queries++
            openCursors++
            maxOpenCursors = maxOf(maxOpenCursors, openCursors)
            val id = DocumentsContract.getDocumentId(uri)
            val level = if (id == "root") 0 else id.removePrefix("dir").toInt()
            return object : MatrixCursor(projection!!) {
                override fun close() {
                    if (!isClosed) openCursors--
                    super.close()
                }
            }.apply {
                fun row(id: String, name: String, directory: Boolean) {
                    val values = mapOf<String, Any>(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID to id,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME to name,
                        DocumentsContract.Document.COLUMN_SIZE to 123L,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED to 456L,
                        DocumentsContract.Document.COLUMN_MIME_TYPE to
                            if (directory) DocumentsContract.Document.MIME_TYPE_DIR else "application/epub+zip"
                    )
                    addRow(projection.map { values[it] }.toTypedArray())
                }
                row("book$level", "book$level.epub", false)
                if (cycle) row("root", "root", true)
                else if (level < depth) row("dir${level + 1}", "dir${level + 1}", true)
            }
        }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
