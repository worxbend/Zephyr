package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.candidateKindFor
import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.domain.displayNameFor
import com.worxbend.zephyr.domain.isControlCharacter
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import java.net.URI

enum class VersionParseConfidence {
    Trusted,
    Degraded,
}

data class VersionParseReport(
    val versions: List<CandidateVersion>,
    val confidence: VersionParseConfidence,
    val issues: List<String> = emptyList(),
    val rejectedRows: List<String> = emptyList(),
) {
    val isTrusted: Boolean
        get() = confidence == VersionParseConfidence.Trusted
}

object SdkmanApiResponseParser {
    private val installLine = Regex("""^\s*\$\s+sdk\s+install\s+([a-zA-Z0-9._-]+)\s*$""")
    private val urlPattern = Regex("""https?://\S+""")
    private val whitespace = Regex("""\s+""")
    private val structuralBoundary = Regex("""^[-=]{10,}$""")
    private val numericPrefix = Regex("""^(\d+)""")

    fun parseCandidateIdsCsv(raw: String): List<String> = parseCandidateIdsCsvStrict(raw).orEmpty()

    fun parseVersionsCsv(raw: String): List<String> = parseVersionsCsvStrict(raw).orEmpty()

    internal fun parseCandidateIdsCsvStrict(raw: String): List<String>? = parseStrictCsv(raw, ::isValidSdkmanCandidateName)

    internal fun parseVersionsCsvStrict(raw: String): List<String>? = parseStrictCsv(raw, ::isValidSdkmanVersion)

    private fun parseStrictCsv(
        raw: String,
        validator: (String) -> Boolean,
    ): List<String>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        if ('\n' in trimmed || '\r' in trimmed || looksLikeHtml(trimmed)) return null
        val valid = mutableListOf<String>()
        for (rawToken in trimmed.split(',')) {
            val token = rawToken.trim()
            if (token.isEmpty()) continue
            if (!validator(token)) return null
            valid += token
        }
        if (valid.isEmpty()) return null
        return valid.distinct()
    }

    fun parseCatalog(
        raw: String,
        installedNames: Set<String>,
    ): List<CandidateCatalogItem> {
        if (looksLikeHtml(raw)) return emptyList()
        val lines = raw.lines()
        val items = mutableListOf<CandidateCatalogItem>()
        var blockStart = 0
        for (index in lines.indices) {
            val line = lines[index]
            if (structuralBoundary.matches(line.trim())) {
                blockStart = index + 1
                continue
            }
            val match = installLine.matchEntire(line) ?: continue
            val currentBlockStart = blockStart
            blockStart = index + 1
            val name = match.groupValues[1]
            if (!isValidSdkmanCandidateName(name)) continue
            val block = candidateBlock(lines, currentBlockStart, index)
            val header = block.firstOrNull()?.trim()
            val headerMatch = header?.let(::parseCandidateHeader)
            val title = headerMatch?.title ?: header
            val description =
                block
                    .drop(1)
                    .filterNot { it.trim().startsWith("$") }
                    .joinToString(" ") { it.trim() }
                    .replace(whitespace, " ")
                    .filterNot(Char::isControlCharacter)
                    .replace(whitespace, " ")
                    .trim()
                    .ifBlank { null }

            val kind = candidateKindFor(name)
            val fallbackDisplay = displayNameFor(name)
            val stable =
                title
                    ?.let { headerLine ->
                        lastParenthesizedValue(headerLine) { value ->
                            !value.startsWith("http", ignoreCase = true) && isValidSdkmanVersion(value.trim())
                        }
                    }?.takeUnless(String::containsControlCharacters)
                    ?.trim()
                    ?.takeIf(String::isNotBlank)
            val rawWebsite =
                headerMatch?.websiteUrl?.trimEnd('.')
                    ?: header?.let { urlPattern.find(it)?.value?.trimEnd(')', ',', ';', '.') }
            val website = rawWebsite?.takeIf(::isValidWebsiteUrl)
            val display =
                if (kind == CandidateKind.Jdk) {
                    "JDK"
                } else {
                    title
                        ?.substringBefore(" (")
                        ?.substringBefore(" https://")
                        ?.substringBefore(" http://")
                        ?.takeUnless(String::containsControlCharacters)
                        ?.trim()
                        ?.takeIf { it.length in 2..40 }
                        ?: fallbackDisplay
                }

            items +=
                CandidateCatalogItem(
                    name = name,
                    displayName = display,
                    stableVersion = stable,
                    description = description,
                    websiteUrl = website,
                    kind = kind,
                    isInstalled = name in installedNames,
                )
        }
        return items.distinctBy { it.name }.sortedWith(
            compareBy<CandidateCatalogItem> { it.kind != CandidateKind.Jdk }.thenBy { it.displayName },
        )
    }

    /**
     * Combines the structured `/versions/all` CSV response with locally installed versions to produce a
     * trusted [VersionParseReport] without fragile ASCII table screen-scraping.
     */
    fun buildStructuredVersionReport(
        remoteVersions: List<String>,
        localInstalledVersions: Set<String>,
        defaultVersion: String?,
        remoteComplete: Boolean = true,
    ): VersionParseReport {
        val validRemote = remoteVersions.filter(::isValidSdkmanVersion).distinct()
        val remoteSet = validRemote.toSet()
        val issues = mutableListOf<String>()
        if (!remoteComplete) {
            issues += "Remote version catalog was incomplete."
        }
        if (validRemote.isEmpty() && localInstalledVersions.isEmpty()) {
            issues += "No versions were returned by SDKMAN."
        }

        val combined = linkedMapOf<String, CandidateVersion>()
        validRemote.forEach { version ->
            combined[version] =
                CandidateVersion(
                    version = version,
                    isInstalled = version in localInstalledVersions,
                    isDefault = version == defaultVersion,
                    remoteAvailability = RemoteAvailability.Available,
                )
        }
        localInstalledVersions.forEach { localVersion ->
            if (localVersion !in remoteSet && isValidSdkmanVersion(localVersion)) {
                combined[localVersion] =
                    CandidateVersion(
                        version = localVersion,
                        isInstalled = true,
                        isDefault = localVersion == defaultVersion,
                        remoteAvailability =
                            if (remoteComplete && remoteSet.isNotEmpty()) {
                                RemoteAvailability.LocalOnly
                            } else {
                                RemoteAvailability.Unknown
                            },
                    )
            }
        }
        val confidence =
            if (issues.isEmpty() && remoteComplete && validRemote.isNotEmpty()) {
                VersionParseConfidence.Trusted
            } else {
                VersionParseConfidence.Degraded
            }
        return VersionParseReport(
            versions = combined.values.sortedWith(versionComparator()),
            confidence = confidence,
            issues = issues,
        )
    }

    /**
     * Parses the Java `/candidates/java/{platform}/versions/list` table when needed as a secondary source
     * or fallback, extracting version identifiers and validating structural completeness.
     */
    fun parseJavaVersionsList(raw: String): VersionParseReport {
        if (looksLikeHtml(raw)) {
            return VersionParseReport(
                versions = emptyList(),
                confidence = VersionParseConfidence.Degraded,
                issues = listOf("SDKMAN returned an HTML response instead of a Java version table."),
            )
        }
        val versions = linkedMapOf<String, CandidateVersion>()
        val rejectedRows = mutableListOf<String>()
        var headerIndex: Int? = null
        var useIndex: Int? = null
        var statusIndex: Int? = null
        var columnCount: Int? = null
        var sawBoundaryAfterRows = false

        raw.lines().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            if (structuralBoundary.matches(line)) {
                if (versions.isNotEmpty()) sawBoundaryAfterRows = true
                return@forEach
            }
            if (!line.contains('|')) return@forEach
            val cells = line.split('|').map { it.trim() }
            val lowerCells = cells.map { it.lowercase() }
            if (headerIndex == null && "identifier" in lowerCells) {
                headerIndex = lowerCells.indexOf("identifier")
                useIndex = lowerCells.indexOf("use").takeIf { it >= 0 }
                statusIndex = lowerCells.indexOf("status").takeIf { it >= 0 }
                columnCount = cells.size
                return@forEach
            }
            val idIdx = headerIndex ?: return@forEach
            if (columnCount != null && cells.size != columnCount) {
                rejectedRows += line.take(160)
                return@forEach
            }
            val identifier = cells.getOrNull(idIdx).orEmpty()
            if (!isValidSdkmanVersion(identifier)) {
                rejectedRows += line.take(160)
                return@forEach
            }
            val useCell = useIndex?.let(cells::getOrNull)?.lowercase().orEmpty()
            val statusCell = statusIndex?.let(cells::getOrNull)?.lowercase().orEmpty()
            val isLocalOnly = statusCell == "local only"
            val isDefault = useCell == ">>>" || useCell == "current"
            val isInstalled = isLocalOnly || statusCell == "installed" || statusCell == "local" || isDefault
            versions[identifier] =
                CandidateVersion(
                    version = identifier,
                    isInstalled = isInstalled,
                    isDefault = isDefault,
                    remoteAvailability = if (isLocalOnly) RemoteAvailability.LocalOnly else RemoteAvailability.Available,
                )
            sawBoundaryAfterRows = false
        }

        val issues =
            buildList {
                if (headerIndex == null) add("Java version table header was not recognized.")
                if (versions.isEmpty()) add("No Java version rows were recognized.")
                if (versions.isNotEmpty() && !sawBoundaryAfterRows) add("Java version table boundary was incomplete.")
                if (rejectedRows.isNotEmpty()) add("${rejectedRows.size} Java version row(s) were rejected.")
            }
        return VersionParseReport(
            versions = versions.values.sortedWith(versionComparator()),
            confidence = if (issues.isEmpty()) VersionParseConfidence.Trusted else VersionParseConfidence.Degraded,
            issues = issues,
            rejectedRows = rejectedRows,
        )
    }

    internal fun versionComparator(): Comparator<CandidateVersion> =
        Comparator { left, right ->
            val leftParts = left.version.split('.', '-', '+', '_')
            val rightParts = right.version.split('.', '-', '+', '_')
            val max = maxOf(leftParts.size, rightParts.size)
            for (index in 0 until max) {
                val leftPart = leftParts.getOrNull(index) ?: ""
                val rightPart = rightParts.getOrNull(index) ?: ""
                val leftDigits = numericPrefix.find(leftPart)?.groupValues?.get(1)
                val rightDigits = numericPrefix.find(rightPart)?.groupValues?.get(1)
                val numericComparison =
                    if (leftDigits != null && rightDigits != null) {
                        compareDigitStrings(rightDigits, leftDigits)
                    } else {
                        0
                    }
                val comparison =
                    if (numericComparison != 0) {
                        numericComparison
                    } else {
                        rightPart.compareTo(leftPart)
                    }
                if (comparison != 0) return@Comparator comparison
            }
            right.version.compareTo(left.version)
        }

    private fun compareDigitStrings(
        leftDigits: String,
        rightDigits: String,
    ): Int {
        val leftTrimmed = leftDigits.trimStart('0')
        val rightTrimmed = rightDigits.trimStart('0')
        val lengthCmp = leftTrimmed.length.compareTo(rightTrimmed.length)
        if (lengthCmp != 0) return lengthCmp
        return leftTrimmed.compareTo(rightTrimmed)
    }

    private fun candidateBlock(
        lines: List<String>,
        startIndex: Int,
        installLineIndex: Int,
    ): List<String> =
        lines
            .subList(startIndex, installLineIndex)
            .map { it.trimEnd() }
            .dropWhile { line ->
                val trimmed = line.trim()
                trimmed.isBlank() ||
                    trimmed.startsWith("=") ||
                    trimmed.startsWith("-") ||
                    trimmed.startsWith("q-") ||
                    trimmed.startsWith("j-") ||
                    trimmed.startsWith("k-")
            }.dropLastWhile { it.trim().isBlank() }

    private fun lastParenthesizedValue(
        line: String,
        accept: (String) -> Boolean,
    ): String? {
        var from = 0
        var lastMatch: String? = null
        while (true) {
            val open = line.indexOf('(', from)
            if (open < 0) return lastMatch
            val close = line.indexOf(')', open + 1)
            if (close < 0) return lastMatch
            val value = line.substring(open + 1, close)
            if (value.isNotEmpty() && accept(value)) {
                lastMatch = value
            }
            from = close + 1
        }
    }

    private fun parseCandidateHeader(line: String): ParsedCandidateHeader? {
        val urlMatch = urlPattern.find(line) ?: return null
        val title = line.substring(0, urlMatch.range.first).trim()
        if (title.isEmpty()) return null
        val website = urlMatch.value.trimEnd(')', ',', ';', '.')
        return ParsedCandidateHeader(title = title, websiteUrl = website)
    }

    internal fun isValidWebsiteUrl(raw: String): Boolean {
        if (raw.containsControlCharacters() || raw.length > MAX_URL_LENGTH) return false
        return try {
            val uri = URI(raw)
            val scheme = uri.scheme?.lowercase()
            (scheme == "https" || scheme == "http") &&
                !uri.host.isNullOrBlank() &&
                uri.rawUserInfo == null
        } catch (_: Exception) {
            false
        }
    }

    private fun looksLikeHtml(text: String): Boolean {
        val lower = text.lowercase()
        return "<!doctype" in lower ||
            "<html" in lower ||
            "<head" in lower ||
            "<body" in lower ||
            "<script" in lower ||
            "<meta" in lower ||
            "<title" in lower
    }

    private data class ParsedCandidateHeader(
        val title: String,
        val websiteUrl: String,
    )

    private const val MAX_URL_LENGTH = 512
}
