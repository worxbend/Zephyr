package com.worxbend.zephyr

import com.worxbend.zephyr.domain.JavaVersion

internal enum class JavaVersionGrouping(
    val label: String,
) {
    None("None"),
    FeatureVersion("By Version"),
    Provider("By Provider"),
}

internal enum class JavaVersionStatusFilter(
    val label: String,
) {
    All("All"),
    Installed("Installed"),
    Available("Available"),
    LocalOnly("Local-only"),
}

internal enum class JavaVersionSort(
    val label: String,
) {
    Catalog("Catalog"),
    Version("Version"),
    Vendor("Vendor"),
}

private val NATURAL_VERSION_DESCENDING: Comparator<JavaVersion> =
    Comparator { left, right ->
        compareVersionIdentifiersNatural(right.identifier, left.identifier)
    }

private val VENDOR_THEN_NATURAL_VERSION_DESCENDING: Comparator<JavaVersion> =
    compareBy<JavaVersion, String?>(nullsLast(String.CASE_INSENSITIVE_ORDER)) { it.providerName }
        .then(NATURAL_VERSION_DESCENDING)

private fun JavaVersion.matchesQuery(query: String): Boolean =
    identifier.contains(query, ignoreCase = true) ||
        featureVersion.contains(query, ignoreCase = true) ||
        providerName.orEmpty().contains(query, ignoreCase = true)

internal fun List<JavaVersion>.filterByQuery(query: String): List<JavaVersion> =
    if (query.isBlank()) {
        this
    } else {
        filter { it.matchesQuery(query) }
    }

internal fun List<JavaVersion>.filterAndSort(
    query: String,
    status: JavaVersionStatusFilter,
    providerCode: String?,
    sort: JavaVersionSort,
): List<JavaVersion> {
    val hasQuery = query.isNotBlank()
    val filtered =
        filter { version ->
            val matchesStatus =
                when (status) {
                    JavaVersionStatusFilter.All -> true
                    JavaVersionStatusFilter.Installed -> version.isInstalled
                    JavaVersionStatusFilter.Available -> version.isRemoteAvailable
                    JavaVersionStatusFilter.LocalOnly -> version.isConfirmedLocalOnly
                }
            matchesStatus &&
                (providerCode == null || version.providerCode == providerCode) &&
                (!hasQuery || version.matchesQuery(query))
        }
    return when (sort) {
        JavaVersionSort.Catalog -> filtered
        JavaVersionSort.Version -> filtered.sortedWith(NATURAL_VERSION_DESCENDING)
        JavaVersionSort.Vendor -> filtered.sortedWith(VENDOR_THEN_NATURAL_VERSION_DESCENDING)
    }
}

internal fun List<JavaVersion>.groupBy(grouping: JavaVersionGrouping): Map<String, List<JavaVersion>> =
    when (grouping) {
        JavaVersionGrouping.None -> mapOf("" to this)
        JavaVersionGrouping.FeatureVersion -> groupBy { "JDK ${it.featureVersion}" }
        JavaVersionGrouping.Provider -> groupBy { it.providerName ?: "Other Providers" }
    }

internal fun compareVersionIdentifiersNatural(
    left: String,
    right: String,
): Int {
    var leftIndex = 0
    var rightIndex = 0
    while (leftIndex < left.length && rightIndex < right.length) {
        val leftDigit = left[leftIndex].isAsciiDigit()
        val rightDigit = right[rightIndex].isAsciiDigit()
        if (leftDigit && rightDigit) {
            var leftEnd = leftIndex
            while (leftEnd < left.length && left[leftEnd].isAsciiDigit()) leftEnd++
            var rightEnd = rightIndex
            while (rightEnd < right.length && right[rightEnd].isAsciiDigit()) rightEnd++
            val numericComparison = compareNumericRuns(left, leftIndex, leftEnd, right, rightIndex, rightEnd)
            if (numericComparison != 0) return numericComparison
            leftIndex = leftEnd
            rightIndex = rightEnd
        } else if (!leftDigit && !rightDigit) {
            var leftEnd = leftIndex
            while (leftEnd < left.length && !left[leftEnd].isAsciiDigit()) leftEnd++
            var rightEnd = rightIndex
            while (rightEnd < right.length && !right[rightEnd].isAsciiDigit()) rightEnd++
            val textComparison = compareTextRuns(left, leftIndex, leftEnd, right, rightIndex, rightEnd)
            if (textComparison != 0) return textComparison
            leftIndex = leftEnd
            rightIndex = rightEnd
        } else {
            return left[leftIndex].lowercaseChar().compareTo(right[rightIndex].lowercaseChar())
        }
    }
    if (leftIndex < left.length) return 1
    if (rightIndex < right.length) return -1
    val caseInsensitive = left.compareTo(right, ignoreCase = true)
    return if (caseInsensitive != 0) caseInsensitive else left.compareTo(right)
}

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'

private fun compareNumericRuns(
    left: String,
    leftStart: Int,
    leftEnd: Int,
    right: String,
    rightStart: Int,
    rightEnd: Int,
): Int {
    var leftSignificant = leftStart
    while (leftSignificant < leftEnd && left[leftSignificant] == '0') {
        leftSignificant++
    }
    var rightSignificant = rightStart
    while (rightSignificant < rightEnd && right[rightSignificant] == '0') {
        rightSignificant++
    }
    val lengthComparison = (leftEnd - leftSignificant).compareTo(rightEnd - rightSignificant)
    if (lengthComparison != 0) return lengthComparison
    var l = leftSignificant
    var r = rightSignificant
    while (l < leftEnd && r < rightEnd) {
        val digitComparison = left[l].compareTo(right[r])
        if (digitComparison != 0) return digitComparison
        l++
        r++
    }
    return 0
}

private fun compareTextRuns(
    left: String,
    leftStart: Int,
    leftEnd: Int,
    right: String,
    rightStart: Int,
    rightEnd: Int,
): Int {
    var l = leftStart
    var r = rightStart
    while (l < leftEnd && r < rightEnd) {
        val charComparison = left[l].lowercaseChar().compareTo(right[r].lowercaseChar())
        if (charComparison != 0) return charComparison
        l++
        r++
    }
    return (leftEnd - leftStart).compareTo(rightEnd - rightStart)
}
