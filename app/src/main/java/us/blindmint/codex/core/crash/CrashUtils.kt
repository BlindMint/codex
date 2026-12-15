/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.core.crash

import android.content.Context
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

object CrashUtils {

    internal const val MAX_CRASH_LOGS = 10

    fun saveCrashLog(context: Context, crashLog: String): Boolean {
        val crashDir = File(context.filesDir, "crash")
        if (!crashDir.exists()) crashDir.mkdirs()

        val currentTime = LocalDateTime.now()
        val formatter = DateTimeFormatter.ofPattern("yyyy.MM.dd_HH.mm.ss.SSS")
        val formattedDateTime = currentTime.format(formatter)

        val fileName = "crashLog_$formattedDateTime.txt"
        val crashFile = File(crashDir, fileName)
        val tempFile = File(crashDir, "$fileName.tmp")

        try {
            BufferedWriter(FileWriter(tempFile)).use { writer ->
                writer.write(crashLog)
            }

            if (!tempFile.renameTo(crashFile)) {
                throw IllegalStateException("Failed to rename .tmp file.")
            }

            pruneOldCrashLogs(crashDir)
        } catch (e: Exception) {
            e.printStackTrace()
            tempFile.delete()
            return false
        }

        return true
    }

    internal fun pruneOldCrashLogs(crashDir: File, maxLogs: Int = MAX_CRASH_LOGS) {
        val logFiles = crashDir.listFiles { file ->
            file.isFile && file.name.endsWith(".txt")
        } ?: return

        if (logFiles.size <= maxLogs) return

        logFiles
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            .drop(maxLogs)
            .forEach { oldFile -> oldFile.delete() }
    }

    fun getCrashLog(context: Context): String? {
        val crashDir = File(context.filesDir, "crash")
        if (!crashDir.exists()) return null

        val crashLogs = crashDir.listFiles { file ->
            file.isFile && file.name.endsWith(".txt")
        } ?: return null
        val crashLog = crashLogs.maxWithOrNull(
            compareBy<File> { it.lastModified() }.thenBy { it.name }
        ) ?: return null
        return crashLog.bufferedReader().use { reader ->
            reader.readText()
        }
    }
}