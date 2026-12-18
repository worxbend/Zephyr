package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.domain.CandidateCatalogItem
import com.worxbend.zephyr.domain.CandidateKind
import com.worxbend.zephyr.domain.CandidateVersion
import com.worxbend.zephyr.domain.RemoteAvailability
import com.worxbend.zephyr.domain.candidateKindFor
import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.domain.displayNameFor
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion

object SdkmanListParser {
    private val installLine = Regex("""^\s*\$\s+sdk\s+install\s+([a-zA-Z0-9._-]+)\s*$""")
    private val url = Regex("""https?://\S+""")

    fun parseCatalog(
        output: String,
        installedNames: Set<String>,
    ): List<CandidateCatalogItem> {
        val lines = output.lines()
        val items = mutableListOf<CandidateCatalogItem>()
        var blockStart = 0
        for (index in lines.indices) {
            val line = lines[index]
            if (line.trim().startsWith("---")) {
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
                    .ifBlank { null }

            val kind = candidateKindFor(name)
            val fallbackDisplay = displayNameFor(name)
            val stable =
                title
                    ?.let { line ->
                        firstParenthesizedValue(line) { value -> value.any(Char::isDigit) && !value.startsWith("http") }
                    }?.takeUnless(String::containsControlCharacters)
                    ?.trim()
                    ?.takeIf(String::isNotBlank)
            val rawWebsite =
                headerMatch?.websiteUrl?.trimEnd('.')
                    ?: header?.let { url.find(it)?.value?.trimEnd(')', ',', ';', '.') }
            val website = rawWebsite?.takeIf(::isValidCachedWebsiteUrl)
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

    /**
     * Returns the first non-empty `(...)` body (up to the first following `)`) that [accept]s, scanning [line] once.
     * Stops at the first `(` that has no later `)`, since no later pair can close either.
     */
    private fun firstParenthesizedValue(
        line: String,
        accept: (String) -> Boolean,
    ): String? {
        var from = 0
        while (true) {
            val open = line.indexOf('(', from)
            if (open < 0) return null
            val close = line.indexOf(')', open + 1)
            if (close < 0) return null
            val value = line.substring(open + 1, close)
            if (value.isNotEmpty() && accept(value)) return value
            from = close + 1
        }
    }

    fun parseVersions(output: String): List<CandidateVersion> = parseVersionsReport(output).versions

    fun parseVersionsReport(
        output: String,
        outputTruncated: Boolean = false,
    ): VersionParseReport {
        val versions = mutableMapOf<String, CandidateVersion>()
        val duplicateVersions = mutableSetOf<String>()
        val rejectedRows = mutableListOf<String>()
        val unrecognizedLines = mutableListOf<String>()
        var hasVersionSection = false
        var hasPipeHeader = false
        var hasMissingPipeStatusColumn = false
        var hasPipeRowWithoutHeader = false
        var hasLooseRows = false
        var pipeHeaderLayout: PipeHeaderLayout? = null
        var hasLooseLegend = false
        var hasOfflineBanner = false
        var structuralBoundaries = 0
        var hasTrailingStructuralBoundary = false
        output.lines().forEach { raw ->
            val line = raw.trim()
            if (line.isBlank()) {
                return@forEach
            }
            if (isOfflineBannerLine(line)) {
                hasOfflineBanner = true
                return@forEach
            }
            if (isVersionSectionHeader(line)) {
                hasVersionSection = true
                return@forEach
            }
            if (isStructuralBoundary(line)) {
                structuralBoundaries += 1
                if (versions.isNotEmpty()) {
                    hasTrailingStructuralBoundary = true
                }
                return@forEach
            }
            if (isSeparatorLine(line)) {
                return@forEach
            }
            val parsedHeader = parsePipeHeader(line)
            if (parsedHeader != null) {
                hasPipeHeader = true
                if (parsedHeader.statusIndex == null) {
                    hasMissingPipeStatusColumn = true
                }
                pipeHeaderLayout = parsedHeader
                return@forEach
            }
            if (!hasPipeHeader && isLooseLegendLine(line)) {
                hasLooseLegend = true
                return@forEach
            }
            if (isVersionInstructionLine(line)) {
                return@forEach
            }
            if (line.contains('|')) {
                val parsed = parsePipeRow(line, pipeHeaderLayout)
                if (parsed != null) {
                    if (pipeHeaderLayout == null) {
                        hasPipeRowWithoutHeader = true
                    }
                    if (versions.put(parsed.version, parsed) != null) {
                        duplicateVersions += parsed.version
                    }
                    hasTrailingStructuralBoundary = false
                } else if (hasPipeHeader || looksLikeRejectedVersionRow(line, emptyList())) {
                    rejectedRows += line.take(MAX_REJECTED_ROW_LENGTH)
                } else {
                    unrecognizedLines += line.take(MAX_REJECTED_ROW_LENGTH)
                }
            } else if (hasPipeHeader) {
                if (looksLikeRejectedVersionRow(line, emptyList())) {
                    rejectedRows += line.take(MAX_REJECTED_ROW_LENGTH)
                } else {
                    unrecognizedLines += line.take(MAX_REJECTED_ROW_LENGTH)
                }
            } else {
                val loose = parseLooseRow(line)
                if (loose.hasUnrecognizedTokens || looksLikeRejectedVersionRow(line, loose.versions)) {
                    if (loose.versions.isNotEmpty() || looksLikeRejectedVersionRow(line, loose.versions)) {
                        rejectedRows += line.take(MAX_REJECTED_ROW_LENGTH)
                    } else {
                        unrecognizedLines += line.take(MAX_REJECTED_ROW_LENGTH)
                    }
                }
                if (loose.versions.isNotEmpty()) {
                    hasLooseRows = true
                    loose.versions.forEach { version ->
                        if (versions.put(version.version, version) != null) {
                            duplicateVersions += version.version
                        }
                    }
                    hasTrailingStructuralBoundary = false
                }
            }
        }
        val issues =
            buildList {
                if (outputTruncated) add("SDKMAN output was truncated.")
                if (hasOfflineBanner) add("SDKMAN reported offline or degraded connectivity.")
                if (!hasVersionSection) add("Version section header was not recognized.")
                if (!hasPipeHeader && !hasLooseLegend) add("Version table structure was not recognized.")
                if (hasMissingPipeStatusColumn) add("Version table header is missing a recognized Status column.")
                if (hasPipeRowWithoutHeader) add("Pipe-delimited version row appeared without a recognized table header.")
                if (hasPipeHeader && hasLooseRows) add("Mixed pipe-table and loose-grid version rows appeared in version output.")
                if (duplicateVersions.isNotEmpty()) add("Duplicate version identifier(s) appeared in version output.")
                if (structuralBoundaries < MIN_STRUCTURAL_BOUNDARIES || (versions.isNotEmpty() && !hasTrailingStructuralBoundary)) {
                    add("Version table boundary was incomplete.")
                }
                if (versions.isEmpty()) add("No version rows were recognized.")
                if (rejectedRows.isNotEmpty()) add("${rejectedRows.size} version-like row(s) were not recognized.")
                if (unrecognizedLines.isNotEmpty()) add("${unrecognizedLines.size} unrecognized prose line(s) appeared in version output.")
            }
        return VersionParseReport(
            versions = versions.values.sortedWith(versionComparator()),
            confidence = if (issues.isEmpty()) VersionParseConfidence.Trusted else VersionParseConfidence.Degraded,
            issues = issues,
            rejectedRows = rejectedRows,
        )
    }

    private fun parsePipeRow(
        line: String,
        layout: PipeHeaderLayout?,
    ): CandidateVersion? {
        if (!line.contains('|')) return null
        val cells = line.split('|').map { it.trim() }
        if (cells.size < 2) return null
        if (layout != null && cells.size != layout.columnCount) return null
        val resolvedIndex = layout?.identifierIndex ?: cells.lastIndex
        val identifier = cells.getOrNull(resolvedIndex) ?: return null
        if (!isValidPipeIdentifier(identifier)) return null
        val normalizedUse =
            layout
                ?.useIndex
                ?.let(cells::getOrNull)
                ?.let(::normalizeMarkerCell)
                .orEmpty()
        val normalizedStatus =
            layout
                ?.statusIndex
                ?.let(cells::getOrNull)
                ?.let(::normalizeMarkerCell)
                .orEmpty()
        val isLocalOnly = normalizedStatus == "local only"
        val isInstalled = isLocalOnly || normalizedStatus == "installed" || normalizedStatus == "local"
        val isDefault = normalizedUse == ">>>" || normalizedUse == "current"
        return CandidateVersion(
            version = identifier,
            isInstalled = isInstalled,
            isDefault = isDefault,
            remoteAvailability =
                if (isLocalOnly) {
                    RemoteAvailability.LocalOnly
                } else {
                    RemoteAvailability.Available
                },
        )
    }

    private fun parseLooseRow(line: String): LooseRowParseResult {
        if (line.contains("|")) return LooseRowParseResult(emptyList(), hasUnrecognizedTokens = false)
        val tokens = line.split(whitespace).filter { it.isNotBlank() }
        val versions = mutableListOf<CandidateVersion>()
        var nextIsInstalled = false
        var nextIsDefault = false
        var nextIsLocalOnly = false
        var hasUnrecognizedTokens = false

        tokens.forEach { token ->
            when (token) {
                "*" -> {
                    nextIsInstalled = true
                }

                ">" -> {
                    nextIsDefault = true
                }

                "+" -> {
                    nextIsInstalled = true
                    nextIsLocalOnly = true
                }

                else -> {
                    if (isLooseVersionToken(token)) {
                        versions +=
                            CandidateVersion(
                                version = token,
                                isInstalled = nextIsInstalled,
                                isDefault = nextIsDefault,
                                remoteAvailability =
                                    if (nextIsLocalOnly) {
                                        RemoteAvailability.LocalOnly
                                    } else {
                                        RemoteAvailability.Available
                                    },
                            )
                    } else {
                        hasUnrecognizedTokens = true
                    }
                    nextIsInstalled = false
                    nextIsDefault = false
                    nextIsLocalOnly = false
                }
            }
        }

        if (nextIsInstalled || nextIsDefault || nextIsLocalOnly) {
            hasUnrecognizedTokens = true
        }

        return LooseRowParseResult(
            versions = versions,
            hasUnrecognizedTokens = hasUnrecognizedTokens,
        )
    }

    private fun isVersionInstructionLine(line: String): Boolean {
        val lowered = line.lowercase()
        return lowered.startsWith("omit identifier") ||
            lowered.startsWith("use tab") ||
            lowered.startsWith("or install") ||
            lowered.startsWith("hit q") ||
            lowered.startsWith("$")
    }

    private fun isOfflineBannerLine(line: String): Boolean {
        val lowered = line.lowercase()
        return "offline:" in lowered ||
            "internet not reachable" in lowered ||
            "offline mode" in lowered ||
            "only showing installed" in lowered
    }

    /**
     * Recognizes `available <name>... versions [for <platform>...]` (case-insensitive, whitespace-separated)
     * with a token scan instead of a backtracking regex, so long hostile lines cannot overflow the stack.
     */
    private fun isVersionSectionHeader(line: String): Boolean {
        if (line.length > MAX_VERSION_SECTION_HEADER_LENGTH) return false
        val tokens = line.split(*asciiWhitespaceChars).filter(String::isNotEmpty)
        if (tokens.isEmpty() || !tokens[0].equals("available", ignoreCase = true)) return false
        return (2..tokens.lastIndex).any { versionsIndex -> isVersionSectionHeaderSplitAt(tokens, versionsIndex) }
    }

    private fun isVersionSectionHeaderSplitAt(
        tokens: List<String>,
        versionsIndex: Int,
    ): Boolean =
        tokens[versionsIndex].equals("versions", ignoreCase = true) &&
            (1 until versionsIndex).all { index -> tokens[index].isSectionHeaderToken(allowSlash = false) } &&
            hasSectionHeaderPlatformSuffix(tokens, platformStart = versionsIndex + 1)

    private fun hasSectionHeaderPlatformSuffix(
        tokens: List<String>,
        platformStart: Int,
    ): Boolean =
        platformStart > tokens.lastIndex ||
            (
                tokens[platformStart].equals("for", ignoreCase = true) &&
                    platformStart < tokens.lastIndex &&
                    (platformStart + 1..tokens.lastIndex).all { index -> tokens[index].isSectionHeaderToken(allowSlash = true) }
            )

    private fun String.isSectionHeaderToken(allowSlash: Boolean): Boolean =
        all { char -> char.isSectionHeaderTokenChar() || (allowSlash && char == '/') }

    // `[a-z0-9._-]` under regex IGNORE_CASE, whose Unicode case folding also admits U+017F and U+212A.
    private fun Char.isSectionHeaderTokenChar(): Boolean =
        uppercaseChar().lowercaseChar() in 'a'..'z' || this in '0'..'9' || this == '.' || this == '_' || this == '-'

    private fun isSeparatorLine(line: String): Boolean = line.all { it == '=' } || line.all { it == '-' }

    private fun parsePipeHeader(line: String): PipeHeaderLayout? {
        if (!line.contains('|')) return null
        val cells = line.split('|').map { it.trim().lowercase() }
        if ("version" !in cells) return null
        val identifierIndex = cells.indexOf("identifier").takeIf { it >= 0 } ?: return null
        return PipeHeaderLayout(
            columnCount = cells.size,
            identifierIndex = identifierIndex,
            useIndex = cells.indexOf("use").takeIf { it >= 0 },
            statusIndex = cells.indexOf("status").takeIf { it >= 0 },
        )
    }

    private fun isStructuralBoundary(line: String): Boolean = line.length >= MIN_STRUCTURAL_SEPARATOR_LENGTH && line.all { it == '=' }

    private fun normalizeMarkerCell(value: String): String =
        value
            .trim()
            .replace(whitespace, " ")
            .lowercase()

    private fun parseCandidateHeader(header: String): ParsedCandidateHeader? {
        val trimmed = header.trim()
        if (trimmed.isEmpty()) return null
        var urlStart = trimmed.length
        while (urlStart > 0 && !trimmed[urlStart - 1].isWhitespace()) {
            urlStart -= 1
        }
        val candidateUrl = trimmed.substring(urlStart)
        val hasValidScheme =
            (candidateUrl.startsWith("https://") && candidateUrl.length > "https://".length) ||
                (candidateUrl.startsWith("http://") && candidateUrl.length > "http://".length)
        if (!hasValidScheme) return null
        var titleEnd = urlStart
        while (titleEnd > 0 && trimmed[titleEnd - 1].isWhitespace()) {
            titleEnd -= 1
        }
        if (urlStart - titleEnd < 2 || titleEnd == 0) return null
        return ParsedCandidateHeader(
            title = trimmed.substring(0, titleEnd),
            websiteUrl = candidateUrl,
        )
    }

    private fun isValidPipeIdentifier(value: String): Boolean =
        isValidSdkmanVersion(value) &&
            value.any(Char::isDigit) &&
            value.lowercase() !in nonVersionTokens

    private data class PipeHeaderLayout(
        val columnCount: Int,
        val identifierIndex: Int,
        val useIndex: Int?,
        val statusIndex: Int?,
    )

    private data class ParsedCandidateHeader(
        val title: String,
        val websiteUrl: String,
    )

    private data class LooseRowParseResult(
        val versions: List<CandidateVersion>,
        val hasUnrecognizedTokens: Boolean,
    )

    private val whitespace = Regex("""\s+""")

    // The ASCII whitespace set matched by java.util.regex `\s`.
    private val asciiWhitespaceChars = charArrayOf(' ', '\t', '\n', '\u000B', '\u000C', '\r')

    private fun isLooseLegendLine(line: String): Boolean {
        val lowered = line.lowercase()
        return lowered.startsWith("+ -") ||
            lowered.startsWith("* -") ||
            lowered.startsWith("> -")
    }

    private fun looksLikeRejectedVersionRow(
        line: String,
        parsed: List<CandidateVersion>,
    ): Boolean {
        if (parsed.isNotEmpty() || !line.any(Char::isDigit)) return false
        return line.contains('|') ||
            line.firstOrNull()?.let { it.isDigit() || it in setOf('+', '*', '>') } == true
    }

    private fun isLooseVersionToken(token: String): Boolean {
        val normalized = token.trim()
        val lowered = normalized.lowercase()
        return isValidSdkmanVersion(normalized) &&
            normalized.any(Char::isDigit) &&
            lowered !in nonVersionTokens &&
            normalized.firstOrNull()?.isDigit() == true &&
            !lowered.endsWith("bit")
    }

    private val nonVersionTokens =
        setOf(
            "vendor",
            "use",
            "version",
            "dist",
            "status",
            "identifier",
            "linux",
            "64bit",
            "32bit",
        )

    private const val MIN_STRUCTURAL_SEPARATOR_LENGTH = 8
    private const val MIN_STRUCTURAL_BOUNDARIES = 2
    private const val MAX_REJECTED_ROW_LENGTH = 160
    private const val MAX_VERSION_SECTION_HEADER_LENGTH = 256
}

enum class VersionParseConfidence {
    Trusted,
    Degraded,
}

data class VersionParseReport(
    val versions: List<CandidateVersion>,
    val confidence: VersionParseConfidence,
    val issues: List<String>,
    val rejectedRows: List<String>,
) {
    val isTrusted: Boolean
        get() = confidence == VersionParseConfidence.Trusted
}

fun versionComparator(): Comparator<CandidateVersion> =
    compareByDescending<CandidateVersion> { it.isDefault }
        .thenByDescending { it.isInstalled }
        .thenByDescending { semanticPrefix(it.version) }
        .thenBy { it.version }

private fun semanticPrefix(version: String): SemanticPrefix =
    SemanticPrefix(
        version
            .substringBefore('-')
            .split('.', '_')
            .mapNotNull(::normalizeNumericSegment),
    )

private fun normalizeNumericSegment(segment: String): String? {
    if (segment.isEmpty() || !segment.all { it in '0'..'9' }) return null
    val normalized = segment.trimStart('0')
    return normalized.ifEmpty { "0" }
}

private class SemanticPrefix(
    private val segments: List<String>,
) : Comparable<SemanticPrefix> {
    override fun compareTo(other: SemanticPrefix): Int {
        val sharedCount = minOf(segments.size, other.segments.size)
        for (index in 0 until sharedCount) {
            val comparison = compareNumericSegment(segments[index], other.segments[index])
            if (comparison != 0) return comparison
        }
        return segments.size.compareTo(other.segments.size)
    }
}

private fun compareNumericSegment(
    left: String,
    right: String,
): Int {
    val lengthComparison = left.length.compareTo(right.length)
    if (lengthComparison != 0) return lengthComparison
    return left.compareTo(right)
}
