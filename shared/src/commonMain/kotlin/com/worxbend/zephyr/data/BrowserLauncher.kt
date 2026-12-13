package com.worxbend.zephyr.data

import com.worxbend.zephyr.domain.containsControlCharacters

interface BrowserLauncher {
    fun openHttps(url: String): Boolean

    suspend fun openHttpsAsync(url: String): Boolean = openHttps(url)
}

expect fun createBrowserLauncher(): BrowserLauncher

fun isValidHttpsUrl(url: String): Boolean {
    if (url.length !in 1..2_048 || !url.startsWith("https://")) return false
    if (url.containsControlCharacters() || url.any(Char::isWhitespace)) return false
    val authority = url.removePrefix("https://").substringBefore('/')
    if (authority.isBlank() || '@' in authority || ':' in authority) return false
    return HTTPS_AUTHORITY_PATTERN.matches(authority) && '.' in authority
}

private val HTTPS_AUTHORITY_PATTERN = Regex("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?")
