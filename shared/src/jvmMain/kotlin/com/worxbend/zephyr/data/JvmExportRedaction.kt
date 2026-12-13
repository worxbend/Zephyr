package com.worxbend.zephyr.data

import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** One policy for free-text persistence and exports; identifiers stay structured/validated.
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
        val headerRedacted = AUTH_HEADER.replace(tokenRedacted, "$1$2<redacted-credentials>")
        return configuredPaths.fold(headerRedacted) { redacted, path -> path.replace(redacted, "<redacted-path>") }
    }

    private fun redactQuotedPathsAndUrls(text: String): String =
        buildString(text.length) {
            var pendingStart = 0
            var cursor = 0
            var nextUrl = NON_FILE_URL.find(text, 0)
            var unclosedDoubleQuoteLineEnd = -1
            var unclosedSingleQuoteLineEnd = -1

            while (cursor < text.length) {
                val urlStart = nextUrl?.range?.first ?: text.length
                var scan = cursor
                var matchedQuotedPath = false
                while (scan < urlStart) {
                    val ch = text[scan]
                    if (ch == '"' && scan >= unclosedDoubleQuoteLineEnd && startsWithAbsolutePathRoot(text, scan + 1)) {
                        val endQuote = findDoubleQuotedPathEnd(text, scan)
                        if (endQuote >= 0) {
                            append(redactPlatformPaths(text.substring(pendingStart, scan)))
                            append("\"<redacted-path>\"")
                            cursor = endQuote + 1
                            pendingStart = cursor
                            matchedQuotedPath = true
                            break
                        } else {
                            unclosedDoubleQuoteLineEnd = findLineEnd(text, scan + 1)
                        }
                    } else if (ch == '\'' && scan >= unclosedSingleQuoteLineEnd && startsWithAbsolutePathRoot(text, scan + 1)) {
                        val endQuote = findSingleQuotedPathEnd(text, scan)
                        if (endQuote >= 0) {
                            append(redactPlatformPaths(text.substring(pendingStart, scan)))
                            append("'<redacted-path>'")
                            cursor = endQuote + 1
                            pendingStart = cursor
                            matchedQuotedPath = true
                            break
                        } else {
                            unclosedSingleQuoteLineEnd = findLineEnd(text, scan + 1)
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
): Int {
    val lineEnd = findLineEnd(text, openQuote + 1)
    val closeQuote = text.indexOf('"', openQuote + 1)
    return if (closeQuote in (openQuote + 1) until lineEnd) closeQuote else -1
}

private fun findSingleQuotedPathEnd(
    text: String,
    openQuote: Int,
): Int {
    val lineEnd = findLineEnd(text, openQuote + 1)
    var index = openQuote + 1
    while (index < lineEnd) {
        val quote = text.indexOf('\'', index)
        if (quote < 0 || quote >= lineEnd) return -1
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
    val schemeEnd = url.indexOf("://")
    if (schemeEnd < 0) return url
    val authorityStart = schemeEnd + 3
    var authorityEnd = url.length
    for (index in authorityStart until url.length) {
        val ch = url[index]
        if (ch == '/' || ch == '?' || ch == '#') {
            authorityEnd = index
            break
        }
    }
    val atIndex = url.lastIndexOf('@', authorityEnd - 1)
    if (atIndex <= authorityStart) return url
    return buildString(url.length) {
        append(url, 0, authorityStart)
        append("<redacted-credentials>")
        append(url, atIndex, url.length)
    }
}

// Apostrophes are valid filename characters, not unquoted-path terminators. Quoted
// paths above use their matching delimiter (and allow embedded O'Reilly-style names).
private const val UNQUOTED_PATH_TAIL = """[^\r\n\t"<>;,|)\]}“”]*"""
private val WINDOWS_ABSOLUTE_PATH = Regex("""(?i)(?<![A-Za-z0-9])[A-Z]:[\\/]$UNQUOTED_PATH_TAIL""")
private val UNC_ABSOLUTE_PATH = Regex("""(?<!\\)\\\\$UNQUOTED_PATH_TAIL""")
private val NON_FILE_URL =
    Regex("""(?i)(?<![\p{L}\p{N}_./\\-])(?!file:)[A-Z][A-Z0-9+.-]*://(?:<redacted-credentials>@)?[^\s"<>;,|)\]}“”]+""")
private val AUTH_HEADER =
    Regex("""(?i)(?<![A-Za-z0-9_-])((?:Proxy-)?Authorization)([ \t]*[:=][ \t]*)[^\r\n\t ][^\r\n]*""")
private val UNIX_ABSOLUTE_PATH = Regex("""(?<![A-Za-z0-9/\\])/$UNQUOTED_PATH_TAIL""")
private val FILE_URI = Regex("""(?i)file:/+$UNQUOTED_PATH_TAIL""")

internal const val MAX_UNIQUE_EXPORT_ATTEMPTS = 1_000

internal fun writeUniqueExportFile(
    directory: Path,
    stem: String,
    extension: String,
    content: String,
    writeFile: (Path, String) -> Unit = ::createNewUtf8ExportFile,
): Path {
    for (attempt in 1..MAX_UNIQUE_EXPORT_ATTEMPTS) {
        val candidate =
            if (attempt == 1) {
                directory.resolve("$stem$extension")
            } else {
                directory.resolve("$stem-$attempt$extension")
            }
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) continue
        try {
            writeFile(candidate, content)
            return candidate
        } catch (_: FileAlreadyExistsException) {
            continue
        }
    }
    throw IOException("Could not allocate a unique export path for $stem$extension after $MAX_UNIQUE_EXPORT_ATTEMPTS attempts.")
}

internal fun createNewUtf8ExportFile(
    destination: Path,
    content: String,
) {
    Files.writeString(
        destination,
        content,
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE,
    )
}

internal fun defaultSensitiveExportPaths(
    userHome: String? = readSensitivePathOrNull { System.getProperty("user.home") },
    environmentSdkmanHome: String? = readSensitivePathOrNull { System.getenv("SDKMAN_DIR") },
    configuredSdkmanHome: String? = readSensitivePathOrNull { JvmSdkmanHomeConfigurationService().resolveHome().toString() },
): List<String> =
    listOfNotNull(userHome, environmentSdkmanHome, configuredSdkmanHome)
        .filter(String::isNotBlank)
        .distinct()

private inline fun readSensitivePathOrNull(provider: () -> String?): String? =
    try {
        provider()
    } catch (_: Exception) {
        null
    }
