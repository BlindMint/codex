/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.local.room

import androidx.room.TypeConverter
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import us.blindmint.codex.domain.library.book.BookSource

class TypeConverters {

    @TypeConverter
    fun fromStringList(value: String?): List<String> {
        if (value.isNullOrBlank()) return emptyList()
        val trimmed = value.trim()
        if (trimmed.startsWith("[")) {
            val decoded = runCatching { Json.decodeFromString<List<String>>(trimmed) }.getOrNull()
            if (decoded != null) {
                return decoded.map { it.trim() }.filter { it.isNotEmpty() }
            }
        }
        return value.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    @TypeConverter
    fun toStringList(list: List<String>?): String {
        val cleaned = list?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (cleaned.isEmpty()) return ""
        return Json.encodeToString(cleaned)
    }

    @TypeConverter
    fun fromBookSource(value: String?): BookSource {
        return value?.let {
            runCatching { BookSource.valueOf(it) }.getOrDefault(BookSource.LOCAL)
        } ?: BookSource.LOCAL
    }

    @TypeConverter
    fun toBookSource(source: BookSource?): String {
        return source?.name ?: BookSource.LOCAL.name
    }
}