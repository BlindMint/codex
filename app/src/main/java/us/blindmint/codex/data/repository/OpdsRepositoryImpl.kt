/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.data.repository

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import org.simpleframework.xml.core.Persister
import us.blindmint.codex.data.remote.dto.OpdsFeedDto
import us.blindmint.codex.data.remote.dto.opds2.Opds2FeedDto
import us.blindmint.codex.data.remote.dto.opds2.Opds2PublicationDto
import us.blindmint.codex.domain.opds.OpdsEntry
import us.blindmint.codex.domain.opds.OpdsFeed
import us.blindmint.codex.domain.opds.OpdsLink
import us.blindmint.codex.domain.opds.OpdsUrlUtils
import us.blindmint.codex.domain.repository.OpdsRepository
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OpdsRepository"

@Singleton
class OpdsRepositoryImpl @Inject constructor() : OpdsRepository {

    private data class OpdsAuthTag(
        val allowedOriginUrl: String,
        val credentialsHeader: String
    )

    // Single shared OkHttpClient reusing connection pool & TLS sessions.
    // Auth is attached in a network interceptor ONLY when the actual wire hop matches
    // the configured OPDS source origin (no third-party leak, no HTTPS -> HTTP downgrade).
    // Never enables HttpLoggingInterceptor.Level.BODY in production builds.
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder()
                .header("Accept-Charset", "utf-8")
                .header(
                    "Accept",
                    "application/atom+xml, application/opds+json, application/xml, text/xml, */*"
                )
                .build()
            chain.proceed(request)
        }
        .addNetworkInterceptor { chain ->
            val original = chain.request()
            val authTag = original.tag(OpdsAuthTag::class.java)
            val wireUrl = original.url.toString()
            val request = if (authTag != null &&
                OpdsUrlUtils.shouldSendCredentials(wireUrl, authTag.allowedOriginUrl)
            ) {
                original.newBuilder()
                    .header("Authorization", authTag.credentialsHeader)
                    .build()
            } else {
                original.newBuilder()
                    .removeHeader("Authorization")
                    .build()
            }
            chain.proceed(request)
        }
        .build()

    // JSON parser configured to be lenient for various OPDS v2 implementations
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    // SimpleXML serializer for OPDS v1 XML/Atom feeds (parses fetched body in-place without re-fetching)
    private val xmlPersister = Persister()

    private fun buildRequest(
        url: String,
        username: String?,
        password: String?,
        authOriginUrl: String = url
    ): Request {
        val builder = Request.Builder().url(encodeUrl(url))
        if (!username.isNullOrBlank() && !password.isNullOrBlank()) {
            builder.tag(
                OpdsAuthTag::class.java,
                OpdsAuthTag(
                    allowedOriginUrl = authOriginUrl,
                    credentialsHeader = Credentials.basic(username, password)
                )
            )
        }
        return builder.build()
    }

    /**
     * Fetches an OPDS feed in a single network request, automatically detecting v1 (XML) or v2 (JSON).
     */
    override suspend fun fetchFeed(url: String, username: String?, password: String?): OpdsFeed {
        return withContext(Dispatchers.IO) {
            val request = buildRequest(url, username, password, authOriginUrl = url)

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw Exception("Failed to fetch feed: HTTP ${response.code} ${response.message}")
                }

                val contentType = response.header("Content-Type") ?: ""
                val finalUrl = response.request.url.toString()
                val body = response.body?.string() ?: throw Exception("Empty response body")

                when {
                    isOpdsV2ContentType(contentType) || isOpdsV2Content(body) -> {
                        parseOpdsV2(body, sourceUrl = finalUrl)
                    }
                    else -> {
                        parseOpdsV1(body, sourceUrl = finalUrl)
                    }
                }
            }
        }
    }

    private fun isOpdsV2ContentType(contentType: String): Boolean {
        return contentType.contains("application/opds+json", ignoreCase = true) ||
            contentType.contains("application/json", ignoreCase = true)
    }

    private fun isOpdsV2Content(content: String): Boolean {
        val trimmed = content.trim()
        return trimmed.startsWith("{") || trimmed.startsWith("[")
    }

    private fun parseOpdsV1(xmlContent: String, sourceUrl: String): OpdsFeed {
        val dto = xmlPersister.read(OpdsFeedDto::class.java, xmlContent, false)
        return mapV1ToDomain(dto, sourceUrl)
    }

    private fun parseOpdsV2(jsonContent: String, sourceUrl: String): OpdsFeed {
        val feedDto = json.decodeFromString<Opds2FeedDto>(jsonContent)
        return mapV2ToDomain(feedDto, sourceUrl)
    }

    override suspend fun loadMore(url: String, username: String?, password: String?): OpdsFeed {
        return fetchFeed(url, username, password)
    }

    override suspend fun search(
        feed: OpdsFeed,
        query: String,
        username: String?,
        password: String?
    ): OpdsFeed {
        val baseUrl = feed.sourceUrl
            ?: feed.links.firstOrNull { it.rel == "self" }?.href
            ?: feed.links.firstOrNull()?.href
            ?: throw Exception("No search base URL available")

        val openSearchLink = feed.links.firstOrNull { link ->
            link.rel == "search" || link.rel == "opensearchdescription"
        }

        val searchUrl = if (openSearchLink != null) {
            OpdsUrlUtils.buildSearchUrl(baseUrl, openSearchLink.href, query)
        } else {
            OpdsUrlUtils.buildSearchUrl(baseUrl, baseUrl, query)
        }

        // Only send credentials if the resolved search URL stays on the feed's origin
        val allowAuth = OpdsUrlUtils.shouldSendCredentials(searchUrl, baseUrl)
        return fetchFeed(
            url = searchUrl,
            username = if (allowAuth) username else null,
            password = if (allowAuth) password else null
        )
    }

    override suspend fun downloadBookToFile(
        url: String,
        destinationFile: File,
        username: String?,
        password: String?,
        onProgress: ((Float) -> Unit)?,
        authOriginUrl: String
    ): String? {
        return withContext(Dispatchers.IO) {
            try {
                val request = buildRequest(url, username, password, authOriginUrl = authOriginUrl)
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw Exception("Download failed: HTTP ${response.code} ${response.message}")
                    }

                    val body = response.body ?: throw Exception("Empty response body")
                    val contentLength = body.contentLength()
                    val buffer = ByteArray(8192)
                    var bytesRead = 0L

                    destinationFile.parentFile?.mkdirs()
                    body.byteStream().use { input ->
                        FileOutputStream(destinationFile).use { output ->
                            while (true) {
                                ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                bytesRead += read
                                if (contentLength > 0 && onProgress != null) {
                                    onProgress((bytesRead.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f))
                                }
                            }
                            output.flush()
                        }
                    }

                    extractFilenameFromContentDisposition(response.header("content-disposition"))
                }
            } catch (e: Exception) {
                destinationFile.delete()
                throw mapNetworkException(e)
            }
        }
    }

    override suspend fun downloadBook(
        url: String,
        username: String?,
        password: String?,
        onProgress: ((Float) -> Unit)?,
        authOriginUrl: String
    ): Pair<ByteArray, String?> {
        return withContext(Dispatchers.IO) {
            try {
                val request = buildRequest(url, username, password, authOriginUrl = authOriginUrl)
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw Exception("Download failed: HTTP ${response.code} ${response.message}")
                    }

                    val body = response.body ?: throw Exception("Empty response body")
                    val contentLength = body.contentLength()
                    val buffer = okio.Buffer()
                    var bytesRead = 0L
                    val source = body.source()

                    while (true) {
                        ensureActive()
                        val read = source.read(buffer, 8192)
                        if (read == -1L) break
                        bytesRead += read
                        if (contentLength > 0 && onProgress != null) {
                            onProgress((bytesRead.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f))
                        }
                    }

                    val result = buffer.readByteArray()
                    val filename = extractFilenameFromContentDisposition(response.header("content-disposition"))
                    Pair(result, filename)
                }
            } catch (e: Exception) {
                throw mapNetworkException(e)
            }
        }
    }

    private fun mapNetworkException(e: Exception): Exception {
        if (e is kotlinx.coroutines.CancellationException) throw e
        return when (e) {
            is java.net.UnknownHostException -> Exception("Unknown host: ${e.message}", e)
            is java.net.SocketTimeoutException -> Exception("Connection timeout", e)
            is javax.net.ssl.SSLException -> Exception("SSL error: ${e.message}", e)
            is java.io.IOException -> Exception("Network error: ${e.message ?: "I/O error"}", e)
            else -> e
        }
    }

    private fun extractFilenameFromContentDisposition(contentDisposition: String?): String? {
        if (contentDisposition.isNullOrBlank()) return null

        val filenameRegex = Regex("filename[^;=\n]*=((['\"]).*?\\2|[^;\\n]*)")
        val match = filenameRegex.find(contentDisposition)
        return match?.groupValues?.get(1)?.trim()?.removeSurrounding("\"", "\"")?.removeSurrounding("'", "'")
    }

    private fun encodeUrl(url: String): String {
        return try {
            val uri = java.net.URI(url.replace(" ", "%20"))
            java.net.URI(
                uri.scheme,
                uri.userInfo,
                uri.host,
                uri.port,
                uri.path,
                uri.query,
                uri.fragment
            ).toASCIIString()
        } catch (_: Exception) {
            url
        }
    }

    // ============ OPDS v1 (XML/Atom) Mapping ============

    private fun mapV1ToDomain(dto: OpdsFeedDto, sourceUrl: String): OpdsFeed {
        return OpdsFeed(
            title = dto.title,
            entries = dto.entries.map { mapV1EntryToDomain(it) },
            links = dto.links.map { OpdsLink(it.href, it.rel, it.type, it.title) },
            sourceUrl = sourceUrl
        )
    }

    private fun mapV1EntryToDomain(dto: us.blindmint.codex.data.remote.dto.OpdsEntryDto): OpdsEntry {
        val authorString = dto.authors
            .mapNotNull { it.name?.trim() }
            .filter { it.isNotBlank() }
            .joinToString(", ")
            .ifBlank { null }

        val description = dto.summary ?: dto.content

        return OpdsEntry(
            id = dto.id,
            title = dto.title,
            author = authorString,
            summary = description,
            published = dto.published ?: dto.updated,
            language = dto.language,
            publisher = dto.publisher,
            rights = dto.rights,
            identifiers = dto.identifiers,
            categories = dto.categories.map { it.term },
            links = dto.links.map { OpdsLink(it.href, it.rel, it.type, it.title) }
        )
    }

    // ============ OPDS v2 (JSON) Mapping ============

    private fun mapV2ToDomain(dto: Opds2FeedDto, sourceUrl: String): OpdsFeed {
        val entries = mutableListOf<OpdsEntry>()

        entries.addAll(dto.publications.map { mapV2PublicationToDomain(it) })

        entries.addAll(dto.navigation.map { nav ->
            OpdsEntry(
                id = nav.href,
                title = nav.title,
                author = null,
                summary = null,
                published = null,
                language = null,
                publisher = null,
                rights = null,
                identifiers = emptyList(),
                categories = emptyList(),
                links = listOf(OpdsLink(nav.href, nav.rel ?: "subsection", nav.type, nav.title))
            )
        })

        dto.groups.forEach { group ->
            entries.addAll(group.publications.map { mapV2PublicationToDomain(it) })
            entries.addAll(group.navigation.map { nav ->
                OpdsEntry(
                    id = nav.href,
                    title = nav.title,
                    author = null,
                    summary = null,
                    published = null,
                    language = null,
                    publisher = null,
                    rights = null,
                    identifiers = emptyList(),
                    categories = emptyList(),
                    links = listOf(OpdsLink(nav.href, nav.rel ?: "subsection", nav.type, nav.title))
                )
            })
        }

        val links = dto.links.map { link ->
            OpdsLink(link.href, link.rel, link.type, link.title)
        }

        return OpdsFeed(
            title = dto.metadata?.title ?: "",
            entries = entries,
            links = links,
            sourceUrl = sourceUrl
        )
    }

    private fun mapV2PublicationToDomain(dto: Opds2PublicationDto): OpdsEntry {
        val metadata = dto.metadata

        val authorString = metadata.author
            .map { it.name.trim() }
            .filter { it.isNotBlank() }
            .joinToString(", ")
            .ifBlank { null }

        val language = metadata.language.firstOrNull()
        val publisher = metadata.publisher.firstOrNull()?.name
        val categories = metadata.subject.map { it.name }

        val series = metadata.belongsTo?.series?.firstOrNull()
        val seriesName = series?.name
        val seriesIndex = series?.position?.toInt()

        val identifiers = mutableListOf<String>()
        metadata.identifier?.let {
            if (it.startsWith("urn:")) identifiers.add(it)
            else identifiers.add("urn:uuid:$it")
        }

        val links = dto.links.map { link ->
            OpdsLink(
                href = link.href,
                rel = link.rel,
                type = link.type,
                title = link.title
            )
        }

        val imageLinks = dto.images.map { image ->
            OpdsLink(
                href = image.href,
                rel = if (image.width != null && image.width < 200) {
                    "http://opds-spec.org/image/thumbnail"
                } else {
                    "http://opds-spec.org/image"
                },
                type = image.type,
                title = null
            )
        }

        return OpdsEntry(
            id = metadata.identifier ?: dto.links.firstOrNull()?.href ?: "",
            title = metadata.title,
            author = authorString,
            summary = metadata.description,
            published = metadata.published ?: metadata.modified,
            language = language,
            publisher = publisher,
            rights = metadata.rights,
            identifiers = identifiers,
            categories = categories,
            series = seriesName,
            seriesIndex = seriesIndex,
            links = links + imageLinks
        )
    }

    /**
     * Downloads a cover image from the given URL, scoping Basic Auth to [authOriginUrl].
     */
    override suspend fun downloadCover(
        url: String,
        username: String?,
        password: String?,
        authOriginUrl: String
    ): ByteArray? {
        return withContext(Dispatchers.IO) {
            try {
                val request = buildRequest(url, username, password, authOriginUrl = authOriginUrl)
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        return@withContext null
                    }
                    response.body?.bytes()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to download OPDS cover", e)
                null
            }
        }
    }
}
