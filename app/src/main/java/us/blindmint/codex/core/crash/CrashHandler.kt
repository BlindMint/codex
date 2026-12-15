/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.core.crash

import android.content.Context
import android.content.Intent
import android.os.Process
import android.util.Log
import us.blindmint.codex.ui.crash.CrashActivity
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

private const val CRASH_TAG = "CRASH, APP"

class CrashHandler(
    private val context: Context,
    private val defaultHandler: Thread.UncaughtExceptionHandler? = Thread.getDefaultUncaughtExceptionHandler()
) : Thread.UncaughtExceptionHandler {

    private val handlingCrash = AtomicBoolean(false)

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        if (!handlingCrash.compareAndSet(false, true)) {
            delegateOrTerminate(thread, throwable)
            return
        }

        var launchedCrashActivity = false
        try {
            val crashLog = throwable.stackTraceToString()
            Log.e(CRASH_TAG, crashLog)

            if (CrashUtils.saveCrashLog(context, crashLog)) {
                val intent = Intent(context, CrashActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                context.startActivity(intent)
                launchedCrashActivity = true
            }
        } catch (e: Throwable) {
            Log.e(CRASH_TAG, "Failed while handling crash", e)
        } finally {
            if (launchedCrashActivity) {
                Process.killProcess(Process.myPid())
                exitProcess(1)
            } else {
                delegateOrTerminate(thread, throwable)
            }
        }
    }

    private fun delegateOrTerminate(thread: Thread, throwable: Throwable) {
        if (defaultHandler != null && defaultHandler !== this) {
            defaultHandler.uncaughtException(thread, throwable)
        } else {
            Process.killProcess(Process.myPid())
            exitProcess(1)
        }
    }
}