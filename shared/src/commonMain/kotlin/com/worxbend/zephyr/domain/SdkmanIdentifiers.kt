package com.worxbend.zephyr.domain

private val CANDIDATE_NAME_PATTERN = Regex("[a-z0-9][a-z0-9-]*")
private val VERSION_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._+-]*")
private const val MAX_CANDIDATE_NAME_LENGTH = 128
private const val MAX_VERSION_LENGTH = 256

internal fun isValidSdkmanCandidateName(value: String): Boolean =
    value.length <= MAX_CANDIDATE_NAME_LENGTH && value.matches(CANDIDATE_NAME_PATTERN)

internal fun isValidSdkmanVersion(value: String): Boolean =
    value.length <= MAX_VERSION_LENGTH &&
        !value.equals("current", ignoreCase = true) &&
        ".." !in value &&
        !value.endsWith('.') &&
        value.matches(VERSION_PATTERN)

internal fun Char.isControlCharacter(): Boolean = code < 0x20 || code == 0x7F || code in 0x80..0x9F

internal fun String.containsControlCharacters(): Boolean = any(Char::isControlCharacter)
