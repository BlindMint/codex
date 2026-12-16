/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

@file:Suppress("UnusedVariable", "unused")

package us.blindmint.codex.ui.main

import android.annotation.SuppressLint
import android.content.Intent
import android.database.CursorWindow
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.internal.immutableListOf
import us.blindmint.codex.R
import us.blindmint.codex.data.util.ExternalFileImportHelper
import us.blindmint.codex.domain.library.book.Book
import us.blindmint.codex.domain.file.CachedFile
import us.blindmint.codex.domain.file.CachedFileCompat
import us.blindmint.codex.domain.library.book.NullableBook
import us.blindmint.codex.domain.navigator.NavigatorItem
import us.blindmint.codex.domain.navigator.StackEvent
import us.blindmint.codex.domain.repository.BookRepository
import us.blindmint.codex.domain.ui.isDark
import us.blindmint.codex.domain.ui.isPureDark
import us.blindmint.codex.domain.use_case.book.FindExistingBook
import us.blindmint.codex.domain.use_case.book.GetBookByContentHash
import us.blindmint.codex.domain.use_case.book.GetBookByFilePath
import us.blindmint.codex.domain.use_case.book.InsertBook
import us.blindmint.codex.domain.use_case.file_system.GetBookFromFile
import us.blindmint.codex.domain.util.ContentHasher
import us.blindmint.codex.ui.reader.ReaderScreen
import us.blindmint.codex.presentation.core.components.navigation_bar.NavigationBar
import us.blindmint.codex.presentation.core.components.navigation_rail.NavigationRail
import us.blindmint.codex.presentation.main.MainActivityKeyboardManager
import us.blindmint.codex.presentation.navigator.LocalNavigator
import us.blindmint.codex.presentation.navigator.Navigator
import us.blindmint.codex.presentation.navigator.NavigatorTabs
import us.blindmint.codex.presentation.navigator.rememberNavigator
import us.blindmint.codex.ui.browse.BrowseModel
import us.blindmint.codex.ui.browse.BrowseScreen
import us.blindmint.codex.ui.history.HistoryModel
import us.blindmint.codex.ui.history.HistoryScreen
import us.blindmint.codex.ui.library.LibraryModel
import us.blindmint.codex.ui.library.LibraryScreen
import us.blindmint.codex.ui.settings.SettingsModel
import us.blindmint.codex.ui.settings.SettingsScreen
import us.blindmint.codex.ui.start.StartScreen
import us.blindmint.codex.ui.theme.CodexTheme
import us.blindmint.codex.ui.theme.Transitions
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Field
import java.util.UUID
import javax.inject.Inject


@SuppressLint("DiscouragedPrivateApi")
@AndroidEntryPoint
class MainActivity : AppCompatActivity() {
    // Creating an instance of Models
    private val mainModel: MainModel by viewModels()
    private val settingsModel: SettingsModel by viewModels()

    // Injected use cases for handling file intents
    @Inject lateinit var getBookFromFile: GetBookFromFile
    @Inject lateinit var insertBook: InsertBook
    @Inject lateinit var findExistingBook: FindExistingBook
    @Inject lateinit var getBookByContentHash: GetBookByContentHash
    @Inject lateinit var bookRepository: BookRepository

    // Mutex to serialize file import operations and orphan cleanup
    private val fileImportMutex = Mutex()

    // One-shot events for external file imports (toasts vs book navigation)
    private val fileImportEvents = Channel<FileImportEvent>(Channel.BUFFERED)

    private sealed interface FileImportEvent {
        data class StatusMessage(val message: String, val isLong: Boolean = false) : FileImportEvent
        data class OpenBook(val bookId: Int, val message: String?) : FileImportEvent
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Splash screen
        installSplashScreen().apply {
            setKeepOnScreenCondition {
                !mainModel.isReady.value
            }
        }

        // Default super
        super.onCreate(savedInstanceState)

        // Handle file open intent only on fresh launches, not recreations or Recents relaunches
        val launchedFromHistory =
            ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !launchedFromHistory) {
            handleIncomingIntent(intent)
        }

        // Clean up orphaned files in imports folder (serialized with fileImportMutex)
        cleanupOrphanedImports()

        // Bigger Cursor size for Room
        try {
            val field: Field = CursorWindow::class.java.getDeclaredField("sCursorWindowSize")
            field.isAccessible = true
            field.set(null, 20 * 1024 * 1024)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        // Initializing the MainModel
        mainModel.init(settingsModel.isReady)

        // Edge to edge
        enableEdgeToEdge()
        WindowCompat.setDecorFitsSystemWindows(window, false)

        setContent {
            // Initializing Screen Models
            val libraryModel = hiltViewModel<LibraryModel>()
            val historyModel = hiltViewModel<HistoryModel>()
            val browseModel = hiltViewModel<BrowseModel>()

            val state = mainModel.state.collectAsStateWithLifecycle()
            val isLoaded = mainModel.isReady.collectAsStateWithLifecycle()

            val tabs = immutableListOf(
                NavigatorItem(
                    screen = LibraryScreen,
                    title = R.string.library_screen,
                    tooltip = R.string.library_content_desc,
                    selectedIcon = R.drawable.library_filled,
                    unselectedIcon = R.drawable.library_outlined
                ),
                NavigatorItem(
                    screen = HistoryScreen,
                    title = R.string.history_screen,
                    tooltip = R.string.history_content_desc,
                    selectedIcon = R.drawable.history_filled,
                    unselectedIcon = R.drawable.history_outlined
                ),
                NavigatorItem(
                    screen = BrowseScreen,
                    title = R.string.browse_screen,
                    tooltip = R.string.browse_content_desc,
                    selectedIcon = R.drawable.discover_filled,
                    unselectedIcon = R.drawable.discover_outlined
                ),
                NavigatorItem(
                    screen = SettingsScreen,
                    title = R.string.settings_screen,
                    tooltip = R.string.settings_screen,
                    selectedIcon = R.drawable.settings_filled,
                    unselectedIcon = R.drawable.settings_outlined
                )
            )

            MainActivityKeyboardManager()

            if (isLoaded.value) {
                // Perform initial color preset selection based on system theme
                val isDarkTheme = isSystemInDarkTheme()
                LaunchedEffect(Unit) {
                    settingsModel.performInitialColorPresetSelection(isDarkTheme)
                }





                val initialScreen = if (state.value.showStartScreen) StartScreen
                else LibraryScreen
                val activityNavigator = rememberNavigator(initialScreen = initialScreen)

                LaunchedEffect(activityNavigator) {
                    fileImportEvents.receiveAsFlow().collect { event ->
                        when (event) {
                            is FileImportEvent.StatusMessage -> {
                                Toast.makeText(
                                    this@MainActivity,
                                    event.message,
                                    if (event.isLong) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                                ).show()
                            }

                            is FileImportEvent.OpenBook -> {
                                if (event.bookId > 0) {
                                    event.message?.let {
                                        Toast.makeText(this@MainActivity, it, Toast.LENGTH_SHORT).show()
                                    }
                                    LibraryScreen.refreshListChannel.trySend(0L)
                                    HistoryScreen.insertHistoryChannel.trySend(event.bookId)
                                    activityNavigator.popToRootAndPush(ReaderScreen(event.bookId))
                                }
                            }
                        }
                    }
                }

                CodexTheme(
                    theme = state.value.theme,
                    isDark = state.value.darkTheme.isDark(),
                    isPureDark = state.value.pureDark.isPureDark(this),
                    themeContrast = state.value.themeContrast
                ) {
                    Navigator(
                        initialScreen = initialScreen,
                        transitionSpec = { lastEvent ->
                            val initialScreen = this.initialState
                            val targetScreen = this.targetState
                            val isReaderScreen = targetScreen is us.blindmint.codex.ui.reader.ReaderScreen ||
                                                 targetScreen is us.blindmint.codex.ui.reader.SpeedReadingScreen

                            // When switching between reader screens (e.g., opening a new book
                            // from file manager while another is open), use an instant transition.
                            // Both compositions share the same ReaderModel ViewModel, so if they
                            // coexist during an animated transition they interfere with each other.
                            val isReaderToReader =
                                (initialScreen is us.blindmint.codex.ui.reader.ReaderScreen ||
                                 initialScreen is us.blindmint.codex.ui.reader.SpeedReadingScreen) &&
                                isReaderScreen

                            if (isReaderToReader) {
                                androidx.compose.animation.EnterTransition.None
                                    .togetherWith(androidx.compose.animation.ExitTransition.None)
                            } else when (lastEvent) {
                                 StackEvent.Default -> {
                                     if (isReaderScreen) {
                                         Transitions.FadeTransitionIn
                                             .togetherWith(Transitions.FadeTransitionOut)
                                     } else {
                                         Transitions.FadeTransitionIn
                                             .togetherWith(Transitions.FadeTransitionOut)
                                     }
                                 }

                                 StackEvent.Pop -> {
                                     if (isReaderScreen) {
                                         Transitions.FadeTransitionIn
                                             .togetherWith(Transitions.FadeTransitionOut)
                                     } else {
                                         Transitions.FadeTransitionIn
                                             .togetherWith(Transitions.FadeTransitionOut)
                                     }
                                 }
                            }
                        },
                        contentKey = {
                            when (it) {
                                LibraryScreen, HistoryScreen, BrowseScreen, SettingsScreen -> "tabs"
                                else -> it
                            }
                        },
                        backHandlerEnabled = { it != StartScreen }
                     ) { screen ->
                        when (screen) {
                            LibraryScreen, HistoryScreen, BrowseScreen, SettingsScreen -> {
                                NavigatorTabs(
                                    currentTab = screen,
                                    transitionSpec = {
                                        Transitions.FadeTransitionIn
                                            .togetherWith(Transitions.FadeTransitionOut)
                                    },
                                    navigationBar = { NavigationBar(tabs = tabs) },
                                    navigationRail = { NavigationRail(tabs = tabs) }
                                ) { tab ->
                                    tab.Content()
                                }
                            }

                            else -> {
                                screen.Content()
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri: Uri? = when (intent?.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(
                intent,
                Intent.EXTRA_STREAM,
                Uri::class.java
            ) ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            else -> null
        }

        if (uri != null) {
            val intentMimeType = intent?.type
            val intentFlags = intent?.flags ?: 0
            lifecycleScope.launch(Dispatchers.IO) {
                processFileImport(uri, intentMimeType, intentFlags)
            }
        }
    }

    /**
     * Resolves a directly readable, persistently accessible on-device URI if possible so files
     * opened via "Open with Codex" load from their on-device location rather than copying into
     * app-private files/imports/. Returns null for temporary/one-shot URIs (e.g. email attachments)
     * that require an internal copy.
     */
    private fun resolvePersistentDirectUri(uri: Uri, intentFlags: Int): Uri? {
        if (uri.scheme == "file") {
            val localFile = uri.path?.let(::File) ?: return null
            return if (localFile.exists() && localFile.canRead()) uri else null
        }
        if (uri.scheme != "content") return null

        val persisted = contentResolver.persistedUriPermissions
        if (persisted.any { it.uri == uri && it.isReadPermission }) {
            return uri
        }

        // If the document lies inside an already-persisted SAF folder tree, build a tree-backed
        // document URI so Codex has persistent read access without duplicating the file.
        if (DocumentsContract.isDocumentUri(this, uri)) {
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
            if (!docId.isNullOrBlank()) {
                for (perm in persisted) {
                    if (!perm.isReadPermission || perm.uri.authority != uri.authority) continue
                    val treeDocId = runCatching {
                        DocumentsContract.getTreeDocumentId(perm.uri)
                    }.getOrNull() ?: continue
                    if (ExternalFileImportHelper.isDocumentIdUnderTree(treeDocId, docId)) {
                        val treeBackedUri = runCatching {
                            DocumentsContract.buildDocumentUriUsingTree(perm.uri, docId)
                        }.getOrNull() ?: continue
                        val readable = runCatching {
                            contentResolver.openInputStream(treeBackedUri)?.use { true } ?: false
                        }.getOrDefault(false)
                        if (readable) {
                            Log.i("MainActivity", "Resolved external URI via persisted folder tree: $treeBackedUri")
                            return treeBackedUri
                        }
                    }
                }
            }
        }

        // Otherwise, if the sender explicitly granted a persistable URI permission, persist it.
        val isPersistable = (intentFlags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0
        if (isPersistable) {
            val persistedNow = try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
                true
            } catch (e: Exception) {
                Log.d("MainActivity", "URI does not allow persistable read grant: $uri (${e.message})")
                false
            }
            if (persistedNow) {
                Log.i("MainActivity", "Persisted direct read permission for external URI: $uri")
                return uri
            }
        }

        return null
    }

    private fun resolveFileSize(uri: Uri): Long {
        if (uri.scheme == "file") {
            return uri.path?.let { File(it).length() } ?: 0L
        }
        try {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        return cursor.getLong(idx)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("MainActivity", "Could not resolve file size from URI: $uri", e)
        }
        return 0L
    }

    /**
     * Resolves the display name for a content URI by querying the content resolver.
     * Falls back to the URI's last path segment or a generated name.
     */
    private fun resolveFileName(uri: Uri): String {
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = cursor.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("MainActivity", "Could not resolve file name from URI: $uri", e)
        }
        return uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: "import_${System.currentTimeMillis()}"
    }

    private suspend fun processFileImport(
        uri: Uri,
        intentMimeType: String?,
        intentFlags: Int = 0
    ) = withContext(Dispatchers.IO) {
        fileImportMutex.withLock {
            var tempFile: File? = null
            var targetFile: File? = null
            try {
                fileImportEvents.trySend(
                    FileImportEvent.StatusMessage(getString(R.string.hashing_book))
                )

                val rawName = resolveFileName(uri)
                val sanitizedName = ExternalFileImportHelper.sanitizeFileName(
                    rawName = rawName,
                    fallbackBase = "import_${System.currentTimeMillis()}"
                )

                // Prefer loading directly from the on-device URI whenever persistent read access
                // is available, avoiding redundant copies into app-private files/imports/.
                val directUri = resolvePersistentDirectUri(uri, intentFlags)
                if (directUri != null) {
                    val directPath = if (directUri.scheme == "file") {
                        directUri.path ?: directUri.toString()
                    } else {
                        directUri.toString()
                    }
                    val directSize = resolveFileSize(directUri)

                    val existingDirect = bookRepository.findExistingBook(directPath, sanitizedName, directSize)
                    if (existingDirect != null) {
                        fileImportEvents.trySend(
                            FileImportEvent.OpenBook(
                                bookId = existingDirect.id,
                                message = getString(R.string.opening_existing_book, existingDirect.title)
                            )
                        )
                        return@withLock
                    }

                    val directHash = runCatching {
                        if (directUri.scheme == "file") {
                            ContentHasher.computePartialHash(File(directPath))
                        } else {
                            ContentHasher.computePartialHash(this@MainActivity, directUri)
                        }
                    }.getOrNull().orEmpty()

                    if (directHash.isNotEmpty()) {
                        val existingByHash = getBookByContentHash.execute(directHash)
                        if (existingByHash != null &&
                            (existingByHash.fileSize <= 0L || directSize <= 0L || existingByHash.fileSize == directSize)
                        ) {
                            if (bookRepository.isManagedImportPath(existingByHash.filePath)) {
                                if (bookRepository.relinkManagedImportBook(
                                        existingBook = existingByHash,
                                        newFilePath = directPath,
                                        newFileName = sanitizedName,
                                        contentHash = directHash,
                                        fileSize = directSize
                                    )
                                ) {
                                    LibraryScreen.refreshListChannel.trySend(0)
                                }
                            }
                            fileImportEvents.trySend(
                                FileImportEvent.OpenBook(
                                    bookId = existingByHash.id,
                                    message = getString(R.string.opening_existing_book, existingByHash.title)
                                )
                            )
                            return@withLock
                        }
                    }

                    val resolvedMime = contentResolver.getType(directUri)
                    val preferredMime = when {
                        ExternalFileImportHelper.inferExtensionFromMimeType(resolvedMime) != null -> resolvedMime
                        else -> intentMimeType
                    }
                    val directFileName = ExternalFileImportHelper.ensureSupportedExtension(
                        sanitizedName = sanitizedName,
                        mimeType = preferredMime,
                        header = ByteArray(0),
                        copiedFile = null
                    )

                    val directCachedFile = CachedFileCompat.fromUri(
                        context = this@MainActivity,
                        uri = directUri,
                        builder = CachedFileCompat.build(
                            name = directFileName,
                            path = directPath,
                            size = directSize,
                            isDirectory = false
                        )
                    )
                    val directResult = getBookFromFile.execute(directCachedFile)
                    if (directResult is NullableBook.NotNull) {
                        val bookTitle = directResult.bookWithCover!!.book.title
                        val bookWithDirectPath = directResult.bookWithCover.copy(
                            book = directResult.bookWithCover.book.copy(
                                filePath = directPath,
                                contentHash = directHash,
                                fileSize = directSize
                            )
                        )
                        insertBook.execute(bookWithDirectPath)
                        val newBook = bookRepository.getBookByFilePath(directPath)
                            ?: directHash.takeIf { it.isNotEmpty() }?.let { getBookByContentHash.execute(it) }
                        if (newBook != null) {
                            fileImportEvents.trySend(
                                FileImportEvent.OpenBook(
                                    bookId = newBook.id,
                                    message = getString(R.string.book_added, bookTitle)
                                )
                            )
                            return@withLock
                        }
                    }
                }

                val importsDir = File(filesDir, "imports")
                if (!importsDir.exists()) importsDir.mkdirs()

                tempFile = File(importsDir, "${UUID.randomUUID()}.tmp")

                // Open the external URI once: copy to temp storage while computing the 64 KB
                // partial hash and capturing header bytes for format sniffing.
                val copyResult = contentResolver.openInputStream(uri)?.use { input ->
                    BufferedOutputStream(FileOutputStream(tempFile)).use { output ->
                        ContentHasher.copyAndComputePartialHash(input, output)
                    }
                }

                if (copyResult == null || copyResult.totalBytes <= 0L) {
                    tempFile.delete()
                    fileImportEvents.trySend(
                        FileImportEvent.StatusMessage(
                            getString(R.string.error_something_went_wrong),
                            isLong = true
                        )
                    )
                    return@withLock
                }

                val existingByHash = getBookByContentHash.execute(copyResult.partialHash)
                if (existingByHash != null &&
                    (existingByHash.fileSize <= 0L || existingByHash.fileSize == copyResult.totalBytes)
                ) {
                    tempFile.delete()
                    fileImportEvents.trySend(
                        FileImportEvent.OpenBook(
                            bookId = existingByHash.id,
                            message = getString(R.string.opening_existing_book, existingByHash.title)
                        )
                    )
                    return@withLock
                }

                val resolvedMime = contentResolver.getType(uri)
                val preferredMime = when {
                    ExternalFileImportHelper.inferExtensionFromMimeType(resolvedMime) != null -> resolvedMime
                    else -> intentMimeType
                }
                val finalFileName = ExternalFileImportHelper.ensureSupportedExtension(
                    sanitizedName = sanitizedName,
                    mimeType = preferredMime,
                    header = copyResult.headerBytes,
                    copiedFile = tempFile
                )

                targetFile = File(importsDir, "${UUID.randomUUID()}_$finalFileName")
                if (!tempFile.renameTo(targetFile)) {
                    tempFile.delete()
                    fileImportEvents.trySend(
                        FileImportEvent.StatusMessage(
                            getString(R.string.error_something_went_wrong),
                            isLong = true
                        )
                    )
                    return@withLock
                }
                tempFile = null

                val importCachedFile = CachedFileCompat.fromUri(
                    context = this@MainActivity,
                    uri = Uri.fromFile(targetFile),
                    builder = CachedFileCompat.build(
                        name = finalFileName,
                        path = targetFile.absolutePath,
                        size = copyResult.totalBytes,
                        lastModified = targetFile.lastModified(),
                        isDirectory = false
                    )
                )

                val result = getBookFromFile.execute(importCachedFile)
                when (result) {
                    is NullableBook.NotNull -> {
                        val bookTitle = result.bookWithCover!!.book.title
                        val bookWithCorrectPath = result.bookWithCover.copy(
                            book = result.bookWithCover.book.copy(
                                filePath = targetFile.absolutePath,
                                contentHash = copyResult.partialHash,
                                fileSize = copyResult.totalBytes
                            )
                        )
                        insertBook.execute(bookWithCorrectPath)
                        val newBook = bookRepository.getBookByFilePath(targetFile.absolutePath)
                            ?: getBookByContentHash.execute(copyResult.partialHash)
                        if (newBook != null) {
                            targetFile = null // Persisted cleanly; do not delete in catch
                            fileImportEvents.trySend(
                                FileImportEvent.OpenBook(
                                    bookId = newBook.id,
                                    message = getString(R.string.book_added, bookTitle)
                                )
                            )
                        } else {
                            targetFile.delete()
                            fileImportEvents.trySend(
                                FileImportEvent.StatusMessage(
                                    getString(R.string.error_something_went_wrong),
                                    isLong = true
                                )
                            )
                        }
                    }

                    is NullableBook.Null -> {
                        targetFile.delete()
                        fileImportEvents.trySend(
                            FileImportEvent.StatusMessage(
                                result.message?.asString(this@MainActivity)
                                    ?: getString(R.string.error_something_went_wrong),
                                isLong = true
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
                tempFile?.delete()
                targetFile?.delete()
                fileImportEvents.trySend(
                    FileImportEvent.StatusMessage(
                        getString(R.string.error_something_went_wrong),
                        isLong = true
                    )
                )
            }
        }
    }

    /**
     * Removes orphaned files from the imports folder.
     * Files not referenced by any book in the database are deleted.
     * Serialized with [fileImportMutex] so active imports are never deleted mid-copy/parse.
     */
    private fun cleanupOrphanedImports() {
        lifecycleScope.launch(Dispatchers.IO) {
            CachedFile.evictCacheIfNeeded(cacheDir)
            fileImportMutex.withLock {
                try {
                    val importsDir = File(filesDir, "imports")
                    if (!importsDir.exists() || !importsDir.isDirectory) {
                        return@withLock
                    }

                    val importFiles = importsDir.listFiles() ?: return@withLock
                    if (importFiles.isEmpty()) {
                        return@withLock
                    }

                    val existingPathsAndHashes = bookRepository.getAllFilePathsAndHashes()
                    val validPaths = existingPathsAndHashes.map { it.first }.toSet()

                    var deletedCount = 0
                    importFiles.forEach { file ->
                        if (file.name.endsWith(".tmp")) return@forEach
                        val filePath = file.absolutePath
                        if (filePath !in validPaths) {
                            if (file.delete()) {
                                deletedCount++
                            }
                        }
                    }

                    if (deletedCount > 0) {
                        Log.i("MainActivity", "Cleaned up $deletedCount orphaned import files")
                    }
                } catch (e: Exception) {
                    Log.e("MainActivity", "Error cleaning up orphaned imports", e)
                }
            }
        }
    }
}