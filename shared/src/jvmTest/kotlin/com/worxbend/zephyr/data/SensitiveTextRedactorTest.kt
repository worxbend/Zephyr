package com.worxbend.zephyr.data

import com.worxbend.zephyr.testScratchDirectory
import java.net.http.HttpHeaders
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal fun operationTestDirectory(prefix: String): Path = testScratchDirectory(prefix)

// Synthetic fixtures shared by direct, persisted-ledger, CSV and support-bundle regressions.
internal val sensitivePathBoundaryFixtures =
    listOf(
        "/srv/O'Reilly/customer-private/build",
        "/srv/O’Reilly/customer-private/build",
        "/srv/O' Reilly/customer-private folder/build",
        "\"/srv/O'Reilly/customer-private folder/build\"",
        "\"/srv/O'Reilly folder https://example.test/customer-private\"",
        "'/srv/O\"Reilly/customer-private folder/build'",
        "'/srv/O'Reilly/customer-private folder/build'",
        "'/srv/O' Reilly/customer-private folder/build'",
        "'/srv/customer-private O' Reilly'",
        """C:\Customers\O'Reilly\customer-private\build""",
        "C:/Customers/O'Reilly/customer-private/build",
        """\\server\O'Reilly\customer-private\build""",
        "\"C:/Customers/O'Reilly/customer-private folder/build\"",
        "file:///srv/O'Reilly/customer-private/build",
        "path:/srv/customer-private/project",
    )

class SensitiveTextRedactorTest {
    @Test
    fun redactsWholeConfiguredSubpathsAndExternalPlatformPaths() {
        val redactor = SensitiveTextRedactor(listOf("/home/fake", "C:\\Users\\fake"))
        val fixtures =
            listOf(
                "/home/fake/private-token/file",
                "/srv/private-token/file",
                "C:\\Customers\\private-token\\file",
                "C:/Customers/private-token/file",
                "\\\\server\\private-token\\file",
                "\"/srv/private-token folder/build\"",
                "\"C:\\private-token folder\\build\"",
                "/srv/customer private-token/build",
                "C:\\Customers\\customer private-token\\build",
                "file:///srv/private-token/build",
            )
        fixtures.forEach { path ->
            val text = redactor.redact("Failure at $path; retry.")
            assertFalse(text.contains("private-token"), text)
            assertTrue(text.contains("<redacted-path>"), text)
            assertTrue(text.contains("retry."), text)
            kotlin.test.assertEquals(text, redactor.redact(text))
        }
    }

    @Test
    fun redactsColonAdjacentUnixPathsWithoutRedactingUrls() {
        val redactor = SensitiveTextRedactor(emptyList())
        listOf("path:", "path=", "path: ", "(", "[").forEach { prefix ->
            kotlin.test.assertEquals(
                "Failure $prefix<redacted-path>; retry.",
                redactor.redact("Failure $prefix/srv/customer-private/project; retry."),
            )
        }
        val urls =
            listOf(
                "https://example.test/downloads/java",
                "http://example.test:8080/api/v1",
                "https://example.test/search?next=/public/project",
                "ssh://example.test/srv/public/project",
                "https://example.test/'/public/project'",
                "https://example.test/O'Reilly/downloads",
                "HTTPS://example.test/api?next=unix:/public/project",
            )
        urls.forEach { url ->
            kotlin.test.assertEquals("See $url; retry.", redactor.redact("See $url; retry."))
        }
        kotlin.test.assertEquals(
            "See https://example.test/docs;path:<redacted-path>; retry.",
            redactor.redact("See https://example.test/docs;path:/srv/O'Reilly/customer-private; retry."),
        )
        kotlin.test.assertEquals(
            "URL:https://example.test/docs; path:<redacted-path>; retry.",
            redactor.redact("URL:https://example.test/docs; path:/srv/customer-private; retry."),
        )
    }

    @Test
    fun redactsEmbeddedApostrophesWithoutLeavingFilenameSuffixes() {
        val redactor = SensitiveTextRedactor(emptyList())
        sensitivePathBoundaryFixtures.forEach { path ->
            val text = redactor.redact("Failure at $path; retry.")
            assertFalse(text.contains("customer-private"), "path=$path: $text")
            assertFalse(text.contains("Reilly"), "path=$path: $text")
            assertTrue(text.contains("<redacted-path>"), "path=$path: $text")
            assertTrue(text.endsWith("; retry."), "path=$path: $text")
            kotlin.test.assertEquals(text, redactor.redact(text))
        }
    }

    @Test
    fun preservesQuotedPathDelimitersAndAdjacentProse() {
        val redactor = SensitiveTextRedactor(emptyList())
        listOf('"', '\'').forEach { quote ->
            listOf("/srv/customer-private folder/build", """C:\Customers\customer-private folder\build""").forEach { path ->
                kotlin.test.assertEquals(
                    "Failure at $quote<redacted-path>$quote; retry.",
                    redactor.redact("Failure at $quote$path$quote; retry."),
                )
            }
        }
        kotlin.test.assertEquals(
            "Compare '<redacted-path>' and '<redacted-path>'; retry.",
            redactor.redact("Compare '/srv/customer-private folder' and '/srv/other-private folder'; retry."),
        )
        kotlin.test.assertEquals(
            "Failure at \"<redacted-path>\"; retry.",
            redactor.redact("Failure at \"/srv/O'Reilly/customer-private folder/build\"; retry."),
        )
    }

    @Test
    fun redactsConfiguredSubpathsWithEmbeddedApostrophes() {
        val redactor = SensitiveTextRedactor(listOf("synthetic-worktree"))
        listOf("O'Reilly", "O' Reilly", "O’Reilly").forEach { name ->
            kotlin.test.assertEquals(
                "Failure at <redacted-path>; retry.",
                redactor.redact("Failure at synthetic-worktree/$name/customer-private/build; retry."),
            )
        }
    }

    @Test
    fun leavesOrdinaryCommandIdentifiersAndProseIntact() {
        val text = "Install java 21-tem; SDKMAN 5.20; success 1/2."
        kotlin.test.assertEquals(text, SensitiveTextRedactor(emptyList()).redact(text))
    }

    @Test
    fun redactsUrlCredentialsAndAuthorizationHeadersWhilePreservingCredentialFreeUrls() {
        val redactor = SensitiveTextRedactor(emptyList())
        val withCredentials =
            "Proxy http://build%20user:p%40ss%20word@proxy.example.com:8443/path and https://token@api.example.com/v1"
        val redactedUrls = redactor.redact(withCredentials)
        kotlin.test.assertEquals(
            "Proxy http://<redacted-credentials>@proxy.example.com:8443/path and https://<redacted-credentials>@api.example.com/v1",
            redactedUrls,
        )
        kotlin.test.assertEquals(redactedUrls, redactor.redact(redactedUrls))

        val credentialFreeWithAtInPathAndQuery =
            "See https://example.test/users/alice@example.com/profile?contact=bob@example.com#tag@1"
        kotlin.test.assertEquals(
            credentialFreeWithAtInPathAndQuery,
            redactor.redact(credentialFreeWithAtInPathAndQuery),
        )

        val headers =
            "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.secret\n" +
                "Proxy-Authorization: Basic dXNlcjpwYXNz\n" +
                "Host: proxy.example.com"
        val redactedHeaders = redactor.redact(headers)
        kotlin.test.assertEquals(
            "Authorization: <redacted-credentials>\n" +
                "Proxy-Authorization: <redacted-credentials>\n" +
                "Host: proxy.example.com",
            redactedHeaders,
        )
        kotlin.test.assertEquals(redactedHeaders, redactor.redact(redactedHeaders))
    }

    @Test
    fun redactsNestedUrlCredentialsAndUnencodedUserinfoDelimiters() {
        val redactor = SensitiveTextRedactor(emptyList())

        val nestedRedirect =
            "Redirect https://proxy.example.com/auth?next=https://alice:top-secret@internal.example.com:8443/v1"
        val redactedNested = redactor.redact(nestedRedirect)
        kotlin.test.assertEquals(
            "Redirect https://proxy.example.com/auth?next=https://<redacted-credentials>@internal.example.com:8443/v1",
            redactedNested,
        )
        kotlin.test.assertEquals(redactedNested, redactor.redact(redactedNested))

        val outerAndMultipleNested =
            "Chain https://u1:p1@outer.test/go?next=http://u2:p2@inner.test/api&fallback=https://u3:p3@backup.test&contact=bob@example.com"
        val redactedChain = redactor.redact(outerAndMultipleNested)
        kotlin.test.assertEquals(
            "Chain https://<redacted-credentials>@outer.test/go" +
                "?next=http://<redacted-credentials>@inner.test/api" +
                "&fallback=https://<redacted-credentials>@backup.test" +
                "&contact=bob@example.com",
            redactedChain,
        )
        kotlin.test.assertEquals(redactedChain, redactor.redact(redactedChain))

        val cleanNestedWithTrailingEmail =
            "See https://outer.test/go?next=https://clean.example.test&contact=bob@example.com"
        kotlin.test.assertEquals(cleanNestedWithTrailingEmail, redactor.redact(cleanNestedWithTrailingEmail))

        val delimiterCases =
            listOf(
                "http://alice:p;ssword@proxy.example.com:8080/path" to "http://<redacted-credentials>@proxy.example.com:8080/path",
                "http://alice:p,ss|w)rd@proxy.example.com:8080/path" to "http://<redacted-credentials>@proxy.example.com:8080/path",
                "https://alice:p]s}s<w>\"d@proxy.example.com/api" to "https://<redacted-credentials>@proxy.example.com/api",
                "http://alice:p@ss;1@proxy.example.com/path" to "http://<redacted-credentials>@proxy.example.com/path",
                "https://outer.test/go?next=https://alice:p;ss@inner.test/v1" to
                    "https://outer.test/go?next=https://<redacted-credentials>@inner.test/v1",
            )
        delimiterCases.forEach { (input, expected) ->
            val actual = redactor.redact("Failed via $input today")
            kotlin.test.assertEquals("Failed via $expected today", actual, "input=$input")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun handlesUnclosedQuotedApostropheInputsInLinearTime() {
        val redactor = SensitiveTextRedactor(emptyList())
        val adversarialInputs =
            listOf(
                "\"/srv/" + "O'Reilly/".repeat(5_000),
                "'/srv/" + "O'Reilly/".repeat(5_000),
                "'/srv/" + "a' ".repeat(5_000) + "unclosed",
                "'/srv/" + "'/srv/".repeat(5_000),
            )
        // Warm up regex/scanner once before measuring.
        redactor.redact("\"/srv/O'Reilly/warmup")
        adversarialInputs.forEach { input ->
            val started = System.nanoTime()
            val redacted = redactor.redact(input)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMillis < 10_000L, "Redaction took ${elapsedMillis}ms for input length ${input.length}")
            assertFalse(redacted.contains("Reilly"), redacted)
            assertTrue(redacted.contains("<redacted-path>"), redacted)
        }
    }

    @Test
    fun handlesManyClosedQuotedPathsAndRepeatedSchemeTokensLinearly() {
        val redactor = SensitiveTextRedactor(emptyList())

        val manyDoubleQuoted = List(5_000) { "\"/srv/item-$it/secret\"" }.joinToString(" ")
        val redactedDoubleQuoted = redactor.redact(manyDoubleQuoted)
        kotlin.test.assertEquals(
            List(5_000) { "\"<redacted-path>\"" }.joinToString(" "),
            redactedDoubleQuoted,
        )

        val manySingleQuoted = List(5_000) { "'/srv/item-$it/secret'" }.joinToString(" ")
        val redactedSingleQuoted = redactor.redact(manySingleQuoted)
        kotlin.test.assertEquals(
            List(5_000) { "'<redacted-path>'" }.joinToString(" "),
            redactedSingleQuoted,
        )

        val repeatedSchemesWithoutAt = "https://host.test/" + "https://segment/".repeat(5_000) + "end"
        kotlin.test.assertEquals(repeatedSchemesWithoutAt, redactor.redact(repeatedSchemesWithoutAt))

        val repeatedSchemesWithTrailingCredentials =
            "https://host.test/" + "https://segment/".repeat(5_000) + "?next=https://alice:top-secret@inner.test/v1"
        val redactedRepeatedSchemes = redactor.redact(repeatedSchemesWithTrailingCredentials)
        assertFalse(redactedRepeatedSchemes.contains("top-secret"))
        assertTrue(redactedRepeatedSchemes.endsWith("?next=https://<redacted-credentials>@inner.test/v1"))

        val multiLine =
            "\"/srv/unclosed-secret-line-1\n" +
                "\"/srv/closed-secret-line-2\" and '/srv/single-secret-line-2'\r\n" +
                "'/srv/closed-secret-line-3'"
        val redactedMultiLine = redactor.redact(multiLine)
        kotlin.test.assertEquals(
            "\"<redacted-path>\n" +
                "\"<redacted-path>\" and '<redacted-path>'\r\n" +
                "'<redacted-path>'",
            redactedMultiLine,
        )
    }

    @Test
    fun handlesAlternatingSchemeRunsLinearlyAndPreservesSchemesAfterPlus() {
        val redactor = SensitiveTextRedactor(emptyList())
        val alternatingAlpha = "a+".repeat(20_000)
        val alternatingDigits = "1+".repeat(20_000)
        val adversarialRuns =
            listOf(
                alternatingAlpha to alternatingAlpha,
                "$alternatingAlpha://" to "$alternatingAlpha:<redacted-path>",
                "$alternatingDigits://host" to "$alternatingDigits:<redacted-path>",
                "$alternatingAlpha://alice:secret@proxy.example.com/path" to
                    "$alternatingAlpha://<redacted-credentials>@proxy.example.com/path",
            )
        // Warm up scanner once before measuring.
        redactor.redact("a+a+warmup")
        adversarialRuns.forEach { (input, expected) ->
            val started = System.nanoTime()
            val redacted = redactor.redact(input)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMillis < 10_000L, "Redaction took ${elapsedMillis}ms for input length ${input.length}")
            kotlin.test.assertEquals(expected, redacted)
        }

        val plusPrefixedCases =
            listOf(
                "+https://alice:secret@proxy.example.com/path" to "+https://<redacted-credentials>@proxy.example.com/path",
                "1+https://alice:secret@proxy.example.com/path" to "1+https://<redacted-credentials>@proxy.example.com/path",
                "_a+https://alice:secret@proxy.example.com/path" to "_a+https://<redacted-credentials>@proxy.example.com/path",
                "git+https://alice:secret@proxy.example.com/repo" to "git+https://<redacted-credentials>@proxy.example.com/repo",
                "https://outer.test/go?next=+https://alice:secret@inner.test/v1" to
                    "https://outer.test/go?next=+https://<redacted-credentials>@inner.test/v1",
                "+https://example.test/'/public/project'" to "+https://example.test/'/public/project'",
                "+file:///srv/customer-private/file" to "+<redacted-path>",
            )
        plusPrefixedCases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun redactsEscapedDoubleQuotedPathsAndWindowsTrailingBackslashPathsIdempotently() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                """{"path": "/srv/customer-\"private\"/build", "ok": true}""" to
                    """{"path": "<redacted-path>", "ok": true}""",
                """{"path": "/srv/customer-\\\"private\\\"/build", "ok": true}""" to
                    """{"path": "<redacted-path>", "ok": true}""",
                """{"path": "/srv/customer-private\\", "ok": true}""" to
                    """{"path": "<redacted-path>", "ok": true}""",
                """{"path": "C:\\Users\\alice\\\"secret\\\"\\build", "ok": true}""" to
                    """{"path": "<redacted-path>", "ok": true}""",
                """Error at "C:\Users\alice\secret\"; retry.""" to
                    """Error at "<redacted-path>"; retry.""",
                """Error at "\\server\share\secret\"; retry.""" to
                    """Error at "<redacted-path>"; retry.""",
                """Error at "C:\Users\alice\secret\\"; retry.""" to
                    """Error at "<redacted-path>"; retry.""",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun redactsQuotedAndJsonAuthorizationHeadersIdempotently() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                """{"Authorization": "Bearer eyJ.secret", "Host": "proxy.example.com"}""" to
                    """{"Authorization": "<redacted-credentials>", "Host": "proxy.example.com"}""",
                """{"Proxy-Authorization":"Basic dXNlcjpwYXNz","Authorization":"Bearer tok\"en"}""" to
                    """{"Proxy-Authorization":"<redacted-credentials>","Authorization":"<redacted-credentials>"}""",
                """{'Authorization': 'Bearer secret-token', 'Proxy-Authorization': 'Basic dXNlcjpwYXNz', 'Host': 'proxy.example.com'}""" to
                    """{'Authorization': '<redacted-credentials>', 'Proxy-Authorization': '<redacted-credentials>', 'Host': 'proxy.example.com'}""",
                """{"Authorization": token123, "Host": "proxy.example.com"}""" to
                    """{"Authorization": <redacted-credentials>, "Host": "proxy.example.com"}""",
                """Authorization="Bearer secret-token", Host="proxy.example.com"""" to
                    """Authorization="<redacted-credentials>", Host="proxy.example.com"""",
                """{Authorization=Bearer secret-token, Host=proxy.example.com}""" to
                    """{Authorization=<redacted-credentials>, Host=proxy.example.com}""",
                """Authorization: Digest username="Mufasa", realm="testrealm", response="secret-hash"""" to
                    """Authorization: <redacted-credentials>""",
                """{"Authorization": "Bearer truncated-secret""" to
                    """{"Authorization": "<redacted-credentials>""",
                """{"X-Authorization": "visible-non-auth-header"}""" to
                    """{"X-Authorization": "visible-non-auth-header"}""",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun redactsSingleAndMultiValueBracketedAuthorizationHeadersIdempotently() {
        val redactor = SensitiveTextRedactor(emptyList())
        val singleValueHeaders =
            HttpHeaders
                .of(
                    mapOf(
                        "Proxy-Authorization" to listOf("Basic dXNlcjpwYXNz"),
                        "Host" to listOf("proxy.example.com"),
                    ),
                ) { _, _ -> true }
                .map()
                .toString()
        val multiValueHeaders =
            HttpHeaders
                .of(
                    mapOf(
                        "Authorization" to listOf("Bearer first-secret", "Bearer second-secret"),
                        "Proxy-Authorization" to listOf("Basic dXNlcjpwYXNz", "Basic b3RoZXI6c2VjcmV0"),
                        "Host" to listOf("proxy.example.com"),
                    ),
                ) { _, _ -> true }
                .map()
                .toString()

        val cases =
            listOf(
                singleValueHeaders to "{Host=[proxy.example.com], Proxy-Authorization=[<redacted-credentials>]}",
                multiValueHeaders to
                    "{Authorization=[<redacted-credentials>], Host=[proxy.example.com], Proxy-Authorization=[<redacted-credentials>]}",
                "{proxy-authorization=[Basic dXNlcjpwYXNz, Basic b3RoZXI6c2VjcmV0], host=[proxy.example.com]}" to
                    "{proxy-authorization=[<redacted-credentials>], host=[proxy.example.com]}",
                """{"Proxy-Authorization": ["Basic dXNlcjpwYXNz"], "Host": "proxy.example.com"}""" to
                    """{"Proxy-Authorization": [<redacted-credentials>], "Host": "proxy.example.com"}""",
                """{"Proxy-Authorization": ["Basic dXNlcjpwYXNz", "Basic b3RoZXI6c2VjcmV0"], "Host": "proxy.example.com"}""" to
                    """{"Proxy-Authorization": [<redacted-credentials>], "Host": "proxy.example.com"}""",
                """{"Authorization": ["Bearer sec]ret", "Bearer tok\"en"], "Host": "api.example.com"}""" to
                    """{"Authorization": [<redacted-credentials>], "Host": "api.example.com"}""",
                """{'Proxy-Authorization': ['Basic dXNlcjpwYXNz', 'Basic b3RoZXI6c2VjcmV0'], 'Host': 'proxy.example.com'}""" to
                    """{'Proxy-Authorization': [<redacted-credentials>], 'Host': 'proxy.example.com'}""",
                "Proxy-Authorization: [Basic dXNlcjpwYXNz, Basic b3RoZXI6c2VjcmV0]" to
                    "Proxy-Authorization: [<redacted-credentials>]",
                "{proxy-authorization=[Basic dXNlcjpwYXNz, Basic truncated-secret" to
                    "{proxy-authorization=[<redacted-credentials>",
                """{"Proxy-Authorization": ["Basic dXNlcjpwYXNz", "Basic truncated-secret""" to
                    """{"Proxy-Authorization": [<redacted-credentials>""",
                """{"Proxy-Authorization": ["Basic dXNlcjpwYXNz", "Basic truncated-secret]""" to
                    """{"Proxy-Authorization": [<redacted-credentials>""",
                """{"X-Authorization": ["visible-1", "visible-2"]}""" to
                    """{"X-Authorization": ["visible-1", "visible-2"]}""",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            assertFalse(actual.contains("dXNlcjpwYXNz"), "leaked first secret for $input: $actual")
            assertFalse(actual.contains("b3RoZXI6c2VjcmV0"), "leaked second secret for $input: $actual")
            assertFalse(actual.contains("truncated-secret"), "leaked truncated secret for $input: $actual")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun normalizesTrailingSlashesAndDropsDegenerateRootSensitivePaths() {
        val trailingSlashRedactor =
            SensitiveTextRedactor(
                listOf(
                    "synthetic-worktree/",
                    "another-worktree///",
                    "win-worktree\\",
                ),
            )
        val trailingCases =
            listOf(
                "Failure at synthetic-worktree; retry." to "Failure at <redacted-path>; retry.",
                "Failure at synthetic-worktree/sub/file; retry." to "Failure at <redacted-path>; retry.",
                "Failure at another-worktree; retry." to "Failure at <redacted-path>; retry.",
                "Failure at win-worktree; retry." to "Failure at <redacted-path>; retry.",
                """Failure at win-worktree\sub\file; retry.""" to "Failure at <redacted-path>; retry.",
            )
        trailingCases.forEach { (input, expected) ->
            val actual = trailingSlashRedactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            kotlin.test.assertEquals(actual, trailingSlashRedactor.redact(actual), "idempotency failed for $input")
        }

        val degenerateRootRedactor =
            SensitiveTextRedactor(
                listOf("/", "///", "\\", "\\\\", "C:", "C:\\", "C:/", "d:/"),
            )
        val preservedText = "See https://example.test/downloads/java; success 1/2; drive label ok."
        kotlin.test.assertEquals(preservedText, degenerateRootRedactor.redact(preservedText))
        kotlin.test.assertEquals(preservedText, degenerateRootRedactor.redact(degenerateRootRedactor.redact(preservedText)))
    }

    @Test
    fun redactsUnquotedColonAuthHeadersWithDigestQuotesAndDelimiterCharactersWithoutTruncating() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                """Authorization: Digest username="Mufasa", realm="test]realm", response="secret-hash"""" to
                    "Authorization: <redacted-credentials>",
                """Authorization: Digest username="Mufasa", realm="test)realm", response="secret-hash"""" to
                    "Authorization: <redacted-credentials>",
                """Authorization: Digest username="Mufasa", realm="test}realm", response="secret-hash"""" to
                    "Authorization: <redacted-credentials>",
                """Proxy-Authorization: Digest username="alice", realm="corp]proxy)gw}", response="deadbeef"""" to
                    "Proxy-Authorization: <redacted-credentials>",
                "Authorization: Bearer tok]en" to "Authorization: <redacted-credentials>",
                "Authorization: Bearer tok)en" to "Authorization: <redacted-credentials>",
                "Authorization: Bearer tok}en" to "Authorization: <redacted-credentials>",
                "Authorization: ]secret-token" to "Authorization: <redacted-credentials>",
                "Authorization: )secret-token" to "Authorization: <redacted-credentials>",
                "Authorization: }secret-token" to "Authorization: <redacted-credentials>",
                "Proxy-Authorization: ]secret)token}end" to "Proxy-Authorization: <redacted-credentials>",
                "Error (see details): Authorization: Bearer tok)en" to "Error (see details): Authorization: <redacted-credentials>",
                "{Authorization: Bearer secret-token}" to "{Authorization: <redacted-credentials>}",
                "(Authorization: Bearer secret-token)" to "(Authorization: <redacted-credentials>)",
                "[Authorization: Bearer secret-token]" to "[Authorization: <redacted-credentials>]",
                """{Authorization: Digest username="a}b", response="secret-hash"}""" to "{Authorization: <redacted-credentials>}",
                """(Authorization: Digest username="a)b", response="secret-hash")""" to "(Authorization: <redacted-credentials>)",
                """[Authorization: Digest username="a]b", response="secret-hash"]""" to "[Authorization: <redacted-credentials>]",
                "{Authorization: Bearer tok]en}" to "{Authorization: <redacted-credentials>}",
                "(Authorization: Bearer tok]en})" to "(Authorization: <redacted-credentials>)",
                "{Authorization: }" to "{Authorization: }",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            assertFalse(actual.contains("secret"), "leaked secret for $input: $actual")
            assertFalse(actual.contains("deadbeef"), "leaked digest for $input: $actual")
            assertFalse(actual.contains("tok]en"), "truncated token for $input: $actual")
            assertFalse(actual.contains("tok)en"), "truncated token for $input: $actual")
            assertFalse(actual.contains("tok}en"), "truncated token for $input: $actual")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun redactsNestedUrlCredentialsAcrossHyphenDotPlusAndUnderscoreBoundariesWhileExcludingFileScheme() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                "https://outer.test/go?next=foo_https://alice:secret@inner.test/v1" to
                    "https://outer.test/go?next=foo_https://<redacted-credentials>@inner.test/v1",
                "https://outer.test/go?next=foo_https://alice:p;ss@inner.test/v1" to
                    "https://outer.test/go?next=foo_https://<redacted-credentials>@inner.test/v1",
                "https://outer.test/go?next=1-https://alice:secret@inner.test/v1" to
                    "https://outer.test/go?next=1-https://<redacted-credentials>@inner.test/v1",
                "https://outer.test/go?next=1.https://alice:secret@inner.test/v1" to
                    "https://outer.test/go?next=1.https://<redacted-credentials>@inner.test/v1",
                "https://outer.test/go?next=-https://alice:secret@inner.test/v1" to
                    "https://outer.test/go?next=-https://<redacted-credentials>@inner.test/v1",
                "https://outer.test/go?next=.https://alice:secret@inner.test/v1" to
                    "https://outer.test/go?next=.https://<redacted-credentials>@inner.test/v1",
                "https://outer.test/go?next=_a-https://alice:secret@inner.test/v1" to
                    "https://outer.test/go?next=_a-https://<redacted-credentials>@inner.test/v1",
                "https://outer.test/go?next=_a.https://alice:secret@inner.test/v1" to
                    "https://outer.test/go?next=_a.https://<redacted-credentials>@inner.test/v1",
                "-https://alice:secret@proxy.example.com/path" to
                    "-https://<redacted-credentials>@proxy.example.com/path",
                "1-https://alice:secret@proxy.example.com/path" to
                    "1-https://<redacted-credentials>@proxy.example.com/path",
                "1.https://alice:secret@proxy.example.com/path" to
                    "1.https://<redacted-credentials>@proxy.example.com/path",
                "_a-https://alice:secret@proxy.example.com/path" to
                    "_a-https://<redacted-credentials>@proxy.example.com/path",
                "_a.https://alice:secret@proxy.example.com/path" to
                    "_a.https://<redacted-credentials>@proxy.example.com/path",
                "-file:///srv/customer-private/file" to "-<redacted-path>",
                ".file:///srv/customer-private/file" to ".<redacted-path>",
                "1-file:///srv/customer-private/file" to "1-<redacted-path>",
                "1.file:///srv/customer-private/file" to "1.<redacted-path>",
                "_a-file:///srv/customer-private/file" to "_a-<redacted-path>",
                "foo_file:///srv/customer-private/file" to "foo_<redacted-path>",
                "https://outer.test/go?next=foo_file://alice@inner.test/file" to
                    "https://outer.test/go?next=foo_file://alice@inner.test/file",
                "https://outer.test/go?next=1-file://alice@inner.test/file" to
                    "https://outer.test/go?next=1-file://alice@inner.test/file",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }

        // Verify linear-time scanning across long hyphen/dot delimiter runs.
        val longHyphen = "1-".repeat(20_000) + "://host"
        val longDot = "1.".repeat(20_000) + "://host"
        listOf(longHyphen, longDot).forEach { input ->
            val started = System.nanoTime()
            val redacted = redactor.redact(input)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMillis < 10_000L, "Redaction took ${elapsedMillis}ms for length ${input.length}")
            assertTrue(redacted.endsWith(":<redacted-path>"))
        }
    }

    @Test
    fun fallbackUrlRedactionPreservesAmpersandInUserinfoOutsideQueryAndSplitsInsideQuery() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                "http://alice:p;s&w@proxy.example.com:8080/path" to
                    "http://<redacted-credentials>@proxy.example.com:8080/path",
                "Failed? https://alice:a;b&c@proxy.example.com/api" to
                    "Failed? https://<redacted-credentials>@proxy.example.com/api",
                "https://outer.test/go?next=https://clean.example.test;x&contact=bob@example.com" to
                    "https://outer.test/go?next=https://clean.example.test;x&contact=bob@example.com",
                "https://outer.test/go?next=https://alice:p;s@inner.test/v1&contact=bob@example.com" to
                    "https://outer.test/go?next=https://<redacted-credentials>@inner.test/v1&contact=bob@example.com",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            assertFalse(actual.contains("p;s&w"), "leaked password for $input: $actual")
            assertFalse(actual.contains("a;b&c"), "leaked password for $input: $actual")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun delimitedAuthHeaderScanningRespectsQuotesEnclosingDelimitersAndMultiParameterSchemes() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                "Authorization=Bearer tok]en" to "Authorization=<redacted-credentials>",
                "Authorization=Bearer tok)en" to "Authorization=<redacted-credentials>",
                "Authorization=Bearer tok}en" to "Authorization=<redacted-credentials>",
                "Authorization=Bearer tok,secret" to "Authorization=<redacted-credentials>",
                "Authorization=Bearer tok;secret" to "Authorization=<redacted-credentials>",
                """Authorization=Digest username="Mufasa", realm="testrealm", response="secret-hash"""" to
                    "Authorization=<redacted-credentials>",
                """{Authorization=Digest username="Mufasa", realm="a}b", response="secret-hash"}""" to
                    "{Authorization=<redacted-credentials>}",
                """{"Authorization": Digest username="Mufasa", realm="test,realm", response="secret-hash"}""" to
                    """{"Authorization": <redacted-credentials>}""",
                """{Authorization=Bearer tok"a,b"c, Host=proxy.example.com}""" to
                    """{Authorization=<redacted-credentials>, Host=proxy.example.com}""",
                """{Authorization=Bearer tok]en, Host=proxy.example.com}""" to
                    """{Authorization=<redacted-credentials>, Host=proxy.example.com}""",
                """(Authorization=Bearer tok[1]2, Host=proxy.example.com)""" to
                    """(Authorization=<redacted-credentials>, Host=proxy.example.com)""",
                """{Authorization=Basic dXNlcjpwYXNz==, Host=proxy.example.com}""" to
                    """{Authorization=<redacted-credentials>, Host=proxy.example.com}""",
                "{Authorization=}" to "{Authorization=}",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            assertFalse(actual.contains("secret"), "leaked secret for $input: $actual")
            assertFalse(actual.contains("tok]en"), "truncated token for $input: $actual")
            assertFalse(actual.contains("tok)en"), "truncated token for $input: $actual")
            assertFalse(actual.contains("tok}en"), "truncated token for $input: $actual")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun redactsJsonEscapedDoubleQuotedPathsWithoutSwallowingTrailingProse() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                """\"/home/alice/secret.txt\" (HTTP 500)""" to
                    """\"<redacted-path>\" (HTTP 500)""",
                """{"error": "Failed to open \"/home/alice/secret.txt\" (HTTP 500)", "status": 500}""" to
                    """{"error": "Failed to open \"<redacted-path>\" (HTTP 500)", "status": 500}""",
                """{"error": "Failed to open \"/home/alice/my secret.txt\" (HTTP 500)", "status": 500}""" to
                    """{"error": "Failed to open \"<redacted-path>\" (HTTP 500)", "status": 500}""",
                """{"error": "Failed to open \"C:\\Users\\alice\\secret.txt\" (HTTP 500)", "status": 500}""" to
                    """{"error": "Failed to open \"<redacted-path>\" (HTTP 500)", "status": 500}""",
                """{"error": "Failed to open \"C:\\Users\\alice\\secret\\\" (HTTP 500)", "status": 500}""" to
                    """{"error": "Failed to open \"<redacted-path>\" (HTTP 500)", "status": 500}""",
                """{"error": "Unclosed \"/home/alice/secret.txt (HTTP 500)", "status": 500}""" to
                    """{"error": "Unclosed \"<redacted-path>)", "status": 500}""",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            assertFalse(actual.contains("alice"), "leaked username for $input: $actual")
            assertFalse(actual.contains("secret.txt"), "leaked filename for $input: $actual")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun redactsJsonEscapedAuthorizationHeadersIdempotently() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                """{\"Authorization\": \"Bearer eyJ.secret\", \"Host\": \"proxy.example.com\"}""" to
                    """{\"Authorization\": \"<redacted-credentials>\", \"Host\": \"proxy.example.com\"}""",
                """{\"Proxy-Authorization\":\"Basic dXNlcjpwYXNz\",\"Authorization\":\"Bearer tok\\\"en\"}""" to
                    """{\"Proxy-Authorization\":\"<redacted-credentials>\",\"Authorization\":\"<redacted-credentials>\"}""",
                """{"body": "{\"Authorization\": \"Bearer eyJ.secret\", \"Host\": \"proxy.example.com\"}"}""" to
                    """{"body": "{\"Authorization\": \"<redacted-credentials>\", \"Host\": \"proxy.example.com\"}"}""",
                """{"body": "{\"Authorization\": \"Bearer tok\\\\\"}", "ok": true}""" to
                    """{"body": "{\"Authorization\": \"<redacted-credentials>\"}", "ok": true}""",
                """{"body": "{\"Authorization\": \"Bearer truncated-secret", "Host": "proxy.example.com"}""" to
                    """{"body": "{\"Authorization\": \"<redacted-credentials>", "Host": "proxy.example.com"}""",
                """{\"Authorization\": \"Bearer truncated-eol""" to
                    """{\"Authorization\": \"<redacted-credentials>""",
                """{\"Authorization\": [\"Bearer sec]ret\", \"Bearer tok\\\"en\"], \"Host\": \"api.example.com\"}""" to
                    """{\"Authorization\": [<redacted-credentials>], \"Host\": \"api.example.com\"}""",
                """{\"Authorization\": token123, \"Host\": \"proxy.example.com\"}""" to
                    """{\"Authorization\": <redacted-credentials>, \"Host\": \"proxy.example.com\"}""",
                """{\"X-Authorization\": \"visible-non-auth-header\"}""" to
                    """{\"X-Authorization\": \"visible-non-auth-header\"}""",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            assertFalse(actual.contains("eyJ.secret"), "leaked secret for $input: $actual")
            assertFalse(actual.contains("dXNlcjpwYXNz"), "leaked basic auth for $input: $actual")
            assertFalse(actual.contains("truncated-secret"), "leaked truncated secret for $input: $actual")
            assertFalse(actual.contains("truncated-eol"), "leaked eol secret for $input: $actual")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }
    }

    @Test
    fun resetsUnclosedQuotesAcrossNewlinesTracksEscapedQuotesAndHandlesCustomMultiParamSchemesLinearly() {
        val redactor = SensitiveTextRedactor(emptyList())
        val cases =
            listOf(
                "note: \"unclosed\n{msg=\"a}b\", Authorization=Bearer secret-token, Host=proxy.example.com}" to
                    "note: \"unclosed\n{msg=\"a}b\", Authorization=<redacted-credentials>, Host=proxy.example.com}",
                "note: \"unclosed\r\n{msg=\"a}b\", Authorization=Bearer secret-token; Host=proxy.example.com}" to
                    "note: \"unclosed\r\n{msg=\"a}b\", Authorization=<redacted-credentials>; Host=proxy.example.com}",
                "note: \"unclosed\n{msg=\"a}b\", Authorization=Bearer secret-token}" to
                    "note: \"unclosed\n{msg=\"a}b\", Authorization=<redacted-credentials>}",
                "note: 'unclosed\n{msg='a}b', Authorization=Bearer secret-token, Host=proxy.example.com}" to
                    "note: 'unclosed\n{msg='a}b', Authorization=<redacted-credentials>, Host=proxy.example.com}",
                "note: 'unclosed\r\n{msg='a}b', Authorization=Bearer secret-token; Host=proxy.example.com}" to
                    "note: 'unclosed\r\n{msg='a}b', Authorization=<redacted-credentials>; Host=proxy.example.com}",
                "note: 'unclosed\n{msg='a}b', Authorization=Bearer secret-token}" to
                    "note: 'unclosed\n{msg='a}b', Authorization=<redacted-credentials>}",
                """{msg="a\"b}c", Authorization=Bearer secret-token, Host=proxy.example.com}""" to
                    """{msg="a\"b}c", Authorization=<redacted-credentials>, Host=proxy.example.com}""",
                """{msg='a\'b}c', Authorization=Bearer secret-token, Host=proxy.example.com}""" to
                    """{msg='a\'b}c', Authorization=<redacted-credentials>, Host=proxy.example.com}""",
                """{msg="trailing\\", Authorization=Bearer secret-token}""" to
                    """{msg="trailing\\", Authorization=<redacted-credentials>}""",
                """{Authorization=CustomScheme key=val1, sig=secret-sig}""" to
                    """{Authorization=<redacted-credentials>}""",
                """{Authorization=Vendor-Auth_1 key.id=abc, realm="x}y", mac=secret-mac}""" to
                    """{Authorization=<redacted-credentials>}""",
                """{Authorization=Basic dXNlcjpwYXNz==, Host=proxy.example.com}""" to
                    """{Authorization=<redacted-credentials>, Host=proxy.example.com}""",
            )
        cases.forEach { (input, expected) ->
            val actual = redactor.redact(input)
            kotlin.test.assertEquals(expected, actual, "input=$input")
            assertFalse(actual.contains("secret"), "leaked secret for $input: $actual")
            kotlin.test.assertEquals(actual, redactor.redact(actual), "idempotency failed for $input")
        }

        // Linear-time scanning on long runs of unclosed double/single quotes before authorization headers.
        val adversarialInputs =
            listOf(
                "\"".repeat(20_000) + " Authorization=Bearer secret-token",
                " '".repeat(20_000) + " Authorization=Bearer secret-token",
                "\"unclosed\n".repeat(5_000) + "{msg=\"a}b\", Authorization=Bearer secret-token, Host=proxy.example.com}",
            )
        adversarialInputs.forEach { input ->
            val started = System.nanoTime()
            val redacted = redactor.redact(input)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsedMillis < 10_000L, "Redaction took ${elapsedMillis}ms for input length ${input.length}")
            assertFalse(redacted.contains("secret-token"), "leaked secret in adversarial input")
            assertTrue(redacted.contains("<redacted-credentials>"))
            if (input.endsWith("Host=proxy.example.com}")) {
                assertTrue(redacted.endsWith("Authorization=<redacted-credentials>, Host=proxy.example.com}"))
            }
            kotlin.test.assertEquals(redacted, redactor.redact(redacted), "idempotency failed for adversarial input")
        }
    }
}
