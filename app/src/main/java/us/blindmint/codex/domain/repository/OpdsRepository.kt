/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.domain.repository

import us.blindmint.codex.domain.opds.OpdsFeed
import java.io.File

interface OpdsRepository {

    suspend fun fetchFeed(url: String, username: String? = null, password: String? = null): OpdsFeed

    suspend fun loadMore(url: String, username: String? = null, password: String? = null): OpdsFeed

    suspend fun search(feed: OpdsFeed, query: String, username: String? = null, password: String? = null): OpdsFeed

    suspend fun downloadBook(
        url: String,
        username: String? = null,
        password: String? = null,
        onProgress: ((Float) -> Unit)? = null,
        authOriginUrl: String = url
    ): Pair<ByteArray, String?>

    /**
     * Streams a book directly to [destinationFile] in fixed chunks to avoid loading large
     * PDF/CBZ files into Java heap RAM. Returns the suggested filename from Content-Disposition.
     */
    suspend fun downloadBookToFile(
        url: String,
        destinationFile: File,
        username: String? = null,
        password: String? = null,
        onProgress: ((Float) -> Unit)? = null,
        authOriginUrl: String = url
    ): String?

    suspend fun downloadCover(
        url: String,
        username: String? = null,
        password: String? = null,
        authOriginUrl: String = url
    ): ByteArray?
}