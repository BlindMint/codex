package us.blindmint.codex.domain.file

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class CachedFileCacheTest {

    @Test
    fun `rawFile does not collide for same-length filenames in long directory paths`() {
        val context = RuntimeEnvironment.getApplication()
        val blobProvider = registerBlobProvider("test.comics", context)

        val longDir = "/storage/emulated/0/default-sync/Comics/Jujutsu Kaisen/Jujutsu Kaisen Vol. 00-31"
        val tree = DocumentsContract.buildTreeDocumentUri("test.comics", "comics")

        val volumes = listOf("v06", "v00", "v01", "v12")
        val cachedFiles = volumes.map { vol ->
            val name = "Jujutsu Kaisen $vol (2020) (Digital) (1r0n).cbz"
            val docId = "primary:default-sync/Comics/Jujutsu Kaisen/Jujutsu Kaisen Vol. 00-31/$name"
            val uri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
            val payload = "COMIC_CONTENT_$vol".toByteArray()
            blobProvider.files[uri] = BlobDocumentProvider.Entry(name, payload, lastModified = 1000L)
            CachedFile(
                context = context,
                uri = uri,
                builder = CachedFileBuilder(
                    name = name,
                    path = "$longDir/$name",
                    size = payload.size.toLong(),
                    lastModified = 1000L,
                    isDirectory = false
                )
            )
        }

        // Verify all paths share the same 80-char prefix and exact same length (the old collision trigger).
        val firstPrefix = cachedFiles.first().path.take(80)
        val firstLength = cachedFiles.first().path.length
        assertTrue(cachedFiles.all { it.path.take(80) == firstPrefix && it.path.length == firstLength })

        val rawFiles = cachedFiles.map { it.rawFile }
        assertTrue(rawFiles.all { it != null && it.exists() })
        assertEquals(volumes.size, rawFiles.map { it!!.absolutePath }.toSet().size)

        volumes.zip(rawFiles).forEach { (vol, rawFile) ->
            assertEquals("COMIC_CONTENT_$vol", rawFile!!.readText())
        }
    }

    @Test
    fun `rawFile refreshes cache when file metadata changes`() {
        val context = RuntimeEnvironment.getApplication()
        val blobProvider = registerBlobProvider("test.sync", context)

        val tree = DocumentsContract.buildTreeDocumentUri("test.sync", "comics")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Comics/vol01.cbz")

        val oldBytes = "OLD_ARCHIVE_BYTES".toByteArray()
        blobProvider.files[uri] = BlobDocumentProvider.Entry("vol01.cbz", oldBytes, lastModified = 1000L)
        val firstRead = CachedFile(
            context = context,
            uri = uri,
            builder = CachedFileBuilder("vol01.cbz", "/Comics/vol01.cbz", oldBytes.size.toLong(), 1000L, false)
        ).rawFile
        assertEquals("OLD_ARCHIVE_BYTES", firstRead!!.readText())

        val newBytes = "NEW_ARCHIVE_BYTES_V2".toByteArray()
        blobProvider.files[uri] = BlobDocumentProvider.Entry("vol01.cbz", newBytes, lastModified = 2000L)
        val secondRead = CachedFile(
            context = context,
            uri = uri,
            builder = CachedFileBuilder("vol01.cbz", "/Comics/vol01.cbz", newBytes.size.toLong(), 2000L, false)
        ).rawFile
        assertNotNull(secondRead)
        assertNotEquals(firstRead.absolutePath, secondRead!!.absolutePath)
        assertEquals("NEW_ARCHIVE_BYTES_V2", secondRead.readText())
    }

    @Test
    fun `rawFile does not collide when path is empty`() {
        val context = RuntimeEnvironment.getApplication()
        val blobProvider = registerBlobProvider("test.empty", context)

        val tree = DocumentsContract.buildTreeDocumentUri("test.empty", "root")
        val uriA = DocumentsContract.buildDocumentUriUsingTree(tree, "docA")
        val uriB = DocumentsContract.buildDocumentUriUsingTree(tree, "docB")
        blobProvider.files[uriA] = BlobDocumentProvider.Entry("a.cbz", "PAYLOAD_A".toByteArray(), 100L)
        blobProvider.files[uriB] = BlobDocumentProvider.Entry("b.cbz", "PAYLOAD_B".toByteArray(), 100L)

        val fileA = CachedFile(context, uriA, CachedFileBuilder("a.cbz", "", 9L, 100L, false)).rawFile
        val fileB = CachedFile(context, uriB, CachedFileBuilder("b.cbz", "", 9L, 100L, false)).rawFile

        assertNotEquals(fileA!!.absolutePath, fileB!!.absolutePath)
        assertEquals("PAYLOAD_A", fileA.readText())
        assertEquals("PAYLOAD_B", fileB.readText())
    }

    @Test
    fun `local file URI uses source file directly and supports openFileDescriptor`() {
        val context = RuntimeEnvironment.getApplication()
        val sourceFile = File.createTempFile("codex_local_test", ".cbz").apply {
            writeText("LOCAL_COMIC_DATA")
            deleteOnExit()
        }

        val cachedFile = CachedFile(
            context = context,
            uri = Uri.fromFile(sourceFile),
            builder = CachedFileBuilder(
                name = sourceFile.name,
                path = sourceFile.absolutePath,
                size = sourceFile.length(),
                lastModified = sourceFile.lastModified(),
                isDirectory = false
            )
        )

        assertEquals(sourceFile.absolutePath, cachedFile.rawFile!!.absolutePath)
        cachedFile.openFileDescriptor().use { pfd ->
            assertNotNull(pfd)
            assertEquals(sourceFile.length(), pfd!!.statSize)
        }
    }

    @Test
    fun `content URI supports direct openFileDescriptor without copying to cacheDir`() {
        val context = RuntimeEnvironment.getApplication()
        val blobProvider = registerBlobProvider("test.pfd", context)
        val tree = DocumentsContract.buildTreeDocumentUri("test.pfd", "comics")
        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "primary:Comics/vol06.cbz")
        val payload = "DIRECT_FD_COMIC_BYTES".toByteArray()
        blobProvider.files[uri] = BlobDocumentProvider.Entry("vol06.cbz", payload, lastModified = 500L)

        val cachedFile = CachedFile(
            context = context,
            uri = uri,
            builder = CachedFileBuilder("vol06.cbz", "/Comics/vol06.cbz", payload.size.toLong(), 500L, false)
        )

        cachedFile.openFileDescriptor().use { pfd ->
            assertNotNull(pfd)
            assertEquals(payload.size.toLong(), pfd!!.statSize)
            val content = ParcelFileDescriptor.AutoCloseInputStream(pfd).readBytes().decodeToString()
            assertEquals("DIRECT_FD_COMIC_BYTES", content)
        }
        assertTrue(context.cacheDir.listFiles()?.none { it.name.startsWith("cached_") } ?: true)
    }

    private fun registerBlobProvider(authority: String, context: Context): BlobDocumentProvider {
        val blobProvider = BlobDocumentProvider(context.cacheDir)
        blobProvider.attachInfo(context, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, blobProvider)
        return blobProvider
    }

    class BlobDocumentProvider(private val backingDir: File) : ContentProvider() {
        data class Entry(val name: String, val content: ByteArray, val lastModified: Long)

        val files = mutableMapOf<Uri, Entry>()

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            val entry = files[uri] ?: error("Unknown URI: $uri")
            val backingFile = File.createTempFile("provider_blob_", ".bin", backingDir).apply {
                writeBytes(entry.content)
                deleteOnExit()
            }
            return ParcelFileDescriptor.open(backingFile, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun query(
            uri: Uri, projection: Array<out String>?, selection: String?,
            selectionArgs: Array<out String>?, sortOrder: String?
        ): Cursor? {
            val entry = files[uri] ?: return null
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            return MatrixCursor(columns).apply {
                addRow(arrayOf<Any>(entry.name, entry.content.size.toLong(), entry.lastModified, "application/octet-stream"))
            }
        }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    }
}
