package com.worxbend.zephyr.sdkman

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.worxbend.zephyr.data.ProxyEnvironmentProvider
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class JdkHttpSdkmanApiClientTest {
    @Test
    fun probesHealthcheckOnlineHtmlCaptivePortalEmptyAndErrorResponses() =
        runBlocking {
            var statusToReturn = 200
            var bodyToReturn = "000000000000000000000000"
            withMockServer({ exchange ->
                respondText(exchange, statusToReturn, bodyToReturn)
            }) { baseUrl ->
                val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")

                val online = client.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityOutcome.Online, online.outcome)
                assertEquals(ConnectivityRouteKind.Direct, online.route)

                bodyToReturn = "<html><body>Captive Portal</body></html>"
                val html = client.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityOutcome.Service, html.outcome)

                bodyToReturn = "   "
                val empty = client.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityOutcome.Service, empty.outcome)

                statusToReturn = 407
                bodyToReturn = "Proxy auth required"
                val proxyAuth = client.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityOutcome.ProxyAuthentication, proxyAuth.outcome)

                statusToReturn = 503
                bodyToReturn = "Unavailable"
                val serviceDown = client.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityOutcome.Service, serviceDown.outcome)
            }
        }

    @Test
    fun fetchesCandidatesCatalogDefaultValidateAndVersionsWithPlusEncoding() =
        runBlocking {
            val observedRawPaths = mutableListOf<String>()
            val observedRawQueries = mutableListOf<String?>()
            withMockServer({ exchange ->
                observedRawPaths += exchange.requestURI.rawPath
                observedRawQueries += exchange.requestURI.rawQuery
                when (exchange.requestURI.rawPath) {
                    "/2/candidates/all" -> respondText(exchange, 200, "java,kotlin,gradle")
                    "/2/candidates/list" -> respondText(exchange, 200, StubSdkmanApiClient.SAMPLE_CATALOG_TEXT)
                    "/2/candidates/default/java" -> respondText(exchange, 200, "25.0.5.1+2-tem")
                    "/2/candidates/default/unknown" -> respondText(exchange, 400, "")
                    "/2/candidates/validate/java/25.0.5.1%2B2-tem/linuxx64" -> respondText(exchange, 200, "valid")
                    "/2/candidates/validate/java/99.0-fake/linuxx64" -> respondText(exchange, 200, "invalid")
                    "/2/candidates/java/linuxx64/versions/all" -> respondText(exchange, 200, "25.0.5.1+2-tem,21.0.5-tem")
                    "/2/candidates/java/linuxx64/versions/list" -> respondText(exchange, 200, "Java Table")
                    else -> respondText(exchange, 404, "not found")
                }
            }) { baseUrl ->
                val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")

                assertEquals(listOf("java", "kotlin", "gradle"), client.fetchCandidateIds(SdkmanConfig.Default, 5.seconds))
                assertTrue(client.fetchCandidatesCatalogRaw(SdkmanConfig.Default, 5.seconds).contains("Kotlin (2.5.0)"))
                assertEquals("25.0.5.1+2-tem", client.fetchDefaultVersion("java", SdkmanConfig.Default, 5.seconds))
                assertNull(client.fetchDefaultVersion("unknown", SdkmanConfig.Default, 5.seconds))
                assertTrue(client.validateVersion("java", "25.0.5.1+2-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds))
                assertFalse(client.validateVersion("java", "99.0-fake", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds))
                assertEquals(
                    listOf("25.0.5.1+2-tem", "21.0.5-tem"),
                    client.fetchAllVersions("java", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds),
                )
                assertEquals(
                    "Java Table",
                    client.fetchVersionsListRaw(
                        candidate = "java",
                        platform = SdkmanPlatform.LinuxX64,
                        current = "25.0.5.1+2-tem",
                        installed = listOf("25.0.5.1+2-tem", "21.0.5-tem"),
                        config = SdkmanConfig.Default,
                        timeout = 5.seconds,
                    ),
                )
            }
            val listQuery = observedRawQueries.lastOrNull().orEmpty()
            assertTrue("25.0.5.1%2B2-tem" in listQuery, "Expected '+' to be percent-encoded as %2B in query: $listQuery")
        }

    @Test
    fun resolvesBrokerHeadersAndFollowsBoundedRedirectsForArtifactDownloadAndSanitizesFinalUrl() =
        runBlocking {
            val payload = createZipArchive(mapOf("kotlin-2.5.0/bin/kotlinc" to "#!/bin/sh\n".toByteArray()))
            val sha256 = sha256Hex(payload)
            val tmpDir = sdkmanTestDirectory("sdkman-http-dl-")
            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                            exchange.responseHeaders.add("Location", "/cdn/hop1/kotlin-2.5.0.zip?sig=secret-hop1")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "zip")
                            exchange.responseHeaders.add("X-Sdkman-Checksum-SHA-256", sha256)
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/cdn/hop1/kotlin-2.5.0.zip" -> {
                            exchange.responseHeaders.add("Location", "/cdn/final/kotlin-2.5.0.zip?X-Amz-Signature=super-secret-token")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/cdn/final/kotlin-2.5.0.zip" -> {
                            exchange.responseHeaders.add("Content-Type", "application/zip")
                            exchange.sendResponseHeaders(200, payload.size.toLong())
                            exchange.responseBody.use { it.write(payload) }
                        }

                        else -> {
                            respondText(exchange, 404, "not found")
                        }
                    }
                }) { baseUrl ->
                    val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")
                    val spec = client.resolveBrokerDownload("kotlin", "2.5.0", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Zip, spec.archiveType)
                    assertEquals(sha256, spec.checksums["SHA-256"])
                    assertTrue(spec.downloadUrl.contains("/cdn/hop1/kotlin-2.5.0.zip"))

                    val dest = tmpDir.resolve("kotlin.zip")
                    val downloaded = client.downloadArtifact(spec, dest, SdkmanConfig.Default, 10.seconds)
                    assertEquals(payload.size.toLong(), downloaded.bytesWritten)
                    assertEquals(SdkmanArchiveType.Zip, downloaded.resolvedArchiveType)
                    assertTrue(Files.readAllBytes(dest).contentEquals(payload))
                    assertEquals("$baseUrl/cdn/final/kotlin-2.5.0.zip", downloaded.finalUrl)
                    assertFalse("super-secret-token" in downloaded.finalUrl)
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsExcessiveRedirectsNonHttpsProductionTargetsOversizedChunkedAndMetadataResponses() =
        runBlocking {
            val tmpDir = sdkmanTestDirectory("sdkman-http-limits-")
            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/loop" -> {
                            exchange.responseHeaders.add("Location", "/loop")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/huge" -> {
                            exchange.sendResponseHeaders(200, 10_000L)
                            exchange.responseBody.use { it.write(ByteArray(10_000)) }
                        }

                        "/chunked-huge" -> {
                            // Content-Length omitted (chunked transfer encoding)
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.use { out ->
                                val chunk = ByteArray(1024) { 0x5A }
                                repeat(4) { out.write(chunk) }
                            }
                        }

                        "/2/candidates/list" -> {
                            // Exceeds DEFAULT_MAX_METADATA_BYTES (8 MiB)
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.use { out ->
                                val block = ByteArray(64 * 1024) { 'a'.code.toByte() }
                                repeat(132) {
                                    try {
                                        out.write(block)
                                    } catch (_: Exception) {
                                        return@use
                                    }
                                }
                            }
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { baseUrl ->
                    val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")
                    val loopSpec =
                        BrokerDownloadSpec(
                            candidate = "kotlin",
                            version = "2.5.0",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/loop",
                            archiveType = SdkmanArchiveType.Zip,
                        )
                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(loopSpec, tmpDir.resolve("loop.bin"), SdkmanConfig.Default, 5.seconds)
                    }

                    val hugeSpec = loopSpec.copy(downloadUrl = "$baseUrl/huge")
                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(hugeSpec, tmpDir.resolve("huge.bin"), SdkmanConfig.Default, 5.seconds, maxBytes = 512L)
                    }
                    assertFalse(Files.exists(tmpDir.resolve("huge.bin")))

                    val chunkedSpec = loopSpec.copy(downloadUrl = "$baseUrl/chunked-huge")
                    val chunkedDest = tmpDir.resolve("chunked-huge.bin")
                    val chunkedError =
                        assertFailsWith<SdkmanApiException> {
                            client.downloadArtifact(chunkedSpec, chunkedDest, SdkmanConfig.Default, 5.seconds, maxBytes = 1024L)
                        }
                    assertTrue(chunkedError.message.orEmpty().contains("safety limit", ignoreCase = true))
                    assertFalse(Files.exists(chunkedDest))

                    val metaError =
                        assertFailsWith<SdkmanApiException> {
                            client.fetchCandidatesCatalogRaw(SdkmanConfig.Default, 10.seconds)
                        }
                    assertTrue(metaError.message.orEmpty().contains("safety limit", ignoreCase = true))

                    // Production HTTPS client refuses plain http:// targets even on loopback.
                    val prodClient = JdkHttpSdkmanApiClient()
                    val httpSpec = loopSpec.copy(downloadUrl = "http://downloads.example.com/file.zip")
                    val schemeError =
                        assertFailsWith<SdkmanApiException> {
                            prodClient.downloadArtifact(httpSpec, tmpDir.resolve("http.bin"), SdkmanConfig.Default, 5.seconds)
                        }
                    assertTrue(schemeError.message.orEmpty().contains("non-HTTPS", ignoreCase = true))
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun deletesPartialFileWhenDownloadIsCancelledMidStream(): Unit =
        runBlocking {
            val firstChunkSent = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val tmpDir = sdkmanTestDirectory("sdkman-http-cancel-")
            try {
                withMockServer({ exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { out ->
                        out.write(ByteArray(4096) { 0x41 })
                        out.flush()
                        firstChunkSent.countDown()
                        releaseServer.await(10, TimeUnit.SECONDS)
                    }
                }) { baseUrl ->
                    val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")
                    val dest = tmpDir.resolve("partial.bin")
                    val spec =
                        BrokerDownloadSpec(
                            candidate = "java",
                            version = "21.0.5-tem",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/slow",
                            archiveType = SdkmanArchiveType.TarGz,
                        )
                    val job =
                        async(Dispatchers.IO) {
                            client.downloadArtifact(spec, dest, SdkmanConfig.Default, 15.seconds)
                        }
                    assertTrue(firstChunkSent.await(5, TimeUnit.SECONDS), "Server did not send initial chunk in time")
                    withTimeout(5.seconds) {
                        while (!Files.exists(dest) || Files.size(dest) <= 0L) {
                            delay(5)
                        }
                    }
                    job.cancel(CancellationException("user cancelled"))
                    assertFailsWith<CancellationException> { job.await() }
                    assertFalse(Files.exists(dest), "Partial download must be removed on cancellation")
                }
            } finally {
                releaseServer.countDown()
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun parsesProxyEnvironmentRedactsToStringWipesPasswordAndValidatesScopedAuthenticatorAndSelector() =
        runBlocking {
            val resolved =
                JdkHttpSdkmanApiClient.resolveProxy(
                    mapOf(
                        "HTTPS_PROXY" to "http://alice:p%40ss%2Bword@proxy.corp.example:8443",
                        "NO_PROXY" to "localhost, .internal.example, 127.0.0.1, [::1]",
                    ),
                )
            assertNotNull(resolved)
            assertEquals("proxy.corp.example", resolved.host)
            assertEquals(8443, resolved.port)
            assertEquals("alice", resolved.username)
            assertEquals("p@ss+word", resolved.password?.concatToString())
            assertTrue(resolved.bypasses("localhost"))
            assertTrue(resolved.bypasses("api.internal.example"))
            assertTrue(resolved.bypasses("::1"))
            assertFalse(resolved.bypasses("api.sdkman.io"))

            // Redacted toString() must never leak password or raw credentials.
            val printed = resolved.toString()
            assertFalse("p@ss+word" in printed, "ResolvedProxy.toString() leaked password: $printed")
            assertFalse("alice" in printed, "ResolvedProxy.toString() leaked username: $printed")

            // Content-safe equals and hashCode compare CharArray contents.
            val copy =
                JdkHttpSdkmanApiClient.ResolvedProxy(
                    host = "proxy.corp.example",
                    port = 8443,
                    username = "alice",
                    password = "p@ss+word".toCharArray(),
                    noProxyHosts = setOf("localhost", ".internal.example", "127.0.0.1", "[::1]"),
                )
            assertEquals(resolved, copy)
            assertEquals(resolved.hashCode(), copy.hashCode())
            val different =
                JdkHttpSdkmanApiClient.ResolvedProxy(
                    host = "proxy.corp.example",
                    port = 8443,
                    username = "alice",
                    password = "other-password".toCharArray(),
                    noProxyHosts = copy.noProxyHosts,
                )
            assertNotEquals(resolved, different)

            // ScopedProxySelector uses unresolved InetSocketAddress (no eager DNS lookup).
            val selector = JdkHttpSdkmanApiClient.ScopedProxySelector(resolved)
            val selected = selector.select(URI.create("https://api.sdkman.io/2/healthcheck")).single()
            assertEquals(Proxy.Type.HTTP, selected.type())
            val proxyAddress = selected.address() as InetSocketAddress
            assertTrue(proxyAddress.isUnresolved, "ScopedProxySelector must use createUnresolved")
            assertEquals("proxy.corp.example", proxyAddress.hostString)
            assertEquals(8443, proxyAddress.port)
            assertEquals(listOf(Proxy.NO_PROXY), selector.select(URI.create("https://api.internal.example/test")))

            // ScopedProxyAuthenticator enforces PROXY type, exact host (IPv6 bracket normalized) & port, and null password -> CharArray(0).
            val ipv6Proxy =
                JdkHttpSdkmanApiClient.ResolvedProxy(
                    host = "[::1]",
                    port = 3128,
                    username = "proxy-user",
                    password = null,
                    noProxyHosts = emptySet(),
                )
            val auth = JdkHttpSdkmanApiClient.ScopedProxyAuthenticator(ipv6Proxy)

            val okUnbracketed =
                auth.requestPasswordAuthenticationInstance(
                    "::1",
                    null,
                    3128,
                    "http",
                    "realm",
                    "Basic",
                    null,
                    Authenticator.RequestorType.PROXY,
                )
            assertNotNull(okUnbracketed)
            assertEquals("proxy-user", okUnbracketed.userName)
            assertEquals(0, okUnbracketed.password.size)

            val okBracketed =
                auth.requestPasswordAuthenticationInstance(
                    "[::1]",
                    null,
                    3128,
                    "http",
                    "realm",
                    "Basic",
                    null,
                    Authenticator.RequestorType.PROXY,
                )
            assertNotNull(okBracketed)

            assertNull(
                auth.requestPasswordAuthenticationInstance(
                    "::1",
                    null,
                    3128,
                    "http",
                    "realm",
                    "Basic",
                    null,
                    Authenticator.RequestorType.SERVER,
                ),
                "Authenticator must reject RequestorType.SERVER",
            )
            assertNull(
                auth.requestPasswordAuthenticationInstance(
                    "127.0.0.1",
                    null,
                    3128,
                    "http",
                    "realm",
                    "Basic",
                    null,
                    Authenticator.RequestorType.PROXY,
                ),
                "Authenticator must reject mismatched host",
            )
            assertNull(
                auth.requestPasswordAuthenticationInstance(
                    "::1",
                    null,
                    8080,
                    "http",
                    "realm",
                    "Basic",
                    null,
                    Authenticator.RequestorType.PROXY,
                ),
                "Authenticator must reject mismatched port",
            )

            // withHttpClient wipes proxy password on both normal completion and failure.
            val client = JdkHttpSdkmanApiClient()
            val normalProxy =
                JdkHttpSdkmanApiClient.ResolvedProxy(
                    host = "127.0.0.1",
                    port = 8080,
                    username = "alice",
                    password = "secret-normal".toCharArray(),
                    noProxyHosts = emptySet(),
                )
            client.withHttpClient(SdkmanConfig.Default, normalProxy) { }
            assertTrue(normalProxy.password!!.all { it == '\u0000' })

            val failingProxy =
                JdkHttpSdkmanApiClient.ResolvedProxy(
                    host = "127.0.0.1",
                    port = 8080,
                    username = "alice",
                    password = "secret-fail".toCharArray(),
                    noProxyHosts = emptySet(),
                )
            assertFailsWith<IllegalStateException> {
                client.withHttpClient(SdkmanConfig.Default, failingProxy) {
                    error("boom")
                }
            }
            assertTrue(failingProxy.password!!.all { it == '\u0000' })
        }

    @Test
    fun deliversProxyAuthorizationClassifies407AndRespectsNoProxyBypassOverLoopbackProxy() =
        runBlocking {
            val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("alice:s3cr3t".toByteArray(StandardCharsets.UTF_8))
            val proxyHits = AtomicInteger(0)
            val originHits = AtomicInteger(0)
            val observedProxyAuth = AtomicReference<String?>(null)
            var requireAuthAccept = true

            withMockServer({ exchange ->
                originHits.incrementAndGet()
                respondText(exchange, 200, "000000000000000000000000")
            }) { originBase ->
                withMockServer({ exchange ->
                    proxyHits.incrementAndGet()
                    val header = exchange.requestHeaders.getFirst("Proxy-Authorization")
                    if (header != null) {
                        observedProxyAuth.set(header)
                    }
                    if (!requireAuthAccept || header != expectedAuth) {
                        exchange.responseHeaders.add("Proxy-Authenticate", "Basic realm=\"zephyr-test\"")
                        respondText(exchange, 407, "Proxy Auth Required")
                    } else {
                        respondText(exchange, 200, "000000000000000000000000")
                    }
                }) { proxyBase ->
                    val proxyPort = URI.create(proxyBase).port
                    val proxyClient =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$originBase/2",
                            brokerApiBase = "$originBase/2/broker",
                            proxyEnvironmentProvider =
                                ProxyEnvironmentProvider {
                                    mapOf("HTTP_PROXY" to "http://alice:s3cr3t@127.0.0.1:$proxyPort")
                                },
                        )

                    // 1. Proxy auth succeeds with Proxy-Authorization delivered and Proxy route reported.
                    val online = proxyClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                    assertEquals(ConnectivityOutcome.Online, online.outcome)
                    assertEquals(ConnectivityRouteKind.Proxy, online.route)
                    assertEquals(expectedAuth, observedProxyAuth.get())
                    assertTrue(proxyHits.get() >= 2, "Expected 407 challenge followed by authenticated retry")

                    // 2. Proxy rejecting credentials classifies as ProxyAuthentication on Proxy route.
                    requireAuthAccept = false
                    val rejected = proxyClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                    assertEquals(ConnectivityOutcome.ProxyAuthentication, rejected.outcome)
                    assertEquals(ConnectivityRouteKind.Proxy, rejected.route)

                    // 3. NO_PROXY bypass routes directly to origin without contacting proxy.
                    val proxyHitsBeforeBypass = proxyHits.get()
                    val originHitsBeforeBypass = originHits.get()
                    val bypassClient =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$originBase/2",
                            brokerApiBase = "$originBase/2/broker",
                            proxyEnvironmentProvider =
                                ProxyEnvironmentProvider {
                                    mapOf(
                                        "HTTP_PROXY" to "http://alice:s3cr3t@127.0.0.1:$proxyPort",
                                        "NO_PROXY" to "127.0.0.1",
                                    )
                                },
                        )
                    val bypassed = bypassClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                    assertEquals(ConnectivityOutcome.Online, bypassed.outcome)
                    assertEquals(ConnectivityRouteKind.Direct, bypassed.route)
                    assertEquals(proxyHitsBeforeBypass, proxyHits.get(), "Proxy must not be contacted when NO_PROXY matches")
                    assertEquals(originHitsBeforeBypass + 1, originHits.get(), "Origin must be contacted directly")
                }
            }
        }

    @Test
    fun enforcesEffectiveTimeoutsStalledBodyDeadlinesAndBoundedGetRetries() =
        runBlocking {
            // Verify effectiveTimeout honors config.maxTimeSeconds for metadata with safe positive floor.
            assertEquals(3.seconds, JdkHttpSdkmanApiClient.effectiveTimeout(30.seconds, SdkmanConfig(maxTimeSeconds = 3)))
            assertEquals(2.seconds, JdkHttpSdkmanApiClient.effectiveTimeout(2.seconds, SdkmanConfig(maxTimeSeconds = 10)))
            assertEquals(100.milliseconds, JdkHttpSdkmanApiClient.effectiveTimeout(0.seconds, SdkmanConfig(maxTimeSeconds = 10)))
            assertEquals(
                10.minutes,
                JdkHttpSdkmanApiClient.effectiveTimeout(10.minutes, SdkmanConfig(maxTimeSeconds = 3), isArtifactDownload = true),
            )

            val releaseStalled = CountDownLatch(1)
            val metadataAttempts = AtomicInteger(0)
            val downloadAttempts = AtomicInteger(0)
            val tmpDir = sdkmanTestDirectory("sdkman-http-timeouts-")
            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/2/candidates/all" -> {
                            // Send headers + initial bytes then stall body indefinitely until released.
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.use { out ->
                                out.write("java,".toByteArray(StandardCharsets.UTF_8))
                                out.flush()
                                releaseStalled.await(10, TimeUnit.SECONDS)
                            }
                        }

                        "/stalled-artifact" -> {
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.use { out ->
                                out.write(ByteArray(1024) { 0x42 })
                                out.flush()
                                releaseStalled.await(10, TimeUnit.SECONDS)
                            }
                        }

                        "/2/candidates/default/java" -> {
                            val attempt = metadataAttempts.incrementAndGet()
                            if (attempt < 3) {
                                respondText(exchange, 503, "temporary outage")
                            } else {
                                respondText(exchange, 200, "25.0.5.1+2-tem")
                            }
                        }

                        "/flaky-artifact" -> {
                            val attempt = downloadAttempts.incrementAndGet()
                            if (attempt == 1) {
                                respondText(exchange, 503, "retry me")
                            } else {
                                val bytes = "artifact-ok".toByteArray(StandardCharsets.UTF_8)
                                exchange.sendResponseHeaders(200, bytes.size.toLong())
                                exchange.responseBody.use { it.write(bytes) }
                            }
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { baseUrl ->
                    val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")

                    // Stalled metadata body times out with SdkmanApiException(timedOut = true), not CancellationException.
                    val metaTimeout =
                        assertFailsWith<SdkmanApiException> {
                            client.fetchCandidateIds(SdkmanConfig.Default, 300.milliseconds)
                        }
                    assertTrue(metaTimeout.timedOut, "Expected timedOut=true for stalled metadata body")

                    // Stalled artifact download times out with SdkmanApiException(timedOut = true) and cleans partial file.
                    val stalledDest = tmpDir.resolve("stalled.bin")
                    val stalledSpec =
                        BrokerDownloadSpec(
                            candidate = "java",
                            version = "21.0.5-tem",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/stalled-artifact",
                            archiveType = SdkmanArchiveType.TarGz,
                        )
                    val dlTimeout =
                        assertFailsWith<SdkmanApiException> {
                            client.downloadArtifact(stalledSpec, stalledDest, SdkmanConfig.Default, 300.milliseconds)
                        }
                    assertTrue(dlTimeout.timedOut, "Expected timedOut=true for stalled download body")
                    assertFalse(Files.exists(stalledDest), "Partial file must be deleted after streaming timeout")

                    // Bounded GET retries succeed on transient 503 for metadata and artifact downloads.
                    val retryConfig = SdkmanConfig(retryCount = 2, retryMaxTimeSeconds = 10)
                    assertEquals("25.0.5.1+2-tem", client.fetchDefaultVersion("java", retryConfig, 5.seconds))
                    assertEquals(3, metadataAttempts.get())

                    val flakyDest = tmpDir.resolve("flaky.bin")
                    val flakySpec = stalledSpec.copy(downloadUrl = "$baseUrl/flaky-artifact")
                    val downloaded = client.downloadArtifact(flakySpec, flakyDest, retryConfig, 5.seconds)
                    assertEquals(2, downloadAttempts.get())
                    assertEquals("artifact-ok", Files.readString(downloaded.file))
                }
            } finally {
                releaseStalled.countDown()
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsNonHtmlCaptivePortalAndMalformedCsvAndDefaultVersionBodies() =
        runBlocking {
            // Direct unit checks on fail-closed CSV parsers.
            assertEquals(emptyList(), SdkmanApiResponseParser.parseCandidateIdsCsv("java\nkotlin"))
            assertEquals(emptyList(), SdkmanApiResponseParser.parseCandidateIdsCsv("java,invalid token"))
            assertEquals(emptyList(), SdkmanApiResponseParser.parseVersionsCsv("21.0.5-tem\r\n17.0.0-tem"))
            assertEquals(emptyList(), SdkmanApiResponseParser.parseVersionsCsv("21.0.5-tem,Please login"))
            assertEquals(listOf("java", "kotlin"), SdkmanApiResponseParser.parseCandidateIdsCsv("java,kotlin\n"))

            withMockServer({ exchange ->
                when (exchange.requestURI.rawPath) {
                    "/2/candidates/all" -> respondText(exchange, 200, "java,Please sign in to corporate WiFi")
                    "/2/candidates/java/linuxx64/versions/all" -> respondText(exchange, 200, "21.0.5-tem\nAccess Denied")
                    "/2/candidates/default/java" -> respondText(exchange, 200, "Please log in to Wi-Fi")
                    "/2/candidates/default/kotlin" -> respondText(exchange, 200, "2.5.0\nextra-line")
                    else -> respondText(exchange, 404, "")
                }
            }) { baseUrl ->
                val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")

                assertFailsWith<SdkmanApiException> {
                    client.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                }
                assertFailsWith<SdkmanApiException> {
                    client.fetchAllVersions("java", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                }
                assertNull(client.fetchDefaultVersion("java", SdkmanConfig.Default, 5.seconds))
                assertNull(client.fetchDefaultVersion("kotlin", SdkmanConfig.Default, 5.seconds))
            }
        }

    @Test
    fun rejectsUserinfoMalformedLocationAndNonLiteralLoopbackRedirectsWithoutLeakingSecrets() =
        runBlocking {
            val tmpDir = sdkmanTestDirectory("sdkman-http-uri-safety-")
            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/redirect-userinfo" -> {
                            exchange.responseHeaders.add("Location", "http://user:topsecret@127.0.0.1:8080/file.zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/redirect-malformed" -> {
                            exchange.responseHeaders.add("Location", "http://[::invalid-secret-token]/file.zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/redirect-nonliteral-loopback" -> {
                            exchange.responseHeaders.add("Location", "http://127.0.0.2:8080/file.zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                            exchange.responseHeaders.add("Location", "http://[::bad-broker-secret]")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { baseUrl ->
                    val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")
                    val baseSpec =
                        BrokerDownloadSpec(
                            candidate = "kotlin",
                            version = "2.5.0",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/redirect-userinfo",
                            archiveType = SdkmanArchiveType.Zip,
                        )

                    // Direct target URL with userinfo rejected.
                    val directUserinfo =
                        assertFailsWith<SdkmanApiException> {
                            client.downloadArtifact(
                                baseSpec.copy(downloadUrl = "https://alice:secret@downloads.example.com/file.zip"),
                                tmpDir.resolve("u1.bin"),
                                SdkmanConfig.Default,
                                5.seconds,
                            )
                        }
                    assertFalse("secret" in directUserinfo.message.orEmpty())

                    // Redirect to URL with userinfo rejected without leaking credentials.
                    val redirectUserinfo =
                        assertFailsWith<SdkmanApiException> {
                            client.downloadArtifact(baseSpec, tmpDir.resolve("u2.bin"), SdkmanConfig.Default, 5.seconds)
                        }
                    assertFalse("topsecret" in redirectUserinfo.message.orEmpty())

                    // Malformed Location header rejected without echoing raw header value.
                    val malformedError =
                        assertFailsWith<SdkmanApiException> {
                            client.downloadArtifact(
                                baseSpec.copy(downloadUrl = "$baseUrl/redirect-malformed"),
                                tmpDir.resolve("u3.bin"),
                                SdkmanConfig.Default,
                                5.seconds,
                            )
                        }
                    assertFalse("invalid-secret-token" in malformedError.message.orEmpty())

                    val brokerMalformed =
                        assertFailsWith<SdkmanApiException> {
                            client.resolveBrokerDownload("kotlin", "2.5.0", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                    assertFalse("bad-broker-secret" in brokerMalformed.message.orEmpty())

                    // Non-literal loopback IP (127.0.0.2) rejected even when loopback HTTP is allowed.
                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(
                            baseSpec.copy(downloadUrl = "$baseUrl/redirect-nonliteral-loopback"),
                            tmpDir.resolve("u4.bin"),
                            SdkmanConfig.Default,
                            5.seconds,
                        )
                    }
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun wrapsMidStreamEofAndProxyKeyringFailuresCleanly() =
        runBlocking {
            val tmpDir = sdkmanTestDirectory("sdkman-http-eof-")
            val serverSocket = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
            val executor = Executors.newCachedThreadPool()
            val running = CompletableDeferred<Unit>()
            executor.execute {
                running.complete(Unit)
                while (!serverSocket.isClosed) {
                    val socket =
                        try {
                            serverSocket.accept()
                        } catch (_: Exception) {
                            break
                        }
                    executor.execute {
                        socket.use { conn ->
                            // Consume minimal HTTP request headers then send truncated body (premature EOF).
                            val input = conn.getInputStream()
                            val headerBuf = ByteArrayOutputStream()
                            var prev = 0
                            while (true) {
                                val b = input.read()
                                if (b < 0) break
                                headerBuf.write(b)
                                if (prev == '\n'.code && b == '\r'.code) {
                                    input.read()
                                    break
                                }
                                if (headerBuf.size() > 8192) break
                                prev = b
                            }
                            val response =
                                "HTTP/1.1 200 OK\r\n" +
                                    "Content-Length: 10000\r\n" +
                                    "Connection: close\r\n\r\n" +
                                    "partial-bytes-only"
                            conn.getOutputStream().write(response.toByteArray(StandardCharsets.UTF_8))
                            conn.getOutputStream().flush()
                        }
                    }
                }
            }
            try {
                running.await()
                val baseUrl = "http://127.0.0.1:${serverSocket.localPort}"
                val client = JdkHttpSdkmanApiClient(candidatesApiBase = "$baseUrl/2", brokerApiBase = "$baseUrl/2/broker")

                // Mid-stream EOF during text response is wrapped into SdkmanApiException.
                assertFailsWith<SdkmanApiException> {
                    client.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                }

                // Mid-stream EOF during artifact download is wrapped into SdkmanApiException and deletes partial file.
                val eofDest = tmpDir.resolve("eof.bin")
                val eofSpec =
                    BrokerDownloadSpec(
                        candidate = "java",
                        version = "21.0.5-tem",
                        platform = SdkmanPlatform.LinuxX64,
                        downloadUrl = "$baseUrl/truncated",
                        archiveType = SdkmanArchiveType.TarGz,
                    )
                assertFailsWith<SdkmanApiException> {
                    client.downloadArtifact(eofSpec, eofDest, SdkmanConfig.Default, 5.seconds)
                }
                assertFalse(Files.exists(eofDest), "Partial file must be deleted on mid-stream EOF")

                // Keyring IllegalStateException translates to SdkmanApiException on API calls
                // and ProxyAuthentication + Proxy route in probeHealth.
                val failingKeyringClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/2",
                        brokerApiBase = "$baseUrl/2/broker",
                        proxyEnvironmentProvider =
                            ProxyEnvironmentProvider {
                                throw IllegalStateException("Stored proxy credential is missing; keyring locked.")
                            },
                    )
                assertFailsWith<SdkmanApiException> {
                    failingKeyringClient.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                }
                assertFailsWith<SdkmanApiException> {
                    failingKeyringClient.downloadArtifact(eofSpec, tmpDir.resolve("keyring.bin"), SdkmanConfig.Default, 5.seconds)
                }
                val health = failingKeyringClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityRouteKind.Proxy, health.route)
                assertEquals(ConnectivityOutcome.ProxyAuthentication, health.outcome)
            } finally {
                serverSocket.close()
                executor.shutdownNow()
                tmpDir.toFile().deleteRecursively()
            }
        }

    private suspend fun withMockServer(
        handler: (HttpExchange) -> Unit,
        block: suspend (String) -> Unit,
    ) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/") { exchange -> handler(exchange) }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun respondText(
        exchange: HttpExchange,
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "text/plain; charset=UTF-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
