package com.worxbend.zephyr.logging

/** One policy for free-text persistence, logs, and exports; identifiers stay structured/validated.
 * Unquoted paths may contain spaces: prefer redacting the remaining clause over leaking a suffix.
 */
internal class SensitiveTextRedactor(
    sensitivePaths: List<String>,
) {
    private val configuredPaths =
        sensitivePaths
            .mapNotNull(::normalizeSensitivePath)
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
        val fallbackUrlRedacted = redactFallbackUrlCredentials(tokenRedacted)
        val headerRedacted = redactAuthorizationHeaders(fallbackUrlRedacted)
        return configuredPaths.fold(headerRedacted) { redacted, path -> path.replace(redacted, "<redacted-path>") }
    }

    private fun redactQuotedPathsAndUrls(text: String): String =
        buildString(text.length) {
            var pendingStart = 0
            var cursor = 0
            var nextUrl = findNextNonFileUrl(text, 0)
            var currentLineEnd = -1
            var unclosedDoubleQuoteLineEnd = -1
            var unclosedSingleQuoteLineEnd = -1

            while (cursor < text.length) {
                val urlStart = nextUrl?.first ?: text.length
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
                    if (nextUrl != null && nextUrl.first < cursor) {
                        nextUrl = findNextNonFileUrl(text, cursor)
                    }
                    continue
                }
                val url = nextUrl ?: break
                append(redactPlatformPaths(text.substring(pendingStart, url.first)))
                append(redactUrlCredentials(text.substring(url.first, url.last + 1)))
                cursor = url.last + 1
                pendingStart = cursor
                nextUrl = findNextNonFileUrl(text, cursor)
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
): Boolean = index < text.length && (text[index] == '/' || startsWithWindowsPathRoot(text, index))

private fun startsWithWindowsPathRoot(
    text: String,
    index: Int,
): Boolean {
    if (index >= text.length) return false
    val first = text[index]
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
): Int {
    val contentStart = openQuote + 1
    var lastEscapedQuote = -1
    var index = contentStart
    while (index < lineEnd) {
        val quote = findCharUntil(text, '"', index, lineEnd)
        if (quote < 0) break
        if (!isEscapedQuote(text, quote, contentStart)) {
            return quote
        }
        lastEscapedQuote = quote
        index = quote + 1
    }
    return if (lastEscapedQuote >= 0 && startsWithWindowsPathRoot(text, contentStart)) {
        lastEscapedQuote
    } else {
        -1
    }
}

private fun isEscapedQuote(
    text: String,
    quoteIndex: Int,
    contentStart: Int,
): Boolean {
    var backslashes = 0
    var cursor = quoteIndex - 1
    while (cursor >= contentStart && text[cursor] == '\\') {
        backslashes += 1
        cursor -= 1
    }
    return backslashes % 2 == 1
}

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

private fun findNextNonFileUrl(
    text: String,
    startIndex: Int,
): IntRange? {
    var cursor = startIndex
    while (cursor < text.length) {
        val schemeEnd = text.indexOf("://", cursor)
        if (schemeEnd < 0) return null
        val afterScheme = schemeEnd + 3
        val schemeStart = findNonFileSchemeStart(text, schemeEnd, minStart = startIndex, allowSlashBefore = false)
        if (schemeStart < 0) {
            cursor = afterScheme
            continue
        }
        val urlEnd = scanNonFileUrlEnd(text, afterScheme)
        if (urlEnd > afterScheme) {
            return schemeStart until urlEnd
        }
        cursor = afterScheme
    }
    return null
}

private fun scanNonFileUrlEnd(
    text: String,
    start: Int,
): Int {
    var index = start
    while (index < text.length) {
        if (text.regionMatches(index, REDACTED_CREDENTIALS_TOKEN, 0, REDACTED_CREDENTIALS_TOKEN.length, ignoreCase = true)) {
            index += REDACTED_CREDENTIALS_TOKEN.length
        } else if (!isNonFileUrlTerminator(text[index])) {
            index += 1
        } else {
            break
        }
    }
    return index
}

private fun isNonFileUrlTerminator(ch: Char): Boolean =
    ch.isWhitespace() ||
        ch == '"' ||
        ch == '<' ||
        ch == '>' ||
        ch == ';' ||
        ch == ',' ||
        ch == '|' ||
        ch == ')' ||
        ch == ']' ||
        ch == '}' ||
        ch == '“' ||
        ch == '”'

private fun redactFallbackUrlCredentials(text: String): String {
    var cursor = 0
    var copiedUntil = 0
    var result: StringBuilder? = null
    while (cursor < text.length) {
        val schemeEnd = text.indexOf("://", cursor)
        if (schemeEnd < 0) break
        val authorityStart = schemeEnd + 3
        if (!hasValidNonFileSchemeBefore(text, schemeEnd, minStart = cursor, allowSlashBefore = true)) {
            cursor = authorityStart
            continue
        }
        var authorityEnd = text.length
        for (index in authorityStart until text.length) {
            val ch = text[index]
            if (ch.isWhitespace() || ch == '/' || ch == '?' || ch == '#' || ch == '&') {
                authorityEnd = index
                break
            }
        }
        var atIndex = -1
        for (index in (authorityEnd - 1) downTo (authorityStart + 1)) {
            if (text[index] == '@') {
                atIndex = index
                break
            }
        }
        if (atIndex > authorityStart) {
            val builder = result ?: StringBuilder(text.length).also { result = it }
            builder.append(text, copiedUntil, authorityStart)
            builder.append(REDACTED_CREDENTIALS_TOKEN)
            copiedUntil = atIndex + 1
            cursor = atIndex + 1
        } else {
            cursor = authorityStart
        }
    }
    val builder = result ?: return text
    builder.append(text, copiedUntil, text.length)
    return builder.toString()
}

private fun hasValidNonFileSchemeBefore(
    url: String,
    schemeEnd: Int,
    minStart: Int = 0,
    allowSlashBefore: Boolean = true,
): Boolean = findNonFileSchemeStart(url, schemeEnd, minStart = minStart, allowSlashBefore = allowSlashBefore) >= 0

private fun findNonFileSchemeStart(
    text: String,
    schemeEnd: Int,
    minStart: Int = 0,
    allowSlashBefore: Boolean = true,
): Int {
    var runStart = schemeEnd
    while (runStart > minStart && isSchemeContinuationChar(text[runStart - 1])) {
        runStart -= 1
    }
    if (runStart == schemeEnd) return -1
    var candidate = runStart
    while (candidate < schemeEnd) {
        if (text[candidate].isAsciiLetter() && isAllowedBeforeScheme(text, candidate, allowSlashBefore)) {
            val length = schemeEnd - candidate
            return if (length == 4 && text.regionMatches(candidate, "file", 0, 4, ignoreCase = true)) {
                -1
            } else {
                candidate
            }
        }
        val nextPlus = text.indexOf('+', candidate)
        if (nextPlus < 0 || nextPlus >= schemeEnd) return -1
        candidate = nextPlus + 1
    }
    return -1
}

private fun isAllowedBeforeScheme(
    text: String,
    schemeStart: Int,
    allowSlashBefore: Boolean,
): Boolean {
    if (schemeStart == 0) return true
    val before = text[schemeStart - 1]
    if (before == '/') return allowSlashBefore
    return !(before.isLetterOrDigit() || before == '_' || before == '.' || before == '\\' || before == '-')
}

private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

private fun isSchemeContinuationChar(ch: Char): Boolean = ch.isAsciiLetter() || ch in '0'..'9' || ch == '+' || ch == '.' || ch == '-'

private fun redactAuthorizationHeaders(text: String): String =
    AUTH_HEADER.replace(text) { match ->
        val matched = match.value
        var valueStart = 0
        while (valueStart < matched.length && matched[valueStart] != ':' && matched[valueStart] != '=') {
            valueStart += 1
        }
        valueStart += 1
        while (valueStart < matched.length && (matched[valueStart] == ' ' || matched[valueStart] == '\t')) {
            valueStart += 1
        }
        val prefix = matched.substring(0, valueStart)
        val value = matched.substring(valueStart)
        when (val first = value.firstOrNull()) {
            '"', '\'' -> {
                val closed = value.length >= 2 && value.last() == first && !isEscapedQuote(value, value.lastIndex, 1)
                if (closed) "$prefix$first<redacted-credentials>$first" else "$prefix$first<redacted-credentials>"
            }

            '[' -> {
                if (isClosedBracketedValue(value)) "$prefix[<redacted-credentials>]" else "$prefix[<redacted-credentials>"
            }

            else -> {
                "$prefix<redacted-credentials>"
            }
        }
    }

private fun isClosedBracketedValue(value: String): Boolean {
    if (value.length < 2 || value.first() != '[' || value.last() != ']') return false
    var index = 1
    val end = value.lastIndex
    while (index < end) {
        val ch = value[index]
        if (ch == '"' || ch == '\'') {
            index += 1
            var closed = false
            while (index < end) {
                if (value[index] == '\\') {
                    index += 2
                } else if (value[index] == ch) {
                    index += 1
                    closed = true
                    break
                } else {
                    index += 1
                }
            }
            if (!closed) return false
        } else {
            index += 1
        }
    }
    return true
}

private fun normalizeSensitivePath(path: String): String? {
    if (path.isBlank()) return null
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isBlank() || isBareDrivePrefix(trimmed)) return null
    return trimmed
}

private fun isBareDrivePrefix(value: String): Boolean = value.length == 2 && value[0].isAsciiLetter() && value[1] == ':'

// Apostrophes are valid filename characters, not unquoted-path terminators. Quoted
// paths above use their matching delimiter (and allow embedded O'Reilly-style names).
private const val REDACTED_CREDENTIALS_TOKEN = "<redacted-credentials>@"
private const val UNQUOTED_PATH_TAIL = """[^\r\n\t"<>;,|)\]}“”]*"""
private const val AUTH_HEADER_DOUBLE_QUOTED_VALUE = """"(?:\\.|[^"\\\r\n])*"?"""
private const val AUTH_HEADER_SINGLE_QUOTED_VALUE = """'(?:\\.|[^'\\\r\n])*'?"""
private const val AUTH_HEADER_BRACKETED_VALUE = """\[(?:[^\]"'\r\n]|"(?:\\.|[^"\\\r\n])*"|'(?:\\.|[^'\\\r\n])*')*(?:\]|["'][^\r\n]*)?"""
private const val AUTH_HEADER_QUOTED_OR_BRACKETED_VALUE =
    "$AUTH_HEADER_DOUBLE_QUOTED_VALUE|$AUTH_HEADER_SINGLE_QUOTED_VALUE|$AUTH_HEADER_BRACKETED_VALUE"
private const val AUTH_HEADER_DELIMITED_VALUE = """[^\r\n\t ,;\])}][^\r\n,;\])}]*"""
private const val AUTH_HEADER_UNQUOTED_VALUE = """[^\r\n\t \])}][^\r\n\])}]*"""
private val WINDOWS_ABSOLUTE_PATH = Regex("""(?i)(?<![A-Za-z0-9])[A-Z]:[\\/]$UNQUOTED_PATH_TAIL""")
private val UNC_ABSOLUTE_PATH = Regex("""(?<!\\)\\\\$UNQUOTED_PATH_TAIL""")
private val AUTH_HEADER =
    Regex(
        """(?i)(?<![A-Za-z0-9_-])(?:""" +
            """(?:"(?:Proxy-)?Authorization"|'(?:Proxy-)?Authorization')[ \t]*[:=][ \t]*""" +
            """(?:$AUTH_HEADER_QUOTED_OR_BRACKETED_VALUE|$AUTH_HEADER_DELIMITED_VALUE)""" +
            """|(?:Proxy-)?Authorization[ \t]*=[ \t]*""" +
            """(?:$AUTH_HEADER_QUOTED_OR_BRACKETED_VALUE|$AUTH_HEADER_DELIMITED_VALUE)""" +
            """|(?:Proxy-)?Authorization[ \t]*:[ \t]*""" +
            """(?:$AUTH_HEADER_QUOTED_OR_BRACKETED_VALUE|$AUTH_HEADER_UNQUOTED_VALUE)""" +
            """)""",
    )
private val UNIX_ABSOLUTE_PATH = Regex("""(?<![A-Za-z0-9/\\])/$UNQUOTED_PATH_TAIL""")
private val FILE_URI = Regex("""(?i)file:/+$UNQUOTED_PATH_TAIL""")

internal fun defaultSensitivePaths(
    userHome: String? = readSensitivePathOrNull { System.getProperty("user.home") },
    environmentSdkmanHome: String? = readSensitivePathOrNull { System.getenv("SDKMAN_DIR") },
    extraPaths: List<String?> = emptyList(),
): List<String> =
    (listOf(userHome, environmentSdkmanHome) + extraPaths)
        .filterNotNull()
        .filter(String::isNotBlank)
        .distinct()

private inline fun readSensitivePathOrNull(provider: () -> String?): String? =
    try {
        provider()
    } catch (_: Exception) {
        null
    }
