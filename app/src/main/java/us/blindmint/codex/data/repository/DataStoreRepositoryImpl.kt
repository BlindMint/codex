/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.repository

import android.util.Log
import androidx.datastore.preferences.core.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import us.blindmint.codex.data.local.data_store.DataStore
import us.blindmint.codex.domain.repository.DataStoreRepository
import us.blindmint.codex.ui.main.MainState
import javax.inject.Inject
import javax.inject.Singleton

private const val GET_ALL_SETTINGS = "GET SETTINGS, REPO"

/**
 * Data Store repository.
 * Manages all [DataStore] related work.
 */
@Singleton
class DataStoreRepositoryImpl @Inject constructor(
    private val dataStore: DataStore
) : DataStoreRepository {

    /**
     * Puts DataStore constant to [DataStore].
     */
    override suspend fun <T> putDataToDataStore(key: Preferences.Key<T>, value: T) {
        dataStore.putData(key, value)
    }

    /**
     * Gets all settings from DataStore in a single snapshot read and returns [MainState].
     */
    override suspend fun getAllSettings(): MainState = withContext(Dispatchers.IO) {
        val data = dataStore.getAllPreferences()
        Log.i(GET_ALL_SETTINGS, "Loaded ${data.size} settings keys in single snapshot.")
        MainState.initialize(data)
    }

    /**
     * Gets all raw data from DataStore in a single snapshot read.
     */
    override suspend fun getAllRawData(): Map<String, Any> = withContext(Dispatchers.IO) {
        dataStore.getAllPreferences()
    }
}