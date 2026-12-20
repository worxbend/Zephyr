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
            var unclosedEscapedDoubleQuoteLineEnd = -1
            var unclosedSingleQuoteLineEnd = -1

            while (cursor < text.length) {
                val urlStart = nextUrl?.first ?: text.length
                var scan = cursor
                var matchedQuotedPath = false
                while (scan < urlStart) {
                    val ch = text[scan]
                    if (ch == '"' && startsWithAbsolutePathRoot(text, scan + 1)) {
                        if (isEscapedQuote(text, scan, 0)) {
                            if (scan >= unclosedEscapedDoubleQuoteLineEnd) {
                                if (scan >= currentLineEnd) {
                                    currentLineEnd = findLineEnd(text, scan)
                                }
                                val endQuote = findEscapedDoubleQuotedPathEnd(text, scan, currentLineEnd)
                                if (endQuote >= 0) {
                                    append(redactPlatformPaths(text.substring(pendingStart, scan)))
                                    append("\"<redacted-path>\\\"")
                                    cursor = endQuote + 1
                                    pendingStart = cursor
                                    matchedQuotedPath = true
                                    break
                                } else if (findCharUntil(text, '"', scan + 1, currentLineEnd) < 0) {
                                    unclosedEscapedDoubleQuoteLineEnd = currentLineEnd
                                }
                            }
                        } else if (scan >= unclosedDoubleQuoteLineEnd) {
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

private fun findEscapedDoubleQuotedPathEnd(
    text: String,
    openQuote: Int,
    lineEnd: Int,
): Int {
    val contentStart = openQuote + 1
    val quote = findCharUntil(text, '"', contentStart, lineEnd)
    if (quote < 0) return -1
    return if (isEscapedQuote(text, quote, contentStart)) quote else -1
}

private fun isEscapedQuote(
    text: String,
    quoteIndex: Int,
    contentStart: Int,
): Boolean = countPrecedingBackslashes(text, quoteIndex, contentStart) % 2 == 1

private fun countPrecedingBackslashes(
    text: String,
    index: Int,
    minIndex: Int,
): Int {
    var backslashes = 0
    var cursor = index - 1
    while (cursor >= minIndex && text[cursor] == '\\') {
        backslashes += 1
        cursor -= 1
    }
    return backslashes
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
        if (!hasValidNonFileSchemeBefore(url, schemeEnd, minStart = scanCursor, allowSlashBefore = true, allowUnderscoreBefore = true)) {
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
    var tokenScanCursor = 0
    var inQueryToken = false
    while (cursor < text.length) {
        val schemeEnd = text.indexOf("://", cursor)
        if (schemeEnd < 0) break
        while (tokenScanCursor < schemeEnd) {
            val ch = text[tokenScanCursor]
            if (ch.isWhitespace()) {
                inQueryToken = false
            } else if (ch == '?') {
                inQueryToken = true
            }
            tokenScanCursor += 1
        }
        val authorityStart = schemeEnd + 3
        if (!hasValidNonFileSchemeBefore(text, schemeEnd, minStart = cursor, allowSlashBefore = true, allowUnderscoreBefore = true)) {
            cursor = authorityStart
            continue
        }
        var authorityEnd = text.length
        for (index in authorityStart until text.length) {
            val ch = text[index]
            if (ch.isWhitespace() || ch == '/' || ch == '?' || ch == '#' || (inQueryToken && ch == '&')) {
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
    allowUnderscoreBefore: Boolean = false,
): Boolean =
    findNonFileSchemeStart(
        text = url,
        schemeEnd = schemeEnd,
        minStart = minStart,
        allowSlashBefore = allowSlashBefore,
        allowUnderscoreBefore = allowUnderscoreBefore,
    ) >= 0

private fun findNonFileSchemeStart(
    text: String,
    schemeEnd: Int,
    minStart: Int = 0,
    allowSlashBefore: Boolean = true,
    allowUnderscoreBefore: Boolean = false,
): Int {
    var runStart = schemeEnd
    while (runStart > minStart && isSchemeContinuationChar(text[runStart - 1])) {
        runStart -= 1
    }
    if (runStart == schemeEnd) return -1
    var candidate = runStart
    while (candidate < schemeEnd) {
        if (
            text[candidate].isAsciiLetter() &&
            (candidate > runStart || isAllowedBeforeScheme(text, candidate, allowSlashBefore, allowUnderscoreBefore))
        ) {
            val length = schemeEnd - candidate
            return if (length == 4 && text.regionMatches(candidate, "file", 0, 4, ignoreCase = true)) {
                -1
            } else {
                candidate
            }
        }
        val nextDelimiter = findNextSchemeDelimiter(text, candidate, schemeEnd)
        if (nextDelimiter < 0) return -1
        candidate = nextDelimiter + 1
    }
    return -1
}

private fun findNextSchemeDelimiter(
    text: String,
    start: Int,
    endExclusive: Int,
): Int {
    for (index in start until endExclusive) {
        when (text[index]) {
            '+', '-', '.' -> return index
        }
    }
    return -1
}

private fun isAllowedBeforeScheme(
    text: String,
    schemeStart: Int,
    allowSlashBefore: Boolean,
    allowUnderscoreBefore: Boolean,
): Boolean {
    if (schemeStart == 0) return true
    val before = text[schemeStart - 1]
    if (before == '/') return allowSlashBefore
    if (before == '_') return allowUnderscoreBefore
    return !(before.isLetterOrDigit() || before == '.' || before == '\\' || before == '-')
}

private fun Char.isAsciiLetter(): Boolean = this in 'A'..'Z' || this in 'a'..'z'

private fun isSchemeContinuationChar(ch: Char): Boolean = ch.isAsciiLetter() || ch in '0'..'9' || ch == '+' || ch == '.' || ch == '-'

private data class ScannedAuthValue(
    val endExclusive: Int,
    val replacement: String,
)

private fun redactAuthorizationHeaders(text: String): String {
    var cursor = 0
    var copiedUntil = 0
    var result: StringBuilder? = null
    val enclosingStack = ArrayDeque<Char>()
    var stackCursor = 0
    var noDoubleQuoteUntil = -1
    var noSingleQuoteUntil = -1

    while (cursor < text.length) {
        val match = AUTH_HEADER_PREFIX.find(text, cursor) ?: break
        val matchStart = match.range.first
        val valueStart = match.range.last + 1
        if (valueStart >= text.length) break

        // Advance enclosing delimiter state up to matchStart in linear time.
        var index = stackCursor
        while (index < matchStart) {
            val ch = text[index]
            when {
                ch == '\r' || ch == '\n' -> {
                    enclosingStack.clear()
                    noDoubleQuoteUntil = -1
                    noSingleQuoteUntil = -1
                    index += 1
                }

                ch == '"' && index >= noDoubleQuoteUntil -> {
                    val end = findClosedQuoteBefore(text, index, matchStart, '"')
                    if (end >= 0) {
                        index = end + 1
                    } else {
                        noDoubleQuoteUntil = matchStart
                        index += 1
                    }
                }

                ch == '\'' && index >= noSingleQuoteUntil && (index == 0 || !text[index - 1].isLetterOrDigit()) -> {
                    val end = findClosedQuoteBefore(text, index, matchStart, '\'')
                    if (end >= 0) {
                        index = end + 1
                    } else {
                        noSingleQuoteUntil = matchStart
                        index += 1
                    }
                }

                ch == '{' || ch == '(' || ch == '[' -> {
                    enclosingStack.addLast(ch)
                    index += 1
                }

                ch == '}' || ch == ')' || ch == ']' -> {
                    if (enclosingStack.isNotEmpty() && enclosingStack.last() == matchingOpenDelimiter(ch)) {
                        enclosingStack.removeLast()
                    }
                    index += 1
                }

                else -> {
                    index += 1
                }
            }
        }
        stackCursor = matchStart

        val lineEnd = findLineEnd(text, valueStart)
        if (valueStart >= lineEnd) {
            cursor = valueStart
            continue
        }

        val isQuotedKey =
            text[matchStart] == '"' ||
                text[matchStart] == '\'' ||
                (text[matchStart] == '\\' && matchStart + 1 < valueStart && text[matchStart + 1] == '"')
        val separator = findAuthSeparator(text, matchStart, valueStart)
        val isUnquotedColon = !isQuotedKey && separator == ':'
        val first = text[valueStart]
        val scanned =
            when {
                first == '"' || first == '\'' -> {
                    scanQuotedAuthValue(text, valueStart, lineEnd, first)
                }

                first == '\\' && valueStart + 1 < lineEnd && text[valueStart + 1] == '"' -> {
                    scanEscapedDoubleQuotedAuthValue(text, valueStart, lineEnd)
                }

                first == '[' -> {
                    scanBracketedAuthValue(text, valueStart, lineEnd)
                }

                else -> {
                    val valueEnd =
                        if (isUnquotedColon) {
                            scanUnquotedColonAuthValue(text, valueStart, lineEnd, enclosingStack)
                        } else {
                            scanDelimitedAuthValue(text, valueStart, lineEnd, enclosingStack)
                        }
                    if (valueEnd <= valueStart) {
                        null
                    } else {
                        ScannedAuthValue(valueEnd, "<redacted-credentials>")
                    }
                }
            }

        if (scanned == null) {
            cursor = valueStart
            continue
        }

        val builder = result ?: StringBuilder(text.length).also { result = it }
        builder.append(text, copiedUntil, valueStart)
        builder.append(scanned.replacement)
        copiedUntil = scanned.endExclusive
        cursor = scanned.endExclusive
        stackCursor = scanned.endExclusive
    }

    val builder = result ?: return text
    builder.append(text, copiedUntil, text.length)
    return builder.toString()
}

private fun findAuthSeparator(
    text: String,
    matchStart: Int,
    valueStart: Int,
): Char {
    var index = valueStart - 1
    while (index >= matchStart && (text[index] == ' ' || text[index] == '\t')) {
        index -= 1
    }
    return if (index >= matchStart) text[index] else ':'
}

private fun findClosedQuoteBefore(
    text: String,
    openQuote: Int,
    limitExclusive: Int,
    quote: Char,
): Int {
    var index = openQuote + 1
    while (index < limitExclusive) {
        val ch = text[index]
        if (ch == '\r' || ch == '\n') return -1
        if (ch == '\\') {
            if (index + 1 < limitExclusive && (text[index + 1] == '\r' || text[index + 1] == '\n')) return -1
            index += 2
        } else if (ch == quote) {
            return index
        } else {
            index += 1
        }
    }
    return -1
}

private fun skipQuotedAuthSegment(
    text: String,
    openQuote: Int,
    lineEnd: Int,
    quote: Char,
): Int {
    var index = openQuote + 1
    while (index < lineEnd) {
        val ch = text[index]
        if (ch == '\\') {
            index = minOf(index + 2, lineEnd)
        } else if (ch == quote) {
            return index + 1
        } else {
            index += 1
        }
    }
    return lineEnd
}

private fun scanQuotedAuthValue(
    text: String,
    valueStart: Int,
    lineEnd: Int,
    quote: Char,
): ScannedAuthValue {
    val afterQuote = skipQuotedAuthSegment(text, valueStart, lineEnd, quote)
    val closed =
        afterQuote <= lineEnd &&
            afterQuote > valueStart + 1 &&
            text[afterQuote - 1] == quote &&
            !isEscapedQuote(text, afterQuote - 1, valueStart + 1)
    val replacement =
        if (closed) {
            "$quote<redacted-credentials>$quote"
        } else {
            "$quote<redacted-credentials>"
        }
    return ScannedAuthValue(afterQuote, replacement)
}

private fun scanEscapedDoubleQuotedAuthValue(
    text: String,
    valueStart: Int,
    lineEnd: Int,
): ScannedAuthValue {
    val contentStart = valueStart + 2
    var index = contentStart
    while (index < lineEnd) {
        val quote = findCharUntil(text, '"', index, lineEnd)
        if (quote < 0) {
            return ScannedAuthValue(lineEnd, """\"<redacted-credentials>""")
        }
        val backslashes = countPrecedingBackslashes(text, quote, contentStart)
        when {
            backslashes % 2 == 0 -> {
                return ScannedAuthValue(quote, """\"<redacted-credentials>""")
            }

            backslashes % 4 == 1 -> {
                return ScannedAuthValue(quote + 1, """\"<redacted-credentials>\"""")
            }

            else -> {
                index = quote + 1
            }
        }
    }
    return ScannedAuthValue(lineEnd, """\"<redacted-credentials>""")
}

private fun scanBracketedAuthValue(
    text: String,
    valueStart: Int,
    lineEnd: Int,
): ScannedAuthValue {
    var index = valueStart + 1
    while (index < lineEnd) {
        val ch = text[index]
        when {
            ch == '"' || ch == '\'' -> {
                val afterQuote = skipQuotedAuthSegment(text, index, lineEnd, ch)
                val closed =
                    afterQuote <= lineEnd &&
                        afterQuote > index + 1 &&
                        text[afterQuote - 1] == ch &&
                        !isEscapedQuote(text, afterQuote - 1, index + 1)
                if (!closed) {
                    return ScannedAuthValue(lineEnd, "[<redacted-credentials>")
                }
                index = afterQuote
            }

            ch == '\\' && index + 1 < lineEnd && text[index + 1] == '"' -> {
                val scanned = scanEscapedDoubleQuotedAuthValue(text, index, lineEnd)
                if (!scanned.replacement.endsWith("""\"""")) {
                    return ScannedAuthValue(scanned.endExclusive, "[<redacted-credentials>")
                }
                index = scanned.endExclusive
            }

            ch == ']' -> {
                return ScannedAuthValue(index + 1, "[<redacted-credentials>]")
            }

            else -> {
                index += 1
            }
        }
    }
    return ScannedAuthValue(lineEnd, "[<redacted-credentials>")
}

private fun scanDelimitedAuthValue(
    text: String,
    valueStart: Int,
    lineEnd: Int,
    enclosingStack: ArrayDeque<Char>,
): Int =
    scanUnquotedAuthValue(
        text = text,
        valueStart = valueStart,
        lineEnd = lineEnd,
        enclosingStack = enclosingStack,
        splitOnCollectionDelimiter = enclosingStack.isNotEmpty() && !isMultiParameterAuthScheme(text, valueStart, lineEnd),
    )

private fun scanUnquotedColonAuthValue(
    text: String,
    valueStart: Int,
    lineEnd: Int,
    enclosingStack: ArrayDeque<Char>,
): Int =
    scanUnquotedAuthValue(
        text = text,
        valueStart = valueStart,
        lineEnd = lineEnd,
        enclosingStack = enclosingStack,
        splitOnCollectionDelimiter = false,
    )

private fun scanUnquotedAuthValue(
    text: String,
    valueStart: Int,
    lineEnd: Int,
    enclosingStack: ArrayDeque<Char>,
    splitOnCollectionDelimiter: Boolean,
): Int {
    val innerStack = ArrayDeque<Char>()
    var index = valueStart
    while (index < lineEnd) {
        val ch = text[index]
        when {
            ch == '"' -> {
                index = skipQuotedAuthSegment(text, index, lineEnd, '"')
            }

            ch == '\\' && index + 1 < lineEnd && text[index + 1] == '"' -> {
                index = scanEscapedDoubleQuotedAuthValue(text, index, lineEnd).endExclusive
            }

            ch == '\'' && (index == valueStart || !text[index - 1].isLetterOrDigit()) -> {
                index = skipQuotedAuthSegment(text, index, lineEnd, '\'')
            }

            (ch == ',' || ch == ';') && splitOnCollectionDelimiter && innerStack.isEmpty() -> {
                return index
            }

            ch == '{' || ch == '(' || ch == '[' -> {
                innerStack.addLast(ch)
                index += 1
            }

            ch == '}' || ch == ')' || ch == ']' -> {
                val expectedOpen = matchingOpenDelimiter(ch)
                if (innerStack.isNotEmpty() && innerStack.last() == expectedOpen) {
                    innerStack.removeLast()
                    index += 1
                } else if (innerStack.isEmpty() && enclosingStack.isNotEmpty() && enclosingStack.last() == expectedOpen) {
                    return index
                } else {
                    index += 1
                }
            }

            else -> {
                index += 1
            }
        }
    }
    return lineEnd
}

private fun isMultiParameterAuthScheme(
    text: String,
    valueStart: Int,
    lineEnd: Int,
): Boolean {
    var index = valueStart
    while (index < lineEnd && isAuthSchemeChar(text[index])) {
        index += 1
    }
    if (index == valueStart || index >= lineEnd) return false
    if (text[index] != ' ' && text[index] != '\t') return false
    val schemeLength = index - valueStart
    if (MULTI_PARAM_AUTH_SCHEMES.any { scheme ->
            scheme.length == schemeLength &&
                text.regionMatches(valueStart, scheme, 0, schemeLength, ignoreCase = true)
        }
    ) {
        return true
    }
    if (SINGLE_TOKEN_AUTH_SCHEMES.any { scheme ->
            scheme.length == schemeLength &&
                text.regionMatches(valueStart, scheme, 0, schemeLength, ignoreCase = true)
        }
    ) {
        return false
    }
    var paramStart = index
    while (paramStart < lineEnd && (text[paramStart] == ' ' || text[paramStart] == '\t')) {
        paramStart += 1
    }
    var paramEnd = paramStart
    while (paramEnd < lineEnd && isAuthParamNameChar(text[paramEnd])) {
        paramEnd += 1
    }
    return paramEnd > paramStart &&
        paramEnd + 1 < lineEnd &&
        text[paramEnd] == '=' &&
        text[paramEnd + 1] != '=' &&
        !text[paramEnd + 1].isWhitespace()
}

private fun isAuthSchemeChar(ch: Char): Boolean = ch.isAsciiLetter() || ch in '0'..'9' || ch == '-' || ch == '_'

private fun isAuthParamNameChar(ch: Char): Boolean = ch.isAsciiLetter() || ch in '0'..'9' || ch == '-' || ch == '_' || ch == '.'

private fun matchingOpenDelimiter(closing: Char): Char =
    when (closing) {
        '}' -> '{'
        ')' -> '('
        ']' -> '['
        else -> '\u0000'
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
private val MULTI_PARAM_AUTH_SCHEMES =
    listOf(
        "Digest",
        "OAuth",
        "Signature",
        "AWS4-HMAC-SHA256",
        "Mutual",
        "HOBA",
        "SCRAM-SHA-1",
        "SCRAM-SHA-256",
    )
private val SINGLE_TOKEN_AUTH_SCHEMES =
    listOf(
        "Basic",
        "Bearer",
        "Token",
        "ApiKey",
        "Api-Key",
        "Bot",
        "Negotiate",
        "NTLM",
    )
private const val UNQUOTED_PATH_TAIL = """[^\r\n\t"<>;,|)\]}“”]*"""
private val WINDOWS_ABSOLUTE_PATH = Regex("""(?i)(?<![A-Za-z0-9])[A-Z]:[\\/]$UNQUOTED_PATH_TAIL""")
private val UNC_ABSOLUTE_PATH = Regex("""(?<![A-Za-z0-9\\])\\\\[^\r\n\t\\ "<>;,|)\]}“”]$UNQUOTED_PATH_TAIL""")
private val AUTH_HEADER_PREFIX =
    Regex(
        """(?i)(?<![A-Za-z0-9_-])(?:""" +
            """(?:\\"(?:Proxy-)?Authorization\\"|"(?:Proxy-)?Authorization"|'(?:Proxy-)?Authorization')[ \t]*[:=][ \t]*""" +
            """|(?:Proxy-)?Authorization[ \t]*[:=][ \t]*""" +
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
