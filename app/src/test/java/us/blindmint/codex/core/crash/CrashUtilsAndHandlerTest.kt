/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.core.crash

import android.content.ContextWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class CrashUtilsAndHandlerTest {

    @Test
    fun pruneOldCrashLogs_retainsOnlyLatestConfiguredCount() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.cacheDir, "crash_prune_test_${System.nanoTime()}").apply {
            mkdirs()
            deleteOnExit()
        }

        for (i in 1..15) {
            val file = File(dir, "crashLog_%02d.txt".format(i))
            file.writeText("crash $i")
            file.setLastModified(1_000_000L + i * 1_000L)
        }

        CrashUtils.pruneOldCrashLogs(dir, maxLogs = 10)

        val remaining = dir.listFiles()?.map { it.name }?.sorted().orEmpty()
        assertEquals(10, remaining.size)
        assertTrue(remaining.contains("crashLog_15.txt"))
        assertTrue(remaining.contains("crashLog_06.txt"))
        assertTrue(!remaining.contains("crashLog_05.txt"))

        dir.deleteRecursively()
    }

    @Test
    fun crashHandler_delegatesToDefaultHandlerOnStartActivityFailureAndPreventsReentrantLoop() {
        val baseContext = RuntimeEnvironment.getApplication()
        val failingContext = object : ContextWrapper(baseContext) {
            override fun startActivity(intent: android.content.Intent?) {
                throw IllegalStateException("Background activity launch blocked")
            }
        }

        val defaultHandlerCalls = AtomicInteger(0)
        val defaultHandler = Thread.UncaughtExceptionHandler { _, _ ->
            defaultHandlerCalls.incrementAndGet()
        }

        val handler = CrashHandler(failingContext, defaultHandler)
        handler.uncaughtException(Thread.currentThread(), RuntimeException("boom 1"))
        handler.uncaughtException(Thread.currentThread(), RuntimeException("boom 2"))

        // First call fails startActivity -> delegates to defaultHandler;
        // Second (re-entrant) call immediately delegates without looping.
        assertEquals(2, defaultHandlerCalls.get())
    }
}
