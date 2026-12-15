/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.ui.settings.opds

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import us.blindmint.codex.data.local.dto.OpdsSourceEntity
import us.blindmint.codex.data.local.dto.OpdsSourceStatus
import us.blindmint.codex.data.local.room.OpdsSourceDao
import us.blindmint.codex.data.security.CredentialEncryptor
import us.blindmint.codex.domain.repository.OpdsRepository
import us.blindmint.codex.domain.storage.CodexDirectoryManager
import us.blindmint.codex.domain.backup.OpdsSourceData
import us.blindmint.codex.domain.backup.CodexBackup
import us.blindmint.codex.domain.use_case.opds.RefreshAllBooksFromOpdsSource
import javax.inject.Inject

@HiltViewModel
class OpdsSourcesModel @Inject constructor(
    private val application: Application,
    private val opdsSourceDao: OpdsSourceDao,
    private val opdsRepository: OpdsRepository,
    private val codexDirectoryManager: CodexDirectoryManager,
    private val refreshAllBooksFromOpdsSource: RefreshAllBooksFromOpdsSource
) : ViewModel() {

    private val _state = MutableStateFlow(OpdsSourcesState())
    val state = _state.asStateFlow()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    init {
        viewModelScope.launch {
            migrateLegacyOpdsDatabaseIfPresent()
            loadOpdsSources()
        }
    }

    /**
     * One-time migration for users who previously saved OPDS sources in the legacy
     * split-brain "book_database" SQLite file before unification into "book_db".
     */
    internal suspend fun migrateLegacyOpdsDatabaseIfPresent() = withContext(Dispatchers.IO) {
        val legacyFile = application.getDatabasePath("book_database")
        if (!legacyFile.exists()) return@withContext

        try {
            val legacySources = mutableListOf<OpdsSourceEntity>()
            SQLiteDatabase.openDatabase(
                legacyFile.path,
                null,
                SQLiteDatabase.OPEN_READONLY
            ).use { legacyDb ->
                val hasTable = legacyDb.rawQuery(
                    "SELECT name FROM sqlite_master WHERE type='table' AND name='OpdsSourceEntity'",
                    null
                ).use { it.moveToFirst() }
                if (!hasTable) return@use

                val columns = mutableSetOf<String>()
                legacyDb.rawQuery("PRAGMA table_info(`OpdsSourceEntity`)", null).use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext()) {
                        if (nameIdx >= 0) columns.add(c.getString(nameIdx))
                    }
                }
                if ("name" !in columns || "url" !in columns) return@use

                legacyDb.rawQuery("SELECT * FROM `OpdsSourceEntity`", null).use { cursor ->
                    val nameIdx = cursor.getColumnIndex("name")
                    val urlIdx = cursor.getColumnIndex("url")
                    val userEncIdx = cursor.getColumnIndex("usernameEncrypted")
                    val passEncIdx = cursor.getColumnIndex("passwordEncrypted")
                    val enabledIdx = cursor.getColumnIndex("enabled")
                    val lastSyncIdx = cursor.getColumnIndex("lastSync")
                    val statusIdx = cursor.getColumnIndex("status")

                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameIdx) ?: continue
                        val url = cursor.getString(urlIdx) ?: continue
                        val status = if (statusIdx >= 0 && !cursor.isNull(statusIdx)) {
                            runCatching { OpdsSourceStatus.valueOf(cursor.getString(statusIdx)) }
                                .getOrDefault(OpdsSourceStatus.UNKNOWN)
                        } else OpdsSourceStatus.UNKNOWN

                        legacySources.add(
                            OpdsSourceEntity(
                                id = 0,
                                name = name,
                                url = url,
                                usernameEncrypted = if (userEncIdx >= 0 && !cursor.isNull(userEncIdx)) cursor.getString(userEncIdx) else null,
                                passwordEncrypted = if (passEncIdx >= 0 && !cursor.isNull(passEncIdx)) cursor.getString(passEncIdx) else null,
                                enabled = if (enabledIdx >= 0 && !cursor.isNull(enabledIdx)) cursor.getInt(enabledIdx) != 0 else true,
                                lastSync = if (lastSyncIdx >= 0 && !cursor.isNull(lastSyncIdx)) cursor.getLong(lastSyncIdx) else 0L,
                                status = status
                            )
                        )
                    }
                }
            }

            if (legacySources.isNotEmpty()) {
                val existingUrls = opdsSourceDao.getAllOpdsSources().map { it.url }.toSet()
                legacySources
                    .filter { it.url !in existingUrls }
                    .forEach { opdsSourceDao.insertOpdsSource(it) }
            }

            application.deleteDatabase("book_database")
        } catch (e: Exception) {
            Log.e("OpdsSourcesModel", "Failed to migrate legacy book_database", e)
        }
    }

    private fun loadOpdsSources() {
        viewModelScope.launch {
            val sources = opdsSourceDao.getAllOpdsSources()
            _state.value = _state.value.copy(sources = sources)
        }
    }

    /**
     * Check for existing OPDS sources in backup files when Codex folder is configured.
     * Should be called when user configures a new Codex directory.
     */
    fun detectExistingOpdsBackups() {
        viewModelScope.launch {
            try {
                val backupsDir = codexDirectoryManager.getBackupsDir()
                if (backupsDir == null) {
                    // No backups directory available
                    return@launch
                }

                // Look for backup files
                val backupFiles = backupsDir.listFiles()
                    .filter { file ->
                        file.isFile && file.name?.endsWith(".json") == true &&
                        file.name?.contains("codex-backup") == true
                    }
                    .sortedByDescending { it.lastModified() } // Most recent first

                // Check each backup file for OPDS sources
                for (backupFile in backupFiles) {
                    try {
                        val backupJson = application.contentResolver.openInputStream(backupFile.uri)?.use { input ->
                            input.bufferedReader().use { it.readText() }
                        } ?: continue

                        val backup = json.decodeFromString<CodexBackup>(backupJson)

                        // Check if this backup has OPDS sources that aren't already imported
                        val existingUrls = _state.value.sources.map { it.url }.toSet()
                        val newSources = backup.opdsSources.filter { source ->
                            source.url !in existingUrls
                        }

                        if (newSources.isNotEmpty()) {
                            // Found sources to import
                            _state.value = _state.value.copy(
                                showBackupImportPrompt = true,
                                backupSourcesToImport = newSources
                            )
                            break // Only show prompt for most recent backup with sources
                        }
                    } catch (e: Exception) {
                        // Skip malformed backup files
                        continue
                    }
                }
            } catch (e: Exception) {
                // Ignore errors in backup detection
            }
        }
    }

    /**
     * Import OPDS sources from backup.
     */
    fun importOpdsSourcesFromBackup() {
        val sourcesToImport = _state.value.backupSourcesToImport
        if (sourcesToImport.isEmpty()) return

        viewModelScope.launch {
            // Import each source
            sourcesToImport.forEach { sourceData ->
                val entity = OpdsSourceEntity(
                    name = sourceData.name,
                    url = sourceData.url,
                    usernameEncrypted = null, // Credentials not stored in backup
                    passwordEncrypted = null,
                    enabled = sourceData.enabled
                )
                opdsSourceDao.insertOpdsSource(entity)
            }

            // Clear prompt
            _state.value = _state.value.copy(
                showBackupImportPrompt = false,
                backupSourcesToImport = emptyList()
            )

            // Reload sources
            loadOpdsSources()
        }
    }

    /**
     * Dismiss backup import prompt without importing.
     */
    fun dismissBackupImportPrompt() {
        _state.value = _state.value.copy(
            showBackupImportPrompt = false,
            backupSourcesToImport = emptyList()
        )
    }

    fun addOpdsSource(name: String, url: String, username: String?, password: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val context = application
            val entity = OpdsSourceEntity(
                name = name,
                url = url,
                usernameEncrypted = CredentialEncryptor.encryptCredential(context, username),
                passwordEncrypted = CredentialEncryptor.encryptCredential(context, password),
                status = OpdsSourceStatus.CONNECTING
            )
            val id = opdsSourceDao.insertOpdsSource(entity)
            val insertedEntity = entity.copy(id = id.toInt())
            loadOpdsSources()

            testConnectionForSource(insertedEntity)
        }
    }

    fun updateOpdsSource(entity: OpdsSourceEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = opdsSourceDao.getOpdsSourceById(entity.id)
            if (existing != null) {
                if (existing.usernameEncrypted != entity.usernameEncrypted) {
                    CredentialEncryptor.deleteCredential(application, existing.usernameEncrypted)
                }
                if (existing.passwordEncrypted != entity.passwordEncrypted) {
                    CredentialEncryptor.deleteCredential(application, existing.passwordEncrypted)
                }
            }

            val updatedEntity = entity.copy(
                status = OpdsSourceStatus.CONNECTING
            )
            opdsSourceDao.updateOpdsSource(updatedEntity)
            loadOpdsSources()

            testConnectionForSource(updatedEntity)
        }
    }

    fun deleteOpdsSource(id: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val existing = opdsSourceDao.getOpdsSourceById(id)
            if (existing != null) {
                CredentialEncryptor.deleteCredential(application, existing.usernameEncrypted)
                CredentialEncryptor.deleteCredential(application, existing.passwordEncrypted)
            }
            opdsSourceDao.deleteOpdsSourceById(id)
            loadOpdsSources()
        }
    }

    suspend fun isCodexDirectoryConfigured(): Boolean {
        return codexDirectoryManager.isConfigured()
    }

    suspend fun testConnection(url: String, username: String?, password: String?): String {
        // Try different URL variations to find a working one
        val urlVariations = generateUrlVariations(url)

        for (testUrl in urlVariations) {
            try {
                opdsRepository.fetchFeed(testUrl, username, password)
                return testUrl // Return working URL
            } catch (e: Exception) {
                // Try next variation
                continue
            }
        }

        // If none worked, throw with original URL
        opdsRepository.fetchFeed(url, username, password)
        return url
    }

    private fun generateUrlVariations(originalUrl: String): List<String> {
        val variations = mutableListOf<String>()

        // Clean URL
        var cleanUrl = originalUrl.trim()

        // Remove trailing slashes
        cleanUrl = cleanUrl.trimEnd('/')

        // Check if it has a protocol
        val hasProtocol = cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")

        if (hasProtocol) {
            // Respect user's explicit scheme; try /opds first, then original
            if (!cleanUrl.endsWith("/opds")) {
                variations.add("$cleanUrl/opds")
            }
            variations.add(cleanUrl)
        } else {
            // Never silently downgrade schemeless URLs to cleartext http:// (prevents leaking credentials)
            variations.add("https://$cleanUrl/opds")
            variations.add("https://$cleanUrl")
        }

        return variations.distinct() // Remove duplicates in case original already had /opds
    }

    private fun testConnectionForSource(source: OpdsSourceEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val username = CredentialEncryptor.decryptCredential(application, source.usernameEncrypted)
                val password = CredentialEncryptor.decryptCredential(application, source.passwordEncrypted)
                opdsRepository.fetchFeed(source.url, username, password)
                val updatedSource = source.copy(status = OpdsSourceStatus.CONNECTED)
                opdsSourceDao.updateOpdsSource(updatedSource)
                loadOpdsSources()
            } catch (e: Exception) {
                val status = if (e.message?.contains("401") == true || e.message?.contains("auth") == true) {
                    OpdsSourceStatus.AUTH_FAILED
                } else {
                    OpdsSourceStatus.CONNECTION_FAILED
                }
                val updatedSource = source.copy(status = status)
                opdsSourceDao.updateOpdsSource(updatedSource)
                loadOpdsSources()
            }
        }
    }

    fun refreshAllBooksFromSource(sourceId: Int, sourceUrl: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val source = opdsSourceDao.getOpdsSourceById(sourceId)
                val username = CredentialEncryptor.decryptCredential(application, source?.usernameEncrypted)
                val password = CredentialEncryptor.decryptCredential(application, source?.passwordEncrypted)
                val effectiveUrl = source?.url ?: sourceUrl

                // Fetch feed ONCE with decrypted credentials rather than unauthenticated per-book
                val feed = opdsRepository.fetchFeed(effectiveUrl, username, password)

                val count = refreshAllBooksFromOpdsSource.execute(sourceId) { uuid, isbn ->
                    feed.entries.firstOrNull { entry ->
                        val matchesUuid = !uuid.isNullOrBlank() && (
                            entry.id.equals(uuid, ignoreCase = true) ||
                                entry.identifiers.any { id ->
                                    id.equals(uuid, ignoreCase = true) ||
                                        id.removePrefix("urn:uuid:").equals(uuid, ignoreCase = true)
                                }
                            )
                        val matchesIsbn = !isbn.isNullOrBlank() &&
                            entry.identifiers.any { id ->
                                id.equals(isbn, ignoreCase = true) ||
                                    id.removePrefix("urn:isbn:").equals(isbn, ignoreCase = true)
                            }
                        matchesUuid || matchesIsbn
                    }
                }
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        application,
                        "Refreshed metadata for $count books from OPDS source",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    android.widget.Toast.makeText(
                        application,
                        "Failed to refresh metadata: ${e.message ?: "Unknown error"}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }
}
