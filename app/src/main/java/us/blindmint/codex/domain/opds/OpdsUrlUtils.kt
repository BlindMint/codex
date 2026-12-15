/*
 * Codex — free and open-source Material You eBook reader.
 * Copyright (C) 2024-2025 BlindMint
 * SPDX-License-Identifier: GPL-3.0-only
 */

package us.blindmint.codex.domain.opds

import java.net.URI
import java.net.URLEncoder

/**
 * URL resolution and origin-scoped credential utilities for OPDS feeds and resources.
 */
object OpdsUrlUtils {

    /**
     * Resolves [href] against [baseUrl] safely using RFC 3986 URI resolution.
     * Handles absolute URLs, root-relative paths, relative paths, and spaces/unicode in paths.
     */
    fun resolveUrl(baseUrl: String, href: String): String {
        val trimmedHref = href.trim()
        if (trimmedHref.isEmpty()) return baseUrl
        if (trimmedHref.startsWith("http://", ignoreCase = true) ||
            trimmedHref.startsWith("https://", ignoreCase = true)
        ) {
            return trimmedHref
        }
        return try {
            val base = URI(encodeUrlForUri(baseUrl.trim()))
            base.resolve(encodeRelativeHref(trimmedHref)).toString()
        } catch (_: Exception) {
            trimmedHref
        }
    }

    /**
     * Returns true ONLY if [targetUrl] has the exact same origin (scheme, host, effective port)
     * as [allowedOriginUrl]. Prevents leaking Basic Auth credentials to third-party domains or
     * over HTTPS -> HTTP protocol downgrades.
     */
    fun shouldSendCredentials(targetUrl: String, allowedOriginUrl: String): Boolean {
        val target = parseHttpUri(targetUrl) ?: return false
        val origin = parseHttpUri(allowedOriginUrl) ?: return false

        val targetScheme = target.scheme?.lowercase() ?: return false
        val originScheme = origin.scheme?.lowercase() ?: return false
        if (targetScheme != originScheme) return false

        val targetHost = target.host?.lowercase() ?: return false
        val originHost = origin.host?.lowercase() ?: return false
        if (targetHost != originHost) return false

        val targetPort = effectivePort(targetScheme, target.port)
        val originPort = effectivePort(originScheme, origin.port)
        return targetPort == originPort
    }

    /**
     * Builds a search URL from an OpenSearch or OPDS v2 RFC 6570 URI template, resolving
     * relative templates against [baseUrl] and properly URL-encoding [query].
     */
    fun buildSearchUrl(baseUrl: String, templateHref: String, query: String): String {
        val encodedQuery = URLEncoder.encode(query, "UTF-8")
        val expanded = when {
            templateHref.contains("{searchTerms}") ->
                templateHref.replace("{searchTerms}", encodedQuery)
            templateHref.contains("{?query}") ->
                templateHref.replace("{?query}", "?query=$encodedQuery")
            templateHref.contains("{&query}") ->
                templateHref.replace("{&query}", "&query=$encodedQuery")
            templateHref.contains("{query}") ->
                templateHref.replace("{query}", encodedQuery)
            else -> {
                val sep = if (templateHref.contains("?")) "&" else "?"
                "$templateHref${sep}query=$encodedQuery"
            }
        }
        return resolveUrl(baseUrl, expanded)
    }

    private fun parseHttpUri(url: String): URI? {
        return try {
            val uri = URI(encodeUrlForUri(url.trim()))
            val scheme = uri.scheme?.lowercase()
            if ((scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()) {
                uri
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun effectivePort(scheme: String, port: Int): Int {
        if (port > 0) return port
        return if (scheme == "https") 443 else 80
    }

    private fun encodeUrlForUri(url: String): String {
        return url.replace(" ", "%20")
    }

    private fun encodeRelativeHref(href: String): String {
        return href.replace(" ", "%20")
    }
}
