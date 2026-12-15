/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.browse.opds.model

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.cachedIn
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.content.Context
import us.blindmint.codex.data.local.dto.OpdsSourceEntity
import us.blindmint.codex.data.paging.OpdsPagingSource
import us.blindmint.codex.data.security.CredentialEncryptor
import us.blindmint.codex.domain.opds.OpdsEntry
import us.blindmint.codex.domain.opds.OpdsFeed
import us.blindmint.codex.domain.opds.OpdsUrlUtils
import us.blindmint.codex.domain.repository.BookRepository
import us.blindmint.codex.domain.repository.OpdsRepository
import us.blindmint.codex.domain.use_case.opds.ImportOpdsBookUseCase
import us.blindmint.codex.ui.library.LibraryScreen
import javax.inject.Inject
import dagger.hilt.android.qualifiers.ApplicationContext
import androidx.paging.PagingData

@HiltViewModel
class OpdsCatalogModel @Inject constructor(
    @ApplicationContext private val application: Context,
    private val opdsRepository: OpdsRepository,
    private val importOpdsBookUseCase: ImportOpdsBookUseCase,
    private val bookRepository: BookRepository
) : ViewModel() {

    private val _state = MutableStateFlow(OpdsCatalogState())
    val state = _state.asStateFlow()

    fun createPager(source: OpdsSourceEntity, feedUrl: String? = null): Flow<PagingData<OpdsEntry>> {
        val url = feedUrl ?: source.url

        val username = CredentialEncryptor.decryptCredential(application, source.usernameEncrypted)
        val password = CredentialEncryptor.decryptCredential(application, source.passwordEncrypted)

        return Pager(
            config = PagingConfig(
                pageSize = 20,
                prefetchDistance = 5,
                enablePlaceholders = false,
                initialLoadSize = 20,
                maxSize = 100
            ),
            pagingSourceFactory = {
                OpdsPagingSource(
                    opdsRepository = opdsRepository,
                    sourceUrl = url,
                    username = username,
                    password = password
                )
            }
        ).flow.cachedIn(viewModelScope)
    }

    fun createSearchPager(source: OpdsSourceEntity, query: String): Flow<PagingData<OpdsEntry>>? {
        if (query.isBlank()) return null

        val currentFeed = state.value.feed
        if (currentFeed == null) return null

        val openSearchLink = currentFeed.links.firstOrNull { link ->
            link.rel == "search" || link.rel == "opensearchdescription"
        }

        val baseUrl = currentFeed.sourceUrl
            ?: currentFeed.links.firstOrNull { it.rel == "self" }?.href
            ?: source.url

        val searchUrl = if (openSearchLink != null) {
            OpdsUrlUtils.buildSearchUrl(baseUrl, openSearchLink.href, query)
        } else {
            OpdsUrlUtils.buildSearchUrl(baseUrl, baseUrl, query)
        }

        val allowAuth = OpdsUrlUtils.shouldSendCredentials(searchUrl, source.url)
        val username = if (allowAuth) CredentialEncryptor.decryptCredential(application, source.usernameEncrypted) else null
        val password = if (allowAuth) CredentialEncryptor.decryptCredential(application, source.passwordEncrypted) else null

        return Pager(
            config = PagingConfig(
                pageSize = 20,
                prefetchDistance = 5,
                enablePlaceholders = false,
                initialLoadSize = 20,
                maxSize = 100
            ),
            pagingSourceFactory = {
                OpdsPagingSource(
                    opdsRepository = opdsRepository,
                    sourceUrl = searchUrl,
                    username = username,
                    password = password
                )
            }
        ).flow.cachedIn(viewModelScope)
    }

    fun updateDownloadDirectoryAccessible(accessible: Boolean) {
        if (_state.value.isDownloadDirectoryAccessible != accessible) {
            _state.value = _state.value.copy(isDownloadDirectoryAccessible = accessible)
        }
    }

    fun loadFeed(source: OpdsSourceEntity, url: String, isDownloadDirectoryAccessible: Boolean = true) {
        if (state.value.feed != null && state.value.feedUrl == url) {
            updateDownloadDirectoryAccessible(isDownloadDirectoryAccessible)
            return
        }

        _state.value = _state.value.copy(
            isLoading = true,
            error = null,
            feedUrl = url,
            isDownloadDirectoryAccessible = isDownloadDirectoryAccessible
        )
        viewModelScope.launch {
            try {
                val (username, password) = withContext(Dispatchers.IO) {
                    CredentialEncryptor.decryptCredential(application, source.usernameEncrypted) to
                        CredentialEncryptor.decryptCredential(application, source.passwordEncrypted)
                }
                _state.value = _state.value.copy(username = username, password = password)
                val feed = opdsRepository.fetchFeed(url, username, password)
                _state.value = _state.value.copy(
                    isLoading = false,
                    feed = feed
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(isLoading = false, error = e.message)
            }
        }
    }

    fun downloadBook(entry: OpdsEntry, source: OpdsSourceEntity, onSuccess: () -> Unit) {
        _state.value = _state.value.copy(isDownloading = true, downloadProgress = 0f, downloadError = null)

        viewModelScope.launch {
            try {
                val (username, password) = withContext(Dispatchers.IO) {
                    CredentialEncryptor.decryptCredential(application, source.usernameEncrypted) to
                        CredentialEncryptor.decryptCredential(application, source.passwordEncrypted)
                }
                val bookWithCover = importOpdsBookUseCase(
                    opdsEntry = entry,
                    sourceUrl = source.url,
                    username = username,
                    password = password,
                    onProgress = { progress ->
                        _state.value = _state.value.copy(downloadProgress = progress)
                    },
                    sourceId = source.id
                )
                if (bookWithCover != null) {
                    try {
                        bookRepository.insertBook(bookWithCover)
                        LibraryScreen.refreshListChannel.trySend(0)
                        _state.value = _state.value.copy(isDownloading = false, downloadProgress = 0f)
                        onSuccess()
                    } catch (e: Exception) {
                        _state.value = _state.value.copy(
                            isDownloading = false,
                            downloadProgress = 0f,
                            downloadError = "Failed to save book to database"
                        )
                    }
                } else {
                    _state.value = _state.value.copy(
                        isDownloading = false,
                        downloadProgress = 0f,
                        downloadError = "Failed to download book"
                    )
                }
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isDownloading = false,
                    downloadProgress = 0f,
                    downloadError = "Download failed: ${e.message ?: "Unknown error"}"
                )
            }
        }
    }

    fun clearDownloadError() {
        _state.value = _state.value.copy(downloadError = null)
    }

    fun search(query: String, source: OpdsSourceEntity) {
        println("DEBUG: OpdsCatalogModel.search called with query: $query")
        if (query.isBlank()) {
            loadFeed(source, source.url)
            return
        }

        val currentFeed = state.value.feed
        if (currentFeed == null) {
            _state.value = _state.value.copy(error = "No feed loaded to search in")
            return
        }

        val username = CredentialEncryptor.decryptCredential(application, source.usernameEncrypted)
        val password = CredentialEncryptor.decryptCredential(application, source.passwordEncrypted)

        _state.value = _state.value.copy(isLoading = true, error = null)
        viewModelScope.launch {
            try {
                println("DEBUG: Calling opdsRepository.search...")
                val searchFeed = opdsRepository.search(currentFeed, query, username, password)
                println("DEBUG: Search completed, entries: ${searchFeed.entries.size}")
                _state.value = _state.value.copy(isLoading = false, feed = searchFeed)
                println("DEBUG: Search state updated")
            } catch (e: Exception) {
                println("DEBUG: Search failed: ${e.message}")
                _state.value = _state.value.copy(isLoading = false, error = e.message)
            }
        }
    }

    fun toggleSelectionMode() {
        _state.value = _state.value.copy(
            isSelectionMode = !_state.value.isSelectionMode,
            selectedBooks = if (_state.value.isSelectionMode) emptySet() else _state.value.selectedBooks
        )
    }

    fun toggleBookSelection(bookId: String) {
        val currentSelection = _state.value.selectedBooks
        val newSelection = if (currentSelection.contains(bookId)) {
            currentSelection - bookId
        } else {
            currentSelection + bookId
        }
        _state.value = _state.value.copy(selectedBooks = newSelection)
    }

    fun selectAllBooks() {
        val allBookIds = _state.value.feed?.entries
            ?.filter { entry ->
                entry.links.any { link ->
                    link.rel == "http://opds-spec.org/acquisition" ||
                        link.rel?.startsWith("http://opds-spec.org/acquisition/") == true
                }
            }
            ?.map { it.id }
            ?.toSet() ?: emptySet()
        _state.value = _state.value.copy(selectedBooks = allBookIds)
    }

    fun clearSelection() {
        _state.value = _state.value.copy(selectedBooks = emptySet())
    }

    fun downloadSelectedBooks(source: OpdsSourceEntity, onComplete: () -> Unit) {
        val selectedEntries = _state.value.feed?.entries?.filter { it.id in _state.value.selectedBooks } ?: emptyList()
        if (selectedEntries.isEmpty()) return

        _state.value = _state.value.copy(isDownloading = true, downloadProgress = 0f)
        viewModelScope.launch {
            val (username, password) = withContext(Dispatchers.IO) {
                CredentialEncryptor.decryptCredential(application, source.usernameEncrypted) to
                    CredentialEncryptor.decryptCredential(application, source.passwordEncrypted)
            }
            var completed = 0
            val total = selectedEntries.size

            selectedEntries.forEach { entry ->
                try {
                    val bookWithCover = importOpdsBookUseCase(
                        opdsEntry = entry,
                        sourceUrl = source.url,
                        username = username,
                        password = password,
                        sourceId = source.id
                    )
                    if (bookWithCover != null) {
                        bookRepository.insertBook(bookWithCover)
                    }
                    completed++
                    _state.value = _state.value.copy(downloadProgress = completed.toFloat() / total.toFloat())
                } catch (_: Exception) {
                    completed++
                    _state.value = _state.value.copy(downloadProgress = completed.toFloat() / total.toFloat())
                }
            }

            _state.value = _state.value.copy(isDownloading = false, downloadProgress = 0f, selectedBooks = emptySet(), isSelectionMode = false)
            LibraryScreen.refreshListChannel.trySend(0)
            onComplete()
        }
    }
}
