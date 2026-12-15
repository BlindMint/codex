/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex

import android.app.Application
import android.util.Log
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import dagger.hilt.android.HiltAndroidApp
import us.blindmint.codex.core.crash.CrashHandler
import us.blindmint.codex.data.security.CredentialEncryptor

@HiltAndroidApp
class Application : Application() {
    override fun onCreate() {
        super.onCreate()
        // Install CrashHandler first so startup failures are captured cleanly
        Thread.setDefaultUncaughtExceptionHandler(CrashHandler(this))
        PDFBoxResourceLoader.init(this)
        // Best-effort Keystore warmup; never brick app startup if Keystore is unavailable/corrupted
        runCatching {
            CredentialEncryptor.initialize(this)
        }.onFailure { e ->
            Log.e("Application", "Deferred CredentialEncryptor initialization failed", e)
        }
    }
}