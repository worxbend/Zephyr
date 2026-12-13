package com.worxbend.zephyr.logging

/** One policy for free-text persistence, logs, and exports; identifiers stay structured/validated.
 * Unquoted paths may contain spaces: prefer redacting the remaining clause over leaking a suffix.
 */
internal class SensitiveTextRedactor(
    sensitivePaths: List<String>,
) {
    private val configuredPaths =
        sensitivePaths
            .filter(String::isNotBlank)
            .distinct()
            .sortedByDescending(String::length)
            .map { path ->
                Regex(Regex.escape(path) + """(?:[/\\]$UNQUOTED_PATH_TAIL)?""", RegexOption.IGNORE_CASE)
            }

    fun redact(text: String): String {
        // A colon can introduce a local path as well as a URL. Scan opaque quoted
        // paths and non-file URLs in source order with a linear single-pass scanner:
        // a URL inside a quoted filename is private, while quotes inside an actual URL
        // must not turn it into a path.
        val tokenRedacted = redactQuotedPathsAndUrls(text)
        val fallbackUrlRedacted = URL_CREDENTIALS_FALLBACK.replace(tokenRedacted, "$1<redacted-credentials>@")
        val headerRedacted = AUTH_HEADER.replace(fallbackUrlRedacted, "$1$2<redacted-credentials>")
        return configuredPaths.fold(headerRedacted) { redacted, path -> path.replace(redacted, "<redacted-path>") }
    }

    private fun redactQuotedPathsAndUrls(text: String): String =
        buildString(text.length) {
            var pendingStart = 0
            var cursor = 0
            var nextUrl = NON_FILE_URL.find(text, 0)
            var currentLineEnd = -1
            var unclosedDoubleQuoteLineEnd = -1
            var unclosedSingleQuoteLineEnd = -1

            while (cursor < text.length) {
                val urlStart = nextUrl?.range?.first ?: text.length
                var scan = cursor
                var matchedQuotedPath = false
                while (scan < urlStart) {
                    val ch = text[scan]
                    if (ch == '"' && scan >= unclosedDoubleQuoteLineEnd && startsWithAbsolutePathRoot(text, scan + 1)) {
                        if (scan >= currentLineEnd) {
                            currentLineEnd = findLineEnd(text, scan)
                        }
                        val endQuote = findDoubleQuotedPathEnd(text, scan, currentLineEnd)
                        if (endQuote >= 0) {
                            append(redactPlatformPaths(text.substring(pendingStart, scan)))
                            append("\"<redacted-path>\"")
                            cursor = endQuote + 1
                            pendingStart = cursor
                            matchedQuotedPath = true
                            break
                        } else {
                            unclosedDoubleQuoteLineEnd = currentLineEnd
                        }
                    } else if (ch == '\'' && scan >= unclosedSingleQuoteLineEnd && startsWithAbsolutePathRoot(text, scan + 1)) {
                        if (scan >= currentLineEnd) {
                            currentLineEnd = findLineEnd(text, scan)
                        }
                        val endQuote = findSingleQuotedPathEnd(text, scan, currentLineEnd)
                        if (endQuote >= 0) {
                            append(redactPlatformPaths(text.substring(pendingStart, scan)))
                            append("'<redacted-path>'")
                            cursor = endQuote + 1
                            pendingStart = cursor
                            matchedQuotedPath = true
                            break
                        } else {
                            unclosedSingleQuoteLineEnd = currentLineEnd
                        }
                    }
                    scan += 1
                }
                if (matchedQuotedPath) {
                    if (nextUrl != null && nextUrl.range.first < cursor) {
                        nextUrl = NON_FILE_URL.find(text, cursor)
                    }
                    continue
                }
                val url = nextUrl ?: break
                append(redactPlatformPaths(text.substring(pendingStart, url.range.first)))
                append(redactUrlCredentials(url.value))
                cursor = url.range.last + 1
                pendingStart = cursor
                nextUrl = NON_FILE_URL.find(text, cursor)
            }
            append(redactPlatformPaths(text.substring(pendingStart)))
        }

    private fun redactPlatformPaths(text: String): String =
        text
            .replace(FILE_URI, "<redacted-path>")
            .replace(WINDOWS_ABSOLUTE_PATH, "<redacted-path>")
            .replace(UNC_ABSOLUTE_PATH, "<redacted-path>")
            .replace(UNIX_ABSOLUTE_PATH, "<redacted-path>")
}

private fun startsWithAbsolutePathRoot(
    text: String,
    index: Int,
): Boolean {
    if (index >= text.length) return false
    val first = text[index]
    if (first == '/') return true
    if (first == '\\') return index + 1 < text.length && text[index + 1] == '\\'
    return ((first in 'A'..'Z') || (first in 'a'..'z')) &&
        index + 2 < text.length &&
        text[index + 1] == ':' &&
        (text[index + 2] == '/' || text[index + 2] == '\\')
}

private fun findLineEnd(
    text: String,
    start: Int,
): Int {
    for (index in start until text.length) {
        val ch = text[index]
        if (ch == '\r' || ch == '\n') return index
    }
    return text.length
}

private fun findDoubleQuotedPathEnd(
    text: String,
    openQuote: Int,
    lineEnd: Int,
): Int = findCharUntil(text, '"', openQuote + 1, lineEnd)

private fun findSingleQuotedPathEnd(
    text: String,
    openQuote: Int,
    lineEnd: Int,
): Int {
    var index = openQuote + 1
    while (index < lineEnd) {
        val quote = findCharUntil(text, '\'', index, lineEnd)
        if (quote < 0) return -1
        val after = quote + 1
        val nextChar = if (after < lineEnd) text[after] else null
        if (nextChar != null && isSingleQuoteApostropheContinuation(nextChar)) {
            index = after
            continue
        }
        val nextQuote = findNextQuoteInClause(text, after, lineEnd)
        if (nextQuote >= 0 && !startsWithAbsolutePathRoot(text, nextQuote + 1)) {
            index = nextQuote
            continue
        }
        return quote
    }
    return -1
}

private fun findCharUntil(
    text: String,
    target: Char,
    start: Int,
    endExclusive: Int,
): Int {
    for (index in start until endExclusive) {
        if (text[index] == target) return index
    }
    return -1
}

private fun isSingleQuoteApostropheContinuation(ch: Char): Boolean =
    ch.isLetterOrDigit() || ch == '/' || ch == '\\' || ch == '_' || ch == '-'

private fun findNextQuoteInClause(
    text: String,
    start: Int,
    lineEnd: Int,
): Int {
    for (index in start until lineEnd) {
        when (text[index]) {
            '\'' -> return index
            ';', '|' -> return -1
        }
    }
    return -1
}

private fun redactUrlCredentials(url: String): String {
    var scanCursor = 0
    var copiedUntil = 0
    var result: StringBuilder? = null
    val firstQueryIndex = url.indexOf('?')
    while (scanCursor < url.length) {
        val schemeEnd = url.indexOf("://", scanCursor)
        if (schemeEnd < 0) break
        val authorityStart = schemeEnd + 3
        if (!hasValidNonFileSchemeBefore(url, schemeEnd)) {
            scanCursor = authorityStart
            continue
        }
        val inQuery = scanCursor > 0 && firstQueryIndex in 0 until schemeEnd
        var authorityEnd = url.length
        for (index in authorityStart until url.length) {
            val ch = url[index]
            if (ch == '/' || ch == '?' || ch == '#' || (inQuery && ch == '&')) {
                authorityEnd = index
                break
            }
        }
        var atIndex = -1
        for (index in (authorityEnd - 1) downTo (authorityStart + 1)) {
            if (url[index] == '@') {
                atIndex = index
                break
            }
        }
        if (atIndex > authorityStart) {
            val builder = result ?: StringBuilder(url.length).also { result = it }
            builder.append(url, copiedUntil, authorityStart)
            builder.append("<redacted-credentials>")
            copiedUntil = atIndex
            scanCursor = atIndex + 1
        } else {
            scanCursor = authorityStart
        }
    }
    val builder = result ?: return url
    builder.append(url, copiedUntil, url.length)
    return builder.toString()
}

private fun hasValidNonFileSchemeBefore(
    url: String,
    schemeEnd: Int,
): Boolean {
    var start = schemeEnd
    while (start > 0 && isSchemeContinuationChar(url[start - 1])) {
        start -= 1
    }
    if (start == schemeEnd || !url[start].isAsciiLetter()) return false
    if (start > 0) {
        val before = url[start - 1]
        if (before != '/' && (before.isLetterOrDigit() || before == '_' || before == '.' || before == '\\' || before == '-')) {
            return false
        }
    }
    val length = schemeEnd - start
    return !(length == 4 && url.regionMatches(start, "file", 0, 4, ignoreCase = true))
}

private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

private fun isSchemeContinuationChar(ch: Char): Boolean = ch.isAsciiLetter() || ch in '0'..'9' || ch == '+' || ch == '.' || ch == '-'

// Apostrophes are valid filename characters, not unquoted-path terminators. Quoted
// paths above use their matching delimiter (and allow embedded O'Reilly-style names).
private const val UNQUOTED_PATH_TAIL = """[^\r\n\t"<>;,|)\]}“”]*"""
private val WINDOWS_ABSOLUTE_PATH = Regex("""(?i)(?<![A-Za-z0-9])[A-Z]:[\\/]$UNQUOTED_PATH_TAIL""")
private val UNC_ABSOLUTE_PATH = Regex("""(?<!\\)\\\\$UNQUOTED_PATH_TAIL""")
private val NON_FILE_URL =
    Regex("""(?i)(?<![\p{L}\p{N}_./\\-])(?!file:)[A-Z][A-Z0-9+.-]*://(?:<redacted-credentials>@|[^\s"<>;,|)\]}“”]++)+""")
private val URL_CREDENTIALS_FALLBACK =
    Regex("""(?i)((?<![\p{L}\p{N}_.\\-])(?!file:)[A-Z][A-Z0-9+.-]*://)[^\s/?#&]+@""")
private val AUTH_HEADER =
    Regex("""(?i)(?<![A-Za-z0-9_-])((?:Proxy-)?Authorization)([ \t]*[:=][ \t]*)[^\r\n\t ][^\r\n]*""")
private val UNIX_ABSOLUTE_PATH = Regex("""(?<![A-Za-z0-9/\\])/$UNQUOTED_PATH_TAIL""")
private val FILE_URI = Regex("""(?i)file:/+$UNQUOTED_PATH_TAIL""")
