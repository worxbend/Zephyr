package com.worxbend.zephyr

import com.worxbend.zephyr.data.isValidHttpsUrl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReleaseNotesTest {
    @Test
    fun knownUpdateTargetsResolveOnlyToHttpsUrls() {
        val urls =
            listOf(
                releaseNotesUrl("gradle", "8.14"),
                releaseNotesUrl("java", "21.0.7-tem"),
                releaseNotesUrl("java", "21.0.7-zulu"),
                releaseNotesUrl("java", "21.0.7-amzn"),
                releaseNotesUrl("java", "21.0.7-graal"),
                releaseNotesUrl("java", "21.0.7-librca"),
                releaseNotesUrl("java", "21.0.7-ms"),
                releaseNotesUrl("java", "21.0.7-oracle"),
                releaseNotesUrl("kotlin", "2.2.0"),
            )
        assertTrue(urls.all { it != null && isValidHttpsUrl(it) })
        assertEquals("https://docs.gradle.org/8.14/release-notes.html", urls.first())
    }

    @Test
    fun validatorRejectsUnsafeOrAmbiguousUrls() {
        assertFalse(isValidHttpsUrl("http://example.com/releases"))
        assertFalse(isValidHttpsUrl("https://user@example.com/releases"))
        assertFalse(isValidHttpsUrl("https://example.com/\ncommand"))
        assertFalse(isValidHttpsUrl("https://example.com/\u007Fcommand"))
        assertNull(releaseNotesUrl("gradle", "bad/version"))
        assertNull(releaseNotesUrl("unknown", "1.0"))
    }

    @Test
    fun httpsUrlValidatorEnforcesLengthAuthorityWhitespaceAndControlBoundaries() {
        val base = "https://example.com/"
        val exactMaxLength = base + "a".repeat(2_048 - base.length)
        val overMaxLength = exactMaxLength + "a"
        assertEquals(2_048, exactMaxLength.length)
        assertEquals(2_049, overMaxLength.length)
        assertTrue(isValidHttpsUrl(exactMaxLength))
        assertTrue(isValidHttpsUrl("https://example.com"))
        assertFalse(isValidHttpsUrl(overMaxLength))
        assertFalse(isValidHttpsUrl(""))

        for (invalid in listOf(
            "https://example.com:443/releases",
            "https://example.com:8443",
            "https://example.com/release notes",
            "https://example.com/\tnotes",
            " https://example.com/",
            "https://example.com/ ",
            "https://localhost/releases",
            "https://intranet",
            "https://",
            "https:///path",
            "https://.example.com/",
            "https://example.com./",
            "https://example.com/\u0080path",
            "https://example.com/\u0085path",
            "https://example.com/\u009Fpath",
        )) {
            assertFalse(isValidHttpsUrl(invalid), "Expected rejection for: $invalid")
        }
    }
}
