/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.import_progress

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import us.blindmint.codex.domain.import_progress.ImportOperation
import us.blindmint.codex.domain.import_progress.ImportStatus
import us.blindmint.codex.domain.use_case.book.BulkImportBooksFromFolder
import us.blindmint.codex.domain.use_case.book.BulkImportCodexDirectoryUseCase
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ImportProgressViewModel"

/**
 * App-level service for managing import operations.
 * Maintains import state across screen transitions and configuration changes.
 * Singleton-scoped to survive throughout app lifecycle.
 */
@Singleton
class ImportProgressService @Inject constructor(
    private val bulkImportBooksFromFolder: BulkImportBooksFromFolder,
    private val bulkImportCodexDirectoryUseCase: BulkImportCodexDirectoryUseCase
) {
    private val coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()

    private val _importOperations = MutableStateFlow<List<ImportOperation>>(emptyList())
    val importOperations: StateFlow<List<ImportOperation>> = _importOperations.asStateFlow()

    val isImporting: StateFlow<Boolean> = _importOperations
        .map { ops ->
            ops.any { it.status == ImportStatus.STARTING || it.status == ImportStatus.IN_PROGRESS }
        }
        .stateIn(coroutineScope, SharingStarted.Eagerly, false)

    private fun updateOperation(operationId: String, transform: (ImportOperation) -> ImportOperation) {
        _importOperations.update { ops ->
            ops.map { op -> if (op.id == operationId) transform(op) else op }
        }
    }

    private fun scheduleAutoClear(operationId: String, delayMs: Long) {
        coroutineScope.launch {
            delay(delayMs)
            clearOperation(operationId)
        }
    }

    /**
     * Start importing books from a folder.
     * Creates a new import operation and begins the import process.
     */
    fun startImport(folderUri: Uri, folderName: String, folderPath: String, onComplete: (suspend () -> Unit)? = null) {
        val operationId = UUID.randomUUID().toString()
        val operation = ImportOperation(
            id = operationId,
            folderName = folderName,
            folderPath = folderPath,
            folderUri = folderUri,
            totalBooks = 0,
            currentProgress = 0,
            status = ImportStatus.STARTING,
            currentFile = ""
        )

        _importOperations.update { it + operation }

        val job = coroutineScope.launch {
            try {
                bulkImportBooksFromFolder.execute(
                    folderUri = folderUri,
                    onProgress = { progress ->
                        updateOperation(operationId) { op ->
                            op.copy(
                                status = ImportStatus.IN_PROGRESS,
                                totalBooks = progress.total,
                                currentProgress = progress.current,
                                currentFile = progress.currentFile
                            )
                        }
                    }
                )

                updateOperation(operationId) { it.copy(status = ImportStatus.COMPLETED) }
                onComplete?.invoke()
                scheduleAutoClear(operationId, 2000L)
            } catch (_: CancellationException) {
                updateOperation(operationId) { it.copy(status = ImportStatus.CANCELLED) }
                scheduleAutoClear(operationId, 2000L)
            } catch (e: Exception) {
                updateOperation(operationId) { op ->
                    op.copy(
                        status = ImportStatus.FAILED,
                        errorMessage = e.message ?: "Unknown error"
                    )
                }
                scheduleAutoClear(operationId, 5000L)
            } finally {
                activeJobs.remove(operationId)
            }
        }
        activeJobs[operationId] = job
    }

    /**
     * Cancel an ongoing import operation and stop its running coroutine job.
     */
    fun cancelImport(operationId: String) {
        activeJobs.remove(operationId)?.cancel()
        updateOperation(operationId) { it.copy(status = ImportStatus.CANCELLED) }
        scheduleAutoClear(operationId, 2000L)
    }

    /**
     * Clear a completed/failed import operation from the list.
     */
    fun clearOperation(operationId: String) {
        _importOperations.update { ops -> ops.filter { it.id != operationId } }
    }

    /**
     * Clear all operations.
     */
    fun clearAllOperations() {
        _importOperations.update { emptyList() }
    }

    /**
     * Get a specific operation by ID.
     */
    fun getOperation(operationId: String): ImportOperation? {
        return _importOperations.value.find { it.id == operationId }
    }

    /**
     * Start importing books from Codex Directory.
     * Mirrors local folder import behavior with proper progress tracking.
     */
    fun startCodexImport(folderPath: String, folderName: String, onComplete: (suspend () -> Unit)? = null) {
        val operationId = UUID.randomUUID().toString()
        val operation = ImportOperation(
            id = operationId,
            folderName = "Codex Directory",
            folderPath = folderPath,
            folderUri = Uri.EMPTY,
            totalBooks = 0,
            currentProgress = 0,
            status = ImportStatus.STARTING,
            currentFile = ""
        )

        _importOperations.update { it + operation }

        val job = coroutineScope.launch {
            try {
                bulkImportCodexDirectoryUseCase.execute(
                    onProgress = { progress ->
                        updateOperation(operationId) { op ->
                            op.copy(
                                status = ImportStatus.IN_PROGRESS,
                                totalBooks = progress.total,
                                currentProgress = progress.current,
                                currentFile = progress.currentFile
                            )
                        }
                    }
                )

                updateOperation(operationId) { it.copy(status = ImportStatus.COMPLETED) }
                onComplete?.invoke()
                scheduleAutoClear(operationId, 2000L)
            } catch (_: CancellationException) {
                updateOperation(operationId) { it.copy(status = ImportStatus.CANCELLED) }
                scheduleAutoClear(operationId, 2000L)
            } catch (e: Exception) {
                updateOperation(operationId) { op ->
                    op.copy(
                        status = ImportStatus.FAILED,
                        errorMessage = e.message ?: "Unknown error"
                    )
                }
                scheduleAutoClear(operationId, 5000L)
            } finally {
                activeJobs.remove(operationId)
            }
        }
        activeJobs[operationId] = job
    }
}

/**
 * ViewModel wrapper for composables to access ImportProgressService.
 */
@HiltViewModel
class ImportProgressViewModel @Inject constructor(
    private val importProgressService: ImportProgressService
) : ViewModel() {

    val importOperations = importProgressService.importOperations
    val isImporting = importProgressService.isImporting

    fun startImport(folderUri: Uri, folderName: String, folderPath: String, onComplete: (suspend () -> Unit)? = null) =
        importProgressService.startImport(folderUri, folderName, folderPath, onComplete)

    fun startCodexImport(folderPath: String, folderName: String) =
        importProgressService.startCodexImport(folderPath, folderName)

    fun cancelImport(operationId: String) =
        importProgressService.cancelImport(operationId)

    fun clearOperation(operationId: String) =
        importProgressService.clearOperation(operationId)

    fun clearAllOperations() =
        importProgressService.clearAllOperations()

    fun getOperation(operationId: String) =
        importProgressService.getOperation(operationId)
}
