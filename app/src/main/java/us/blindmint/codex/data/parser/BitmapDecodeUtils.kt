/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.parser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.InputStream
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile

internal object BitmapDecodeUtils {

    const val MAX_COVER_WIDTH = 800
    const val MAX_COVER_HEIGHT = 1200
    const val MAX_INLINE_IMAGE_WIDTH = 1600
    const val MAX_INLINE_IMAGE_HEIGHT = 2400

    fun calculateInSampleSize(
        width: Int,
        height: Int,
        maxWidth: Int,
        maxHeight: Int
    ): Int {
        if (width <= 0 || height <= 0 || maxWidth <= 0 || maxHeight <= 0) return 1
        var inSampleSize = 1
        while (width / inSampleSize > maxWidth || height / inSampleSize > maxHeight) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    fun decodeSampledByteArray(
        bytes: ByteArray,
        maxWidth: Int = MAX_COVER_WIDTH,
        maxHeight: Int = MAX_COVER_HEIGHT,
        preferredConfig: Bitmap.Config = Bitmap.Config.ARGB_8888
    ): Bitmap? {
        if (bytes.isEmpty()) return null
        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOptions)
        val sampleSize = calculateInSampleSize(
            width = boundsOptions.outWidth,
            height = boundsOptions.outHeight,
            maxWidth = maxWidth,
            maxHeight = maxHeight
        )
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = preferredConfig
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
    }

    fun decodeSampledStream(
        openStream: () -> InputStream?,
        maxWidth: Int = MAX_COVER_WIDTH,
        maxHeight: Int = MAX_COVER_HEIGHT,
        preferredConfig: Bitmap.Config = Bitmap.Config.ARGB_8888
    ): Bitmap? {
        val boundsOptions = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        openStream()?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOptions)
        } ?: return null

        val sampleSize = calculateInSampleSize(
            width = boundsOptions.outWidth,
            height = boundsOptions.outHeight,
            maxWidth = maxWidth,
            maxHeight = maxHeight
        )
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = preferredConfig
        }
        return openStream()?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        }
    }

    fun safeUrlDecode(value: String): String {
        return try {
            URLDecoder.decode(
                value.replace("+", "%2B"),
                StandardCharsets.UTF_8.name()
            )
        } catch (_: IllegalArgumentException) {
            value
        }
    }

    fun resolveZipPath(baseEntryPath: String, relativeHref: String): String {
        val cleanHref = safeUrlDecode(relativeHref.substringBefore('#').substringBefore('?')).trim()
        val baseDir = baseEntryPath.substringBeforeLast('/', "")
        val combined = if (cleanHref.startsWith("/")) {
            cleanHref.trimStart('/')
        } else {
            listOf(baseDir, cleanHref).filter { it.isNotBlank() }.joinToString("/")
        }
        return combined
            .replace('\\', '/')
            .split('/')
            .fold(mutableListOf<String>()) { parts, part ->
                when (part) {
                    "", "." -> Unit
                    ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                    else -> parts.add(part)
                }
                parts
            }
            .joinToString("/")
    }

    fun openZipFile(file: File): ZipFile {
        val utf8Zip = try {
            ZipFile(file, StandardCharsets.UTF_8)
        } catch (_: IllegalArgumentException) {
            return ZipFile(file, StandardCharsets.ISO_8859_1)
        }
        return try {
            val entries = utf8Zip.entries()
            while (entries.hasMoreElements()) {
                entries.nextElement()
            }
            utf8Zip
        } catch (_: IllegalArgumentException) {
            runCatching { utf8Zip.close() }
            ZipFile(file, StandardCharsets.ISO_8859_1)
        }
    }
}
