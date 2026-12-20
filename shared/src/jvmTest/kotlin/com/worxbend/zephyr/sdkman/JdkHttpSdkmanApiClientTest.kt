package com.worxbend.zephyr.sdkman

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import com.worxbend.zephyr.data.ProxyEnvironmentProvider
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Authenticator
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.cert.CertPathBuilderException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource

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

    @Test
    fun rejectsUntrustedSelfSignedTlsCertDoesNotRetryAndClassifiesConnectivityAsTls() =
        runBlocking {
            val tlsConnections = AtomicInteger(0)
            withMockHttpsServer(
                onTlsConfigure = { tlsConnections.incrementAndGet() },
                handler = { exchange -> respondText(exchange, 200, "java,kotlin") },
            ) { httpsBaseUrl ->
                val client =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$httpsBaseUrl/2",
                        brokerApiBase = "$httpsBaseUrl/2/broker",
                    )
                val insecureRetryConfig =
                    SdkmanConfig(
                        insecureSslRequested = true,
                        retryCount = 3,
                        retryMaxTimeSeconds = 10,
                    )

                val apiError =
                    assertFailsWith<SdkmanApiException> {
                        client.fetchCandidateIds(insecureRetryConfig, 5.seconds)
                    }
                assertTrue(
                    causeChainContains(apiError) {
                        it is SSLException || it is CertificateException || it is CertPathBuilderException
                    },
                    "Expected TLS exception in cause chain, got: ${causeChainSummary(apiError)}",
                )
                assertEquals(
                    1,
                    tlsConnections.get(),
                    "Untrusted TLS failures must never be retried even when retryCount > 0 and insecureSslRequested = true",
                )

                val health = client.probeHealth(insecureRetryConfig, 5.seconds)
                assertEquals(ConnectivityRouteKind.Direct, health.route)
                assertEquals(ConnectivityOutcome.Tls, health.outcome)
                assertEquals(
                    2,
                    tlsConnections.get(),
                    "probeHealth must also not retry TLS failures",
                )
            }
        }

    @Test
    fun failsClosedOnMalformedSchemelessOrUnsupportedProxySchemesWithoutLeakingCredentials() =
        runBlocking {
            val invalidProxyCases =
                listOf(
                    "http://alice:s3cr3t@[::bad",
                    "proxy.corp.example:8080",
                    "alice:s3cr3t@proxy.corp.example:8080",
                    "https://alice:s3cr3t@proxy.corp.example:8443",
                    "socks5://alice:s3cr3t@proxy.corp.example:1080",
                    "http://:8080",
                    "http://alice:s3cr3t@proxy.corp.example:0",
                    "http://alice:s3cr3t@proxy.corp.example:",
                    "http://alice:s3cr3t@proxy.corp.example:99999",
                    "http://alice:bad%ZZs3cr3t@proxy.corp.example:8080",
                    "http://alice:bad%2@proxy.corp.example:8080",
                )

            invalidProxyCases.forEach { rawProxy ->
                val error =
                    assertFailsWith<SdkmanApiException>("Expected fail-closed rejection for proxy: $rawProxy") {
                        JdkHttpSdkmanApiClient.resolveProxy(mapOf("HTTPS_PROXY" to rawProxy))
                    }
                val combined = causeChainMessages(error)
                assertFalse("s3cr3t" in combined, "Proxy error leaked password for $rawProxy: $combined")
                assertFalse("alice" in combined, "Proxy error leaked username for $rawProxy: $combined")
                assertFalse(rawProxy in combined, "Proxy error echoed raw URL for $rawProxy: $combined")
            }

            // When a configured proxy is invalid or unsupported, API calls fail closed without contacting origin
            // and probeHealth reports ConnectivityRouteKind.Proxy.
            val originHits = AtomicInteger(0)
            withMockServer({ exchange ->
                originHits.incrementAndGet()
                respondText(exchange, 200, "000000000000000000000000")
            }) { baseUrl ->
                val brokenProxyClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/2",
                        brokerApiBase = "$baseUrl/2/broker",
                        proxyEnvironmentProvider =
                            ProxyEnvironmentProvider {
                                mapOf("HTTPS_PROXY" to "https://alice:s3cr3t@127.0.0.1:8443")
                            },
                    )
                val apiFailure =
                    assertFailsWith<SdkmanApiException> {
                        brokenProxyClient.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                    }
                assertFalse("s3cr3t" in causeChainMessages(apiFailure))
                assertFalse("alice" in causeChainMessages(apiFailure))

                val health = brokenProxyClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityRouteKind.Proxy, health.route)
                assertNotEquals(ConnectivityOutcome.Online, health.outcome)
                assertEquals(0, originHits.get(), "Origin must not be contacted when proxy resolution fails closed")
            }
        }

    @Test
    fun boundsHttpClientTeardownAfterTimedOutFirstAttempt() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val releaseHungFirstAttempt = CountDownLatch(1)
            try {
                withMockServer({ exchange ->
                    val attempt = attempts.incrementAndGet()
                    if (attempt == 1) {
                        // Hold connection open far longer than the client teardown grace timeout.
                        releaseHungFirstAttempt.await(30, TimeUnit.SECONDS)
                        respondText(exchange, 200, "late-response")
                    } else {
                        respondText(exchange, 200, "25.0.5.1+2-tem")
                    }
                }) { baseUrl ->
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )
                    val retryConfig = SdkmanConfig(retryCount = 1, retryMaxTimeSeconds = 10)
                    val mark = TimeSource.Monotonic.markNow()
                    val result =
                        withTimeout(6.seconds) {
                            client.fetchDefaultVersion("java", retryConfig, 250.milliseconds)
                        }
                    val elapsed = mark.elapsedNow()
                    assertEquals("25.0.5.1+2-tem", result)
                    assertEquals(2, attempts.get())
                    assertTrue(
                        elapsed < 5.seconds,
                        "Expected bounded HttpClient teardown after hung first attempt, took $elapsed",
                    )
                }
            } finally {
                releaseHungFirstAttempt.countDown()
            }
        }

    @Test
    fun cancelsStalledStreamsOnSingleThreadedIoDispatcherWithoutDeadlock() =
        runBlocking {
            val metadataChunkSent = CountDownLatch(1)
            val artifactChunkSent = CountDownLatch(1)
            val releaseServer = CountDownLatch(1)
            val singleThreadIo = Dispatchers.IO.limitedParallelism(1)
            val tmpDir = sdkmanTestDirectory("sdkman-http-single-thread-cancel-")
            try {
                // 1. Deterministic barrier proof: cancelling while singleThreadIo's sole thread is blocked inside
                //    InputStream.read() closes the stream from the cancelling thread without deadlocking.
                val directClient = JdkHttpSdkmanApiClient(ioDispatcher = singleThreadIo)

                class BlockingOnSecondReadStream : InputStream() {
                    private var firstReturned = false
                    val enteredBlockingRead = CountDownLatch(1)
                    private val closedLatch = CountDownLatch(1)
                    val closed = AtomicBoolean(false)

                    override fun read(): Int {
                        val single = ByteArray(1)
                        val count = read(single, 0, 1)
                        return if (count <= 0) -1 else single[0].toInt() and 0xFF
                    }

                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        if (!firstReturned) {
                            firstReturned = true
                            val chunk = "java,".toByteArray(StandardCharsets.UTF_8)
                            val toCopy = minOf(len, chunk.size)
                            System.arraycopy(chunk, 0, b, off, toCopy)
                            return toCopy
                        }
                        enteredBlockingRead.countDown()
                        closedLatch.await(15, TimeUnit.SECONDS)
                        throw IOException("Stream closed")
                    }

                    override fun close() {
                        closed.set(true)
                        closedLatch.countDown()
                    }
                }

                val blockingMetaStream = BlockingOnSecondReadStream()
                val directMetaJob =
                    async(Dispatchers.Default) {
                        withContext(singleThreadIo) {
                            directClient.readBoundedStream(
                                stream = blockingMetaStream,
                                maxBytes = 1024L,
                                operation = "deterministic single-thread metadata read",
                                usingProxy = false,
                            )
                        }
                    }
                assertTrue(
                    blockingMetaStream.enteredBlockingRead.await(5, TimeUnit.SECONDS),
                    "readBoundedStream did not enter blocking read on singleThreadIo",
                )
                directMetaJob.cancel(CancellationException("cancel deterministic metadata read"))
                withTimeout(3.seconds) {
                    assertFailsWith<CancellationException> { directMetaJob.await() }
                }
                assertTrue(blockingMetaStream.closed.get(), "Expected blocking metadata InputStream to be closed on cancellation")

                val blockingDownloadStream = BlockingOnSecondReadStream()
                val directDest = tmpDir.resolve("deterministic-stream.bin")
                val directDlJob =
                    async(Dispatchers.Default) {
                        withContext(singleThreadIo) {
                            directClient.streamToFile(
                                stream = blockingDownloadStream,
                                destination = directDest,
                                maxBytes = 1024L,
                                operation = "deterministic single-thread download",
                                usingProxy = false,
                            )
                        }
                    }
                assertTrue(
                    blockingDownloadStream.enteredBlockingRead.await(5, TimeUnit.SECONDS),
                    "streamToFile did not enter blocking read on singleThreadIo",
                )
                directDlJob.cancel(CancellationException("cancel deterministic artifact download"))
                withTimeout(3.seconds) {
                    assertFailsWith<CancellationException> { directDlJob.await() }
                }
                assertTrue(blockingDownloadStream.closed.get(), "Expected blocking download InputStream to be closed on cancellation")
                assertFalse(Files.exists(directDest), "Partial download must be removed after deterministic cancellation")

                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/2/candidates/all" -> {
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.use { out ->
                                out.write("java,".toByteArray(StandardCharsets.UTF_8))
                                out.flush()
                                metadataChunkSent.countDown()
                                releaseServer.await(15, TimeUnit.SECONDS)
                            }
                        }

                        "/stalled-single-thread" -> {
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.use { out ->
                                out.write(ByteArray(4096) { 0x33 })
                                out.flush()
                                artifactChunkSent.countDown()
                                releaseServer.await(15, TimeUnit.SECONDS)
                            }
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { baseUrl ->
                    val firstMetadataChunkRead = CountDownLatch(1)
                    val firstArtifactChunkRead = CountDownLatch(1)
                    val activeLatch = AtomicReference(firstMetadataChunkRead)
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                            ioDispatcher = singleThreadIo,
                            onStreamReadProgress = {
                                activeLatch.get().countDown()
                            },
                        )

                    // 2. End-to-end stalled metadata readBoundedStream cancels cleanly on a 1-thread dispatcher.
                    val metaJob =
                        async(Dispatchers.Default) {
                            client.fetchCandidateIds(SdkmanConfig.Default, 15.seconds)
                        }
                    assertTrue(metadataChunkSent.await(5, TimeUnit.SECONDS), "Metadata server did not send initial chunk")
                    assertTrue(
                        firstMetadataChunkRead.await(5, TimeUnit.SECONDS),
                        "readBoundedStream did not read initial chunk",
                    )
                    metaJob.cancel(CancellationException("cancel metadata read"))
                    withTimeout(3.seconds) {
                        assertFailsWith<CancellationException> { metaJob.await() }
                    }

                    // 3. End-to-end stalled artifact streamToFile cancels cleanly on a 1-thread dispatcher and removes partial file.
                    activeLatch.set(firstArtifactChunkRead)
                    val dest = tmpDir.resolve("stalled-single.bin")
                    val spec =
                        BrokerDownloadSpec(
                            candidate = "java",
                            version = "21.0.5-tem",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/stalled-single-thread",
                            archiveType = SdkmanArchiveType.TarGz,
                        )
                    val dlJob =
                        async(Dispatchers.Default) {
                            client.downloadArtifact(spec, dest, SdkmanConfig.Default, 15.seconds)
                        }
                    assertTrue(artifactChunkSent.await(5, TimeUnit.SECONDS), "Artifact server did not send initial chunk")
                    assertTrue(
                        firstArtifactChunkRead.await(5, TimeUnit.SECONDS),
                        "streamToFile did not write initial chunk",
                    )
                    dlJob.cancel(CancellationException("cancel artifact download"))
                    withTimeout(3.seconds) {
                        assertFailsWith<CancellationException> { dlJob.await() }
                    }
                    assertFalse(Files.exists(dest), "Partial download must be removed after single-thread cancellation")
                }
            } finally {
                releaseServer.countDown()
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun preservesArtifactRetryDeadlineAndStopsImmediatelyWhenRetryBudgetExpiresAfterBackoff() =
        runBlocking {
            val client = JdkHttpSdkmanApiClient()

            // 1. Artifact download retries preserve the full 10-minute attemptTimeout instead of clamping to 60s retryMaxTimeSeconds.
            val artifactTimeSource = TestTimeSource()
            val observedArtifactDeadlines = mutableListOf<Duration>()
            val artifactResult =
                client.executeWithRetries(
                    config = SdkmanConfig(retryCount = 2, retryMaxTimeSeconds = 60),
                    attemptTimeout = 10.minutes,
                    isArtifactDownload = true,
                    timeSource = artifactTimeSource,
                    delayFn = { backoff -> artifactTimeSource += backoff },
                ) { attemptDeadline, _ ->
                    observedArtifactDeadlines += attemptDeadline
                    if (observedArtifactDeadlines.size == 1) {
                        artifactTimeSource += 5.seconds
                        throw JdkHttpSdkmanApiClient.RetryableRequestFailure(
                            SdkmanApiException("Transient HTTP 503", statusCode = 503),
                        )
                    }
                    "ok"
                }
            assertEquals("ok", artifactResult)
            assertEquals(listOf(10.minutes, 10.minutes), observedArtifactDeadlines)

            // 2. When remaining retry budget expires during backoff delay, immediately rethrow without launching another attempt.
            val budgetTimeSource = TestTimeSource()
            val budgetAttempts = AtomicInteger(0)
            val expectedFailure = SdkmanApiException("Transient HTTP 503", statusCode = 503)
            val thrown =
                assertFailsWith<SdkmanApiException> {
                    client.executeWithRetries(
                        config = SdkmanConfig(retryCount = 3, retryMaxTimeSeconds = 2),
                        attemptTimeout = 10.seconds,
                        isArtifactDownload = false,
                        timeSource = budgetTimeSource,
                        delayFn = { _ ->
                            // Simulate scheduler overshooting the remaining budget during backoff.
                            budgetTimeSource += 600.milliseconds
                        },
                    ) { _, _ ->
                        budgetAttempts.incrementAndGet()
                        budgetTimeSource += 1500.milliseconds
                        throw JdkHttpSdkmanApiClient.RetryableRequestFailure(expectedFailure)
                    }
                }
            assertEquals(expectedFailure.message, thrown.message)
            assertEquals(503, thrown.statusCode)
            assertEquals(1, budgetAttempts.get(), "Must not launch another attempt after retry budget expires during backoff")
        }

    @Test
    fun classifiesProbeHealthOnRetryExhausted503NonHttpsRedirectAndOversizedResponseAsService() =
        runBlocking {
            val exhausted503Hits = AtomicInteger(0)
            withMockServer({ exchange ->
                when (exchange.requestURI.rawPath) {
                    "/exhausted503/2/healthcheck" -> {
                        exhausted503Hits.incrementAndGet()
                        respondText(exchange, 503, "Service Unavailable")
                    }

                    "/portal-redirect/2/healthcheck" -> {
                        exchange.responseHeaders.add("Location", "http://portal/login")
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }

                    "/oversized/2/healthcheck" -> {
                        exchange.responseHeaders.add("Content-Length", (SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES + 1024L).toString())
                        exchange.sendResponseHeaders(200, SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES + 1024L)
                        exchange.close()
                    }

                    else -> {
                        respondText(exchange, 404, "")
                    }
                }
            }) { baseUrl ->
                val exhaustedClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/exhausted503/2",
                        brokerApiBase = "$baseUrl/exhausted503/2/broker",
                    )
                val exhaustedHealth =
                    exhaustedClient.probeHealth(
                        SdkmanConfig(retryCount = 1, retryMaxTimeSeconds = 5),
                        5.seconds,
                    )
                assertEquals(2, exhausted503Hits.get())
                assertEquals(ConnectivityOutcome.Service, exhaustedHealth.outcome)

                val portalClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/portal-redirect/2",
                        brokerApiBase = "$baseUrl/portal-redirect/2/broker",
                    )
                val portalHealth = portalClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityOutcome.Service, portalHealth.outcome)

                val oversizedClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/oversized/2",
                        brokerApiBase = "$baseUrl/oversized/2/broker",
                    )
                val oversizedHealth = oversizedClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityOutcome.Service, oversizedHealth.outcome)
            }
        }

    @Test
    fun parsesRfc6266And5987ContentDispositionAndFailsClosedOnUnrecognizedArchiveHeader() =
        runBlocking {
            assertEquals(
                "jdk-21.0.5.tar.gz",
                SdkmanArchiveType.parseContentDispositionFilename(
                    "attachment; filename=\"jdk-21.0.5.tar.gz\"; creation-date=\"Wed, 12 Feb 1997 16:29:51 -0500\"",
                ),
            )
            assertEquals(
                "kotlin-2.5.0.zip",
                SdkmanArchiveType.parseContentDispositionFilename("attachment; filename=kotlin-2.5.0.zip; size=42"),
            )
            assertEquals(
                "jdk;21.tar.gz",
                SdkmanArchiveType.parseContentDispositionFilename("attachment; filename=\"jdk;21.tar.gz\"; size=10"),
            )
            assertEquals(
                "jdk-25.0.5.1+2-tem.tar.gz",
                SdkmanArchiveType.parseContentDispositionFilename(
                    "attachment; filename=\"fallback.zip\"; filename*=UTF-8''jdk-25.0.5.1%2B2-tem.tar.gz",
                ),
            )
            assertEquals(
                "kotlin 2.5.0.zip",
                SdkmanArchiveType.parseContentDispositionFilename(
                    "attachment; filename*=utf-8'en'kotlin%202.5.0.zip",
                ),
            )
            assertNull(
                SdkmanArchiveType.parseContentDispositionFilename("inline; comment=\"not-a-filename.zip\""),
            )

            // Multi-parameter Content-Disposition & filename* resolve archive type properly.
            assertEquals(
                SdkmanArchiveType.TarGz,
                SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = null,
                    url = "https://cdn.example/download/42",
                    contentDisposition = "attachment; filename=\"jdk-21.0.5.tar.gz\"; size=12345",
                ),
            )
            assertEquals(
                SdkmanArchiveType.TarGz,
                SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = null,
                    url = "https://cdn.example/download/42",
                    contentDisposition = "attachment; filename=\"fallback.zip\"; filename*=UTF-8''real%20jdk.tar.gz",
                ),
            )
            assertEquals(
                SdkmanArchiveType.Unknown,
                SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = null,
                    url = "https://cdn.example/download/42",
                    contentDisposition = "inline; comment=\"fake.zip\"",
                ),
            )

            // Explicit unrecognized X-Sdkman-ArchiveType (including bare "gz") fails closed to Unknown
            // and cannot be overridden by Content-Disposition or URL suffix.
            assertEquals(
                SdkmanArchiveType.Unknown,
                SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = "gz",
                    url = "https://cdn.example/file.zip",
                    contentDisposition = "attachment; filename=\"file.tar.gz\"",
                ),
            )
            assertEquals(
                SdkmanArchiveType.Unknown,
                SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = "7z",
                    url = "https://cdn.example/file.zip",
                    contentDisposition = "attachment; filename=\"file.zip\"",
                ),
            )

            // End-to-end broker resolve + downloadArtifact preserves Unknown for explicit unrecognized X-Sdkman-ArchiveType.
            val tmpDir = sdkmanTestDirectory("sdkman-http-archive-header-")
            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                            exchange.responseHeaders.add("Location", "/cdn/kotlin-2.5.0.zip")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "7z")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/cdn/kotlin-2.5.0.zip" -> {
                            exchange.responseHeaders.add("Content-Disposition", "attachment; filename=\"kotlin-2.5.0.zip\"; size=4")
                            respondText(exchange, 200, "data")
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { baseUrl ->
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )
                    val spec = client.resolveBrokerDownload("kotlin", "2.5.0", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Unknown, spec.archiveType)
                    val downloaded = client.downloadArtifact(spec, tmpDir.resolve("pkg.bin"), SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Unknown, downloaded.resolvedArchiveType)
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun skipsReadingStalledTruncatedAndOversizedErrorBodiesFor407And404Responses() =
        runBlocking {
            val releaseStalled = CountDownLatch(1)
            val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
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
                            val requestLine = readHttpRequestLineAndHeaders(conn.getInputStream())
                            val path = requestLine.split(' ').getOrNull(1).orEmpty()
                            val out = conn.getOutputStream()
                            when (path) {
                                "/stalled407/2/healthcheck" -> {
                                    val headers =
                                        "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                            "Content-Length: 50000\r\n\r\n"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                    runCatching { releaseStalled.await(10, TimeUnit.SECONDS) }
                                }

                                "/truncated407/2/healthcheck" -> {
                                    val headers =
                                        "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                            "Content-Length: 50000\r\n" +
                                            "Connection: close\r\n\r\n" +
                                            "partial"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                }

                                "/stalled404/2/candidates/default/java" -> {
                                    val headers =
                                        "HTTP/1.1 404 Not Found\r\n" +
                                            "Content-Length: ${SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES + 4096L}\r\n\r\n"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                    runCatching { releaseStalled.await(10, TimeUnit.SECONDS) }
                                }

                                "/truncated404/2/candidates/all" -> {
                                    val headers =
                                        "HTTP/1.1 404 Not Found\r\n" +
                                            "Content-Length: 50000\r\n" +
                                            "Connection: close\r\n\r\n" +
                                            "half"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                }

                                else -> {
                                    val headers = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                }
                            }
                        }
                    }
                }
            }
            try {
                running.await()
                val base = "http://127.0.0.1:${serverSocket.localPort}"

                val stalled407Client =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$base/stalled407/2",
                        brokerApiBase = "$base/stalled407/2/broker",
                    )
                val stalled407 =
                    withTimeout(3.seconds) {
                        stalled407Client.probeHealth(SdkmanConfig.Default, 5.seconds)
                    }
                assertEquals(ConnectivityOutcome.ProxyAuthentication, stalled407.outcome)

                val truncated407Client =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$base/truncated407/2",
                        brokerApiBase = "$base/truncated407/2/broker",
                    )
                val truncated407 = truncated407Client.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityOutcome.ProxyAuthentication, truncated407.outcome)

                val stalled404Client =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$base/stalled404/2",
                        brokerApiBase = "$base/stalled404/2/broker",
                    )
                val defaultVersion =
                    withTimeout(3.seconds) {
                        stalled404Client.fetchDefaultVersion("java", SdkmanConfig.Default, 5.seconds)
                    }
                assertNull(defaultVersion)

                val truncated404Client =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$base/truncated404/2",
                        brokerApiBase = "$base/truncated404/2/broker",
                    )
                val apiError =
                    assertFailsWith<SdkmanApiException> {
                        truncated404Client.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                    }
                assertEquals(404, apiError.statusCode)
            } finally {
                releaseStalled.countDown()
                serverSocket.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun downloadArtifactRejectsSymlinkDestinationAndParentWithoutDeletingUnownedPaths() =
        runBlocking {
            val tmpDir = sdkmanTestDirectory("sdkman-http-symlink-dest-")
            val serverHits = AtomicInteger(0)
            try {
                withMockServer({ exchange ->
                    serverHits.incrementAndGet()
                    when (exchange.requestURI.rawPath) {
                        "/ok.zip" -> respondText(exchange, 200, "archive-bytes")
                        "/retry-503.zip" -> respondText(exchange, 503, "temporary failure")
                        else -> respondText(exchange, 404, "")
                    }
                }) { baseUrl ->
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )
                    val okSpec =
                        BrokerDownloadSpec(
                            candidate = "kotlin",
                            version = "2.5.0",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/ok.zip",
                            archiveType = SdkmanArchiveType.Zip,
                        )

                    // 1. Symlink destination fails closed without deleting symlink or modifying target.
                    val targetFile = tmpDir.resolve("sensitive-target.txt")
                    Files.writeString(targetFile, "do-not-delete")
                    val symlinkDest = tmpDir.resolve("symlink-dest.zip")
                    Files.createSymbolicLink(symlinkDest, targetFile)

                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(okSpec, symlinkDest, SdkmanConfig(retryCount = 2), 5.seconds)
                    }
                    assertTrue(Files.isSymbolicLink(symlinkDest), "Symlink destination must not be deleted")
                    assertEquals("do-not-delete", Files.readString(targetFile))
                    assertEquals(0, serverHits.get(), "Symlink destination must fail before hitting network")

                    // 2. Symlinked parent directory fails closed without writing or deleting.
                    val outsideDir = tmpDir.resolve("outside-dir")
                    Files.createDirectories(outsideDir)
                    val symlinkParent = tmpDir.resolve("symlink-parent")
                    Files.createSymbolicLink(symlinkParent, outsideDir)
                    val insideSymlinkParent = symlinkParent.resolve("archive.zip")

                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(okSpec, insideSymlinkParent, SdkmanConfig.Default, 5.seconds)
                    }
                    assertTrue(Files.isSymbolicLink(symlinkParent))
                    assertFalse(Files.exists(outsideDir.resolve("archive.zip")))
                    assertEquals(0, serverHits.get())

                    // 3. Unowned pre-existing regular file is not deleted by onRetryCleanup when retries fail before opening.
                    val existingFile = tmpDir.resolve("preexisting.zip")
                    Files.writeString(existingFile, "preserve-unowned")
                    val retry503Spec = okSpec.copy(downloadUrl = "$baseUrl/retry-503.zip")
                    val error =
                        assertFailsWith<SdkmanApiException> {
                            client.downloadArtifact(
                                retry503Spec,
                                existingFile,
                                SdkmanConfig(retryCount = 1, retryMaxTimeSeconds = 5),
                                5.seconds,
                            )
                        }
                    assertEquals(503, error.statusCode)
                    assertTrue(Files.isRegularFile(existingFile), "Unowned file must not be deleted on retry cleanup")
                    assertEquals("preserve-unowned", Files.readString(existingFile))
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun classifiesDirectRoute4070ErrorsTlsPrecedenceAndOrigin401WithoutFalseProxyAuth() =
        runBlocking {
            val client = JdkHttpSdkmanApiClient()

            // Direct-route TLS and ConnectException messages containing "4070" are never misclassified as ProxyAuthentication.
            assertEquals(
                ConnectivityOutcome.Tls,
                client.classifyConnectivityException(
                    SSLException("TLS handshake failed to 127.0.0.1:4070"),
                    usingProxy = false,
                ),
            )
            assertEquals(
                ConnectivityOutcome.Tls,
                client.classifyConnectivityException(
                    SSLException("TLS error referencing HTTP/1.1 407 and no credentials provided"),
                    usingProxy = true,
                ),
            )
            assertEquals(
                ConnectivityOutcome.Service,
                client.classifyConnectivityException(
                    ConnectException("Failed to connect to 127.0.0.1:4070"),
                    usingProxy = false,
                ),
            )

            // Generic JDK AuthenticationFilter messages only classify as ProxyAuthentication when usingProxy == true.
            assertEquals(
                ConnectivityOutcome.Indeterminate,
                client.classifyConnectivityException(
                    IOException("No credentials provided"),
                    usingProxy = false,
                ),
            )
            assertEquals(
                ConnectivityOutcome.Indeterminate,
                client.classifyConnectivityException(
                    IOException("too many authentication attempts"),
                    usingProxy = false,
                ),
            )
            assertEquals(
                ConnectivityOutcome.ProxyAuthentication,
                client.classifyConnectivityException(
                    IOException("No credentials provided"),
                    usingProxy = true,
                ),
            )
            assertEquals(
                ConnectivityOutcome.ProxyAuthentication,
                client.classifyConnectivityException(
                    IOException("too many authentication attempts"),
                    usingProxy = true,
                ),
            )

            // Direct origin HTTP 401 (both unproxied and NO_PROXY-bypassed credentialed proxy) classifies as Direct + Service.
            withMockServer({ exchange ->
                exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"origin\"")
                respondText(exchange, 401, "Unauthorized")
            }) { baseUrl ->
                val directClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/2",
                        brokerApiBase = "$baseUrl/2/broker",
                    )
                val directHealth = directClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityRouteKind.Direct, directHealth.route)
                assertEquals(ConnectivityOutcome.Service, directHealth.outcome)

                val bypassedProxyClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/2",
                        brokerApiBase = "$baseUrl/2/broker",
                        proxyEnvironmentProvider =
                            ProxyEnvironmentProvider {
                                mapOf(
                                    "HTTP_PROXY" to "http://alice:s3cr3t@127.0.0.1:3128",
                                    "NO_PROXY" to "127.0.0.1",
                                )
                            },
                    )
                val bypassedHealth = bypassedProxyClient.probeHealth(SdkmanConfig.Default, 5.seconds)
                assertEquals(ConnectivityRouteKind.Direct, bypassedHealth.route)
                assertEquals(
                    ConnectivityOutcome.Service,
                    bypassedHealth.outcome,
                    "Direct origin 401 with NO_PROXY-bypassed credentialed proxy must classify as Service",
                )
            }
        }

    @Test
    fun wipedProxyReturnsNullFromAuthenticatorAndCreatePasswordAuthentication() =
        runBlocking {
            val proxy =
                JdkHttpSdkmanApiClient.ResolvedProxy(
                    host = "127.0.0.1",
                    port = 8080,
                    username = "alice",
                    password = "secret-password".toCharArray(),
                    noProxyHosts = emptySet(),
                )
            val auth = JdkHttpSdkmanApiClient.ScopedProxyAuthenticator(proxy)
            val beforeWipe =
                auth.requestPasswordAuthenticationInstance(
                    "127.0.0.1",
                    null,
                    8080,
                    "http",
                    "realm",
                    "Basic",
                    null,
                    Authenticator.RequestorType.PROXY,
                )
            assertNotNull(beforeWipe)
            assertEquals("alice", beforeWipe.userName)
            assertEquals("secret-password", beforeWipe.password.concatToString())

            proxy.wipePassword()
            assertNull(proxy.createPasswordAuthentication())
            assertNull(
                auth.requestPasswordAuthenticationInstance(
                    "127.0.0.1",
                    null,
                    8080,
                    "http",
                    "realm",
                    "Basic",
                    null,
                    Authenticator.RequestorType.PROXY,
                ),
                "Wiped proxy must return null from getPasswordAuthentication()",
            )

            // Also verify post-withHttpClient wipe on username-only (null password) proxy.
            val userOnlyProxy =
                JdkHttpSdkmanApiClient.ResolvedProxy(
                    host = "127.0.0.1",
                    port = 8080,
                    username = "alice",
                    password = null,
                    noProxyHosts = emptySet(),
                )
            val userOnlyAuth = JdkHttpSdkmanApiClient.ScopedProxyAuthenticator(userOnlyProxy)
            val client = JdkHttpSdkmanApiClient()
            client.withHttpClient(SdkmanConfig.Default, userOnlyProxy) { }
            assertNull(userOnlyProxy.createPasswordAuthentication())
            assertNull(
                userOnlyAuth.requestPasswordAuthenticationInstance(
                    "127.0.0.1",
                    null,
                    8080,
                    "http",
                    "realm",
                    "Basic",
                    null,
                    Authenticator.RequestorType.PROXY,
                ),
            )
        }

    @Test
    fun rejectsInvalidRedirectPortsAndInvalidCandidateOrVersionInputsBeforeNetworkCalls() =
        runBlocking {
            val tmpDir = sdkmanTestDirectory("sdkman-http-ports-inputs-")
            val serverHits = AtomicInteger(0)
            try {
                withMockServer({ exchange ->
                    serverHits.incrementAndGet()
                    when (exchange.requestURI.rawPath) {
                        "/redirect-port-0" -> {
                            exchange.responseHeaders.add("Location", "https://downloads.example.com:0/file.zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/redirect-port-99999" -> {
                            exchange.responseHeaders.add("Location", "https://downloads.example.com:99999/file.zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/redirect-port-empty" -> {
                            exchange.responseHeaders.add("Location", "https://downloads.example.com:/file.zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/redirect-ipv6-port-empty" -> {
                            exchange.responseHeaders.add("Location", "https://[::1]:/file.zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        else -> {
                            respondText(exchange, 200, "ok")
                        }
                    }
                }) { baseUrl ->
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )

                    // 1. Invalid candidate & version inputs fail immediately with zero network hits.
                    listOf("", "   ", "../java", "Java", "java/extra").forEach { badCandidate ->
                        assertFailsWith<IllegalArgumentException> {
                            client.fetchDefaultVersion(badCandidate, SdkmanConfig.Default, 5.seconds)
                        }
                        assertFailsWith<IllegalArgumentException> {
                            client.validateVersion(badCandidate, "21.0.5-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                        assertFailsWith<IllegalArgumentException> {
                            client.fetchAllVersions(badCandidate, SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                        assertFailsWith<IllegalArgumentException> {
                            client.fetchVersionsListRaw(
                                candidate = badCandidate,
                                platform = SdkmanPlatform.LinuxX64,
                                current = null,
                                installed = emptyList(),
                                config = SdkmanConfig.Default,
                                timeout = 5.seconds,
                            )
                        }
                        assertFailsWith<IllegalArgumentException> {
                            client.resolveBrokerDownload(
                                badCandidate,
                                "21.0.5-tem",
                                SdkmanPlatform.LinuxX64,
                                SdkmanConfig.Default,
                                5.seconds,
                            )
                        }
                    }

                    listOf("", "   ", "../21", "current", "21.0..1").forEach { badVersion ->
                        assertFailsWith<IllegalArgumentException> {
                            client.validateVersion("java", badVersion, SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                        assertFailsWith<IllegalArgumentException> {
                            client.resolveBrokerDownload("java", badVersion, SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                        assertFailsWith<IllegalArgumentException> {
                            client.fetchVersionsListRaw(
                                candidate = "java",
                                platform = SdkmanPlatform.LinuxX64,
                                current = badVersion,
                                installed = emptyList(),
                                config = SdkmanConfig.Default,
                                timeout = 5.seconds,
                            )
                        }
                        assertFailsWith<IllegalArgumentException> {
                            client.fetchVersionsListRaw(
                                candidate = "java",
                                platform = SdkmanPlatform.LinuxX64,
                                current = null,
                                installed = listOf("21.0.5-tem", badVersion),
                                config = SdkmanConfig.Default,
                                timeout = 5.seconds,
                            )
                        }
                    }
                    assertEquals(0, serverHits.get(), "Invalid candidate/version inputs must fail before network requests")

                    // 2. Redirects to invalid ports (:0, :99999, trailing empty ':') fail closed with UnsafeRedirect.
                    val baseSpec =
                        BrokerDownloadSpec(
                            candidate = "kotlin",
                            version = "2.5.0",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/redirect-port-0",
                            archiveType = SdkmanArchiveType.Zip,
                        )
                    listOf(
                        "$baseUrl/redirect-port-0",
                        "$baseUrl/redirect-port-99999",
                        "$baseUrl/redirect-port-empty",
                        "$baseUrl/redirect-ipv6-port-empty",
                    ).forEachIndexed { idx, url ->
                        val error =
                            assertFailsWith<SdkmanApiException>("Expected invalid port rejection for $url") {
                                client.downloadArtifact(
                                    baseSpec.copy(downloadUrl = url),
                                    tmpDir.resolve("port-$idx.bin"),
                                    SdkmanConfig.Default,
                                    5.seconds,
                                )
                            }
                        assertTrue(
                            causeChainContains(error) {
                                it is JdkHttpSdkmanApiClient.ServiceRejectionCause &&
                                    it.reason == JdkHttpSdkmanApiClient.ServiceRejectionCause.Reason.UnsafeRedirect
                            },
                            "Expected UnsafeRedirect cause for $url, got: ${causeChainSummary(error)}",
                        )
                    }
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsCaptivePortalHtmlByContentTypeAndExpandedTagsAcrossMetadataEndpoints() =
        runBlocking {
            data class PortalPayload(
                val contentType: String,
                val body: String,
            )

            val cases =
                listOf(
                    PortalPayload("text/html; charset=UTF-8", "21.0.5-tem"),
                    PortalPayload("application/xhtml+xml; charset=utf-8", "21.0.5-tem"),
                    PortalPayload("text/plain", "<script>window.location='https://login.example/'</script>"),
                    PortalPayload("text/plain", "<meta http-equiv=\"refresh\" content=\"0;url=https://login.example/\">"),
                    PortalPayload("text/plain", "<title>Wi-Fi Login</title>"),
                    PortalPayload("text/plain", "<!DOCTYPE html>"),
                )

            var activePayload = cases.first()
            withMockServer({ exchange ->
                val bytes = activePayload.body.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", activePayload.contentType)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }) { baseUrl ->
                val client =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/2",
                        brokerApiBase = "$baseUrl/2/broker",
                    )
                cases.forEach { payload ->
                    activePayload = payload

                    val health = client.probeHealth(SdkmanConfig.Default, 5.seconds)
                    assertEquals(ConnectivityOutcome.Service, health.outcome, "probeHealth failed for $payload")

                    val catalogErr =
                        assertFailsWith<SdkmanApiException>("catalog should reject $payload") {
                            client.fetchCandidatesCatalogRaw(SdkmanConfig.Default, 5.seconds)
                        }
                    assertTrue(
                        causeChainContains(catalogErr) {
                            it is JdkHttpSdkmanApiClient.ServiceRejectionCause &&
                                it.reason == JdkHttpSdkmanApiClient.ServiceRejectionCause.Reason.CaptivePortal
                        },
                    )

                    assertNull(
                        client.fetchDefaultVersion("java", SdkmanConfig.Default, 5.seconds),
                        "fetchDefaultVersion should return null for $payload",
                    )

                    val versionsErr =
                        assertFailsWith<SdkmanApiException>("versions/all should reject $payload") {
                            client.fetchAllVersions("java", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                    assertTrue(
                        causeChainContains(versionsErr) {
                            it is JdkHttpSdkmanApiClient.ServiceRejectionCause &&
                                it.reason == JdkHttpSdkmanApiClient.ServiceRejectionCause.Reason.CaptivePortal
                        },
                    )

                    val listErr =
                        assertFailsWith<SdkmanApiException>("versions/list should reject $payload") {
                            client.fetchVersionsListRaw(
                                candidate = "java",
                                platform = SdkmanPlatform.LinuxX64,
                                current = null,
                                installed = emptyList(),
                                config = SdkmanConfig.Default,
                                timeout = 5.seconds,
                            )
                        }
                    assertTrue(
                        causeChainContains(listErr) {
                            it is JdkHttpSdkmanApiClient.ServiceRejectionCause &&
                                it.reason == JdkHttpSdkmanApiClient.ServiceRejectionCause.Reason.CaptivePortal
                        },
                    )
                }
            }
        }

    @Test
    fun classifiesHttpsConnect407ProxyRejectionAsProxyAuthenticationOnProxyRouteWithoutRetry() =
        runBlocking {
            val connectHits = AtomicInteger(0)
            val observedConnectLine = AtomicReference<String?>(null)
            val proxySocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            val executor = Executors.newCachedThreadPool()
            val running = CompletableDeferred<Unit>()
            executor.execute {
                running.complete(Unit)
                while (!proxySocket.isClosed) {
                    val socket =
                        try {
                            proxySocket.accept()
                        } catch (_: Exception) {
                            break
                        }
                    executor.execute {
                        socket.use { conn ->
                            val requestLine = readHttpRequestLineAndHeaders(conn.getInputStream())
                            observedConnectLine.compareAndSet(null, requestLine)
                            connectHits.incrementAndGet()
                            val response =
                                "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                    "Proxy-Authenticate: Basic realm=\"zephyr-connect-test\"\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                            conn.getOutputStream().write(response.toByteArray(StandardCharsets.UTF_8))
                            conn.getOutputStream().flush()
                        }
                    }
                }
            }
            try {
                running.await()
                val proxyPort = proxySocket.localPort
                val retryConfig = SdkmanConfig(retryCount = 3, retryMaxTimeSeconds = 10)
                val unauthenticatedProxyClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "https://127.0.0.1:4443/2",
                        brokerApiBase = "https://127.0.0.1:4443/2/broker",
                        proxyEnvironmentProvider =
                            ProxyEnvironmentProvider {
                                mapOf("HTTPS_PROXY" to "http://127.0.0.1:$proxyPort")
                            },
                    )

                val health = unauthenticatedProxyClient.probeHealth(retryConfig, 5.seconds)
                assertEquals(ConnectivityRouteKind.Proxy, health.route)
                assertEquals(ConnectivityOutcome.ProxyAuthentication, health.outcome)
                assertEquals(1, connectHits.get(), "HTTPS CONNECT 407 must not be retried even with retryCount = 3")
                assertTrue(
                    observedConnectLine.get().orEmpty().startsWith("CONNECT 127.0.0.1:4443"),
                    "Expected HTTP CONNECT tunnel request, observed: ${observedConnectLine.get()}",
                )

                assertFailsWith<SdkmanApiException> {
                    unauthenticatedProxyClient.fetchCandidateIds(retryConfig, 5.seconds)
                }
                assertEquals(2, connectHits.get(), "fetchCandidateIds must not retry HTTPS CONNECT 407")
            } finally {
                proxySocket.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun handlesBroker503RetryNonRedirectStatusAndMissingLocationHeaders() =
        runBlocking {
            val brokerRetryAttempts = AtomicInteger(0)
            val tmpDir = sdkmanTestDirectory("sdkman-http-broker-edges-")
            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                            val attempt = brokerRetryAttempts.incrementAndGet()
                            if (attempt == 1) {
                                respondText(exchange, 503, "transient broker error")
                            } else {
                                exchange.responseHeaders.add("Location", "/cdn/kotlin-2.5.0.zip")
                                exchange.responseHeaders.add("X-Sdkman-ArchiveType", "zip")
                                exchange.sendResponseHeaders(302, -1)
                                exchange.close()
                            }
                        }

                        "/2/broker/download/java/21.0.5-tem/linuxx64" -> {
                            respondText(exchange, 200, "unexpected non-redirect body")
                        }

                        "/2/broker/download/gradle/9.0/linuxx64" -> {
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/artifact-missing-location" -> {
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { baseUrl ->
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )

                    // 1. resolveBrokerDownload retries transient 503 and succeeds on attempt 2.
                    val resolved =
                        client.resolveBrokerDownload(
                            candidate = "kotlin",
                            version = "2.5.0",
                            platform = SdkmanPlatform.LinuxX64,
                            config = SdkmanConfig(retryCount = 1, retryMaxTimeSeconds = 5),
                            timeout = 5.seconds,
                        )
                    assertEquals(2, brokerRetryAttempts.get())
                    assertEquals(SdkmanArchiveType.Zip, resolved.archiveType)
                    assertTrue(resolved.downloadUrl.endsWith("/cdn/kotlin-2.5.0.zip"))

                    // 2. resolveBrokerDownload rejects non-redirect status (HTTP 200).
                    val nonRedirectErr =
                        assertFailsWith<SdkmanApiException> {
                            client.resolveBrokerDownload("java", "21.0.5-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                    assertEquals(200, nonRedirectErr.statusCode)

                    // 3. resolveBrokerDownload rejects 302 missing Location header.
                    val brokerMissingLocation =
                        assertFailsWith<SdkmanApiException> {
                            client.resolveBrokerDownload("gradle", "9.0", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                    assertEquals(302, brokerMissingLocation.statusCode)

                    // 4. downloadArtifact rejects 302 missing Location header.
                    val artifactMissingLocation =
                        assertFailsWith<SdkmanApiException> {
                            client.downloadArtifact(
                                BrokerDownloadSpec(
                                    candidate = "gradle",
                                    version = "9.0",
                                    platform = SdkmanPlatform.LinuxX64,
                                    downloadUrl = "$baseUrl/artifact-missing-location",
                                    archiveType = SdkmanArchiveType.Zip,
                                ),
                                tmpDir.resolve("missing-location.zip"),
                                SdkmanConfig.Default,
                                5.seconds,
                            )
                        }
                    assertEquals(302, artifactMissingLocation.statusCode)
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun resolveBrokerDownloadSkipsStalled407Truncated302And404AndOversized200And302Bodies() =
        runBlocking {
            val releaseStalled = CountDownLatch(1)
            val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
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
                            val requestLine = readHttpRequestLineAndHeaders(conn.getInputStream())
                            val path = requestLine.split(' ').getOrNull(1).orEmpty()
                            val out = conn.getOutputStream()
                            when (path) {
                                "/stalled407/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                                    val headers =
                                        "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                            "Content-Length: 50000\r\n\r\n"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                    runCatching { releaseStalled.await(10, TimeUnit.SECONDS) }
                                }

                                "/truncated302/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                                    val headers =
                                        "HTTP/1.1 302 Found\r\n" +
                                            "Location: /cdn/kotlin-2.5.0.zip\r\n" +
                                            "X-Sdkman-ArchiveType: zip\r\n" +
                                            "Content-Length: 50000\r\n" +
                                            "Connection: close\r\n\r\n" +
                                            "partial"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                }

                                "/truncated404/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                                    val headers =
                                        "HTTP/1.1 404 Not Found\r\n" +
                                            "Content-Length: 50000\r\n" +
                                            "Connection: close\r\n\r\n" +
                                            "half"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                }

                                "/oversized200/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                                    val headers =
                                        "HTTP/1.1 200 OK\r\n" +
                                            "Content-Length: 50000000\r\n\r\n"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                    runCatching { releaseStalled.await(10, TimeUnit.SECONDS) }
                                }

                                "/oversized302/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                                    val headers =
                                        "HTTP/1.1 302 Found\r\n" +
                                            "Location: /cdn/kotlin-2.5.0.zip\r\n" +
                                            "X-Sdkman-ArchiveType: zip\r\n" +
                                            "Content-Length: 50000000\r\n\r\n"
                                    out.write(headers.toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                    runCatching { releaseStalled.await(10, TimeUnit.SECONDS) }
                                }

                                else -> {
                                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                                    out.flush()
                                }
                            }
                        }
                    }
                }
            }
            try {
                running.await()
                val base = "http://127.0.0.1:${serverSocket.localPort}"

                fun clientFor(prefix: String) =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$base/$prefix/2",
                        brokerApiBase = "$base/$prefix/2/broker",
                    )

                // Stalled 407 fails immediately with statusCode=407, not timeout.
                val stalled407Err =
                    withTimeout(3.seconds) {
                        assertFailsWith<SdkmanApiException> {
                            clientFor("stalled407").resolveBrokerDownload(
                                "kotlin",
                                "2.5.0",
                                SdkmanPlatform.LinuxX64,
                                SdkmanConfig.Default,
                                5.seconds,
                            )
                        }
                    }
                assertEquals(407, stalled407Err.statusCode)
                assertFalse(stalled407Err.timedOut)

                // Truncated 302 resolves cleanly from headers without failing on premature body EOF.
                val truncated302Spec =
                    clientFor("truncated302").resolveBrokerDownload(
                        "kotlin",
                        "2.5.0",
                        SdkmanPlatform.LinuxX64,
                        SdkmanConfig.Default,
                        5.seconds,
                    )
                assertEquals(SdkmanArchiveType.Zip, truncated302Spec.archiveType)
                assertTrue(truncated302Spec.downloadUrl.endsWith("/cdn/kotlin-2.5.0.zip"))

                // Truncated 404 reports statusCode=404 instead of premature body EOF.
                val truncated404Err =
                    assertFailsWith<SdkmanApiException> {
                        clientFor("truncated404").resolveBrokerDownload(
                            "kotlin",
                            "2.5.0",
                            SdkmanPlatform.LinuxX64,
                            SdkmanConfig.Default,
                            5.seconds,
                        )
                    }
                assertEquals(404, truncated404Err.statusCode)
                assertFalse(truncated404Err.timedOut)

                // Oversized 200 fails immediately with statusCode=200 without draining uncapped bytes.
                val oversized200Err =
                    withTimeout(3.seconds) {
                        assertFailsWith<SdkmanApiException> {
                            clientFor("oversized200").resolveBrokerDownload(
                                "kotlin",
                                "2.5.0",
                                SdkmanPlatform.LinuxX64,
                                SdkmanConfig.Default,
                                5.seconds,
                            )
                        }
                    }
                assertEquals(200, oversized200Err.statusCode)
                assertFalse(oversized200Err.timedOut)

                // Oversized 302 resolves immediately without draining uncapped bytes.
                val oversized302Spec =
                    withTimeout(3.seconds) {
                        clientFor("oversized302").resolveBrokerDownload(
                            "kotlin",
                            "2.5.0",
                            SdkmanPlatform.LinuxX64,
                            SdkmanConfig.Default,
                            5.seconds,
                        )
                    }
                assertEquals(SdkmanArchiveType.Zip, oversized302Spec.archiveType)
                assertTrue(oversized302Spec.downloadUrl.endsWith("/cdn/kotlin-2.5.0.zip"))
            } finally {
                releaseStalled.countDown()
                serverSocket.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun closesResponseInputStreamWhenDestinationValidationFailsAfterHeadersArrive() =
        runBlocking {
            val tmpDir = sdkmanTestDirectory("sdkman-http-stream-close-")
            val releaseServer = CountDownLatch(1)
            try {
                val client = JdkHttpSdkmanApiClient()

                // 1. Direct streamToFile closes InputStream when validateDownloadDestination rejects a symlink.
                val targetFile = tmpDir.resolve("target.bin")
                Files.writeString(targetFile, "keep-me")
                val symlinkDest = tmpDir.resolve("direct-symlink.zip")
                Files.createSymbolicLink(symlinkDest, targetFile)

                val streamClosed = AtomicBoolean(false)
                val trackingStream =
                    object : InputStream() {
                        override fun read(): Int = 'a'.code

                        override fun close() {
                            streamClosed.set(true)
                        }
                    }
                assertFailsWith<SdkmanApiException> {
                    client.streamToFile(
                        stream = trackingStream,
                        destination = symlinkDest,
                        maxBytes = 1024L,
                        operation = "test stream close",
                        usingProxy = false,
                    )
                }
                assertTrue(streamClosed.get(), "streamToFile must close InputStream when validateDownloadDestination fails")

                // 2. Direct readBoundedStream closes InputStream when coroutine is already cancelled.
                val readStreamClosed = AtomicBoolean(false)
                val cancelledTrackingStream =
                    object : InputStream() {
                        override fun read(): Int = 'b'.code

                        override fun close() {
                            readStreamClosed.set(true)
                        }
                    }
                val cancelledScope = CoroutineScope(Dispatchers.Unconfined + Job())
                val cancelledDeferred =
                    cancelledScope.async(start = CoroutineStart.UNDISPATCHED) {
                        cancelledScope.cancel()
                        client.readBoundedStream(
                            stream = cancelledTrackingStream,
                            maxBytes = 1024L,
                            operation = "test cancelled read",
                            usingProxy = false,
                        )
                    }
                assertFailsWith<CancellationException> { cancelledDeferred.await() }
                assertTrue(readStreamClosed.get(), "readBoundedStream must close InputStream on pre-cancelled context")

                // 3. End-to-end downloadArtifact closes response stream promptly when destination becomes a symlink after headers arrive.
                val racedDest = tmpDir.resolve("raced-dest.zip")
                withMockServer({ exchange ->
                    // Swap destination to a symlink after initial pre-request validation passed, right before sending headers.
                    Files.createSymbolicLink(racedDest, targetFile)
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { out ->
                        runCatching {
                            out.write(ByteArray(4096) { 0x55 })
                            out.flush()
                            releaseServer.await(10, TimeUnit.SECONDS)
                        }
                    }
                }) { baseUrl ->
                    val loopClient =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )
                    val spec =
                        BrokerDownloadSpec(
                            candidate = "kotlin",
                            version = "2.5.0",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/raced.zip",
                            archiveType = SdkmanArchiveType.Zip,
                        )
                    withTimeout(3.seconds) {
                        assertFailsWith<SdkmanApiException> {
                            loopClient.downloadArtifact(spec, racedDest, SdkmanConfig.Default, 5.seconds)
                        }
                    }
                    assertTrue(Files.isSymbolicLink(racedDest), "Symlink created before headers must not be deleted")
                    assertEquals("keep-me", Files.readString(targetFile))
                }
            } finally {
                releaseServer.countDown()
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun handlesMultiValueAndBlankFirstArchiveTypeHeadersAndRejectsControlCharactersInSdkmanHeaders() =
        runBlocking {
            val tmpDir = sdkmanTestDirectory("sdkman-http-multi-archive-")
            try {
                // Unit tests for extractSdkmanHeaders control-character rejection and trimming.
                val extracted =
                    JdkHttpSdkmanApiClient.extractSdkmanHeaders(
                        mapOf(
                            "X-Sdkman-ArchiveType" to listOf("  zip  "),
                            "X-Sdkman-Checksum-SHA-256" to listOf("abcdef0123456789"),
                            "X-Sdkman-Injected-CRLF" to listOf("zip\r\nX-Evil: 1"),
                            "X-Sdkman-Injected-Nul" to listOf("ok\u0000bad"),
                            "X-Sdkman-Injected-Esc" to listOf("ok\u001B[31m"),
                            "X-Sdkman-Injected-Del" to listOf("ok\u007Fbad"),
                            "X-Sdkman-Injected-C1" to listOf("ok\u0085bad"),
                            "X-Sdkman-Second-Bad" to listOf("clean", "bad\nbad"),
                            "X-Sdkman-Bad\nName" to listOf("value"),
                            "X-Other-Header" to listOf("ignored"),
                        ),
                    )
                assertEquals(
                    mapOf(
                        "X-Sdkman-ArchiveType" to "zip",
                        "X-Sdkman-Checksum-SHA-256" to "abcdef0123456789",
                    ),
                    extracted,
                )

                // Direct unit check for resolveBrokerArchiveType with control characters.
                assertEquals(
                    SdkmanArchiveType.Unknown to true,
                    JdkHttpSdkmanApiClient.resolveBrokerArchiveType(
                        headerValues = listOf("zip\r\n"),
                        resolvedTargetUrl = "https://cdn.example/kotlin.zip",
                        contentDisposition = "attachment; filename=\"kotlin.zip\"",
                    ),
                )

                // End-to-end broker resolve + downloadArtifact for blank-first, duplicate-identical, and conflicting headers.
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/2/broker/download/kotlin/1.0.0/linuxx64" -> {
                            // Blank-first conflicts with explicit value -> Unknown + hasExplicitArchiveTypeHeader=true.
                            exchange.responseHeaders.add("Location", "/cdn/kotlin-1.0.0.zip")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/2/broker/download/kotlin/2.0.0/linuxx64" -> {
                            // Duplicate-identical normalized values -> Zip + hasExplicitArchiveTypeHeader=true.
                            exchange.responseHeaders.add("Location", "/cdn/kotlin-2.0.0.bin")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "zip")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "  ZIP ")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/2/broker/download/kotlin/3.0.0/linuxx64" -> {
                            // Conflicting multi-value -> Unknown + hasExplicitArchiveTypeHeader=true.
                            exchange.responseHeaders.add("Location", "/cdn/kotlin-3.0.0.zip")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "zip")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "tar.gz")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/cdn/kotlin-1.0.0.zip", "/cdn/kotlin-2.0.0.bin", "/cdn/kotlin-3.0.0.zip" -> {
                            exchange.responseHeaders.add("Content-Disposition", "attachment; filename=\"kotlin.zip\"")
                            respondText(exchange, 200, "archive-bytes")
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { baseUrl ->
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )

                    val blankFirstSpec =
                        client.resolveBrokerDownload("kotlin", "1.0.0", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Unknown, blankFirstSpec.archiveType)
                    assertTrue(blankFirstSpec.hasExplicitArchiveTypeHeader)
                    val blankFirstDownload =
                        client.downloadArtifact(blankFirstSpec, tmpDir.resolve("blank-first.bin"), SdkmanConfig.Default, 5.seconds)
                    assertEquals(
                        SdkmanArchiveType.Unknown,
                        blankFirstDownload.resolvedArchiveType,
                        "Blank-first X-Sdkman-ArchiveType conflict must not fall back to URL or Content-Disposition suffix",
                    )

                    val duplicateSpec =
                        client.resolveBrokerDownload("kotlin", "2.0.0", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Zip, duplicateSpec.archiveType)
                    assertTrue(duplicateSpec.hasExplicitArchiveTypeHeader)
                    val duplicateDownload =
                        client.downloadArtifact(duplicateSpec, tmpDir.resolve("duplicate.bin"), SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Zip, duplicateDownload.resolvedArchiveType)

                    val conflictSpec =
                        client.resolveBrokerDownload("kotlin", "3.0.0", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Unknown, conflictSpec.archiveType)
                    assertTrue(conflictSpec.hasExplicitArchiveTypeHeader)
                    val conflictDownload =
                        client.downloadArtifact(conflictSpec, tmpDir.resolve("conflict.bin"), SdkmanConfig.Default, 5.seconds)
                    assertEquals(
                        SdkmanArchiveType.Unknown,
                        conflictDownload.resolvedArchiveType,
                        "Conflicting X-Sdkman-ArchiveType values must not fall back to URL or Content-Disposition suffix",
                    )
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsCaptivePortalHtmlOnValidateVersionAndCaptivePortalOrEmptyInvalidCsvOnFetchCandidateIds() =
        runBlocking {
            var contentType = "text/html; charset=UTF-8"
            var body = "valid"
            withMockServer({ exchange ->
                val bytes = body.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", contentType)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }) { baseUrl ->
                val client =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/2",
                        brokerApiBase = "$baseUrl/2/broker",
                    )

                // Captive-portal HTML with "valid" and "invalid" bodies on validateVersion.
                listOf("valid", "invalid").forEach { htmlBody ->
                    contentType = "text/html; charset=UTF-8"
                    body = htmlBody
                    val error =
                        assertFailsWith<SdkmanApiException>("validateVersion must reject text/html body '$htmlBody'") {
                            client.validateVersion("java", "21.0.5-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                        }
                    assertTrue(
                        causeChainContains(error) {
                            it is JdkHttpSdkmanApiClient.ServiceRejectionCause &&
                                it.reason == JdkHttpSdkmanApiClient.ServiceRejectionCause.Reason.CaptivePortal
                        },
                        "Expected CaptivePortal cause for validateVersion with text/html '$htmlBody', got: ${causeChainSummary(error)}",
                    )
                }

                // text/plain with HTML tags on validateVersion.
                contentType = "text/plain"
                body = "<html><body>valid</body></html>"
                val htmlTagError =
                    assertFailsWith<SdkmanApiException> {
                        client.validateVersion("java", "21.0.5-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                    }
                assertTrue(
                    causeChainContains(htmlTagError) {
                        it is JdkHttpSdkmanApiClient.ServiceRejectionCause &&
                            it.reason == JdkHttpSdkmanApiClient.ServiceRejectionCause.Reason.CaptivePortal
                    },
                )

                // Unexpected non-HTML token on validateVersion.
                contentType = "text/plain"
                body = "maybe"
                assertFailsWith<SdkmanApiException> {
                    client.validateVersion("java", "21.0.5-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                }

                // Captive-portal HTML on fetchCandidateIds (both text/html header and HTML tags in text/plain).
                listOf(
                    "text/html; charset=UTF-8" to "java,kotlin",
                    "text/plain" to "<title>Captive Portal</title>",
                ).forEach { (ct, payload) ->
                    contentType = ct
                    body = payload
                    val error =
                        assertFailsWith<SdkmanApiException>("fetchCandidateIds must reject captive portal ($ct / $payload)") {
                            client.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                        }
                    assertTrue(
                        causeChainContains(error) {
                            it is JdkHttpSdkmanApiClient.ServiceRejectionCause &&
                                it.reason == JdkHttpSdkmanApiClient.ServiceRejectionCause.Reason.CaptivePortal
                        },
                    )
                }

                // Empty and invalid CSV bodies on fetchCandidateIds.
                listOf("", "   ", ",,,", "java,INVALID_NAME", "java\nkotlin").forEach { badCsv ->
                    contentType = "text/plain"
                    body = badCsv
                    assertFailsWith<SdkmanApiException>("fetchCandidateIds must reject empty/invalid CSV '$badCsv'") {
                        client.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                    }
                }
            }
        }

    @Test
    fun validatesResolveProxyPercentDecodedControlsColonUsernameRawControlsUsernameOnlyAndImplicitPort80() {
        val rejectedCases =
            listOf(
                // Percent-encoded control chars in username
                "http://alice%0A:s3cr3t@proxy.corp.example:8080",
                "http://alice%00:s3cr3t@proxy.corp.example:8080",
                "http://alice%7F:s3cr3t@proxy.corp.example:8080",
                // Percent-encoded control chars in password
                "http://alice:s3cr3t%0D%0A@proxy.corp.example:8080",
                "http://alice:s3cr3t%00@proxy.corp.example:8080",
                "http://alice:s3cr3t%1B@proxy.corp.example:8080",
                "http://alice:s3cr3t%C2%85@proxy.corp.example:8080",
                // Colon in Basic username
                "http://alice%3Abob:s3cr3t@proxy.corp.example:8080",
                "http://alice%3Abob@proxy.corp.example:8080",
                // Raw control chars
                "http://alice:s3cr\net@proxy.corp.example:8080",
                "http://alice\u0000:s3cr3t@proxy.corp.example:8080",
                "http://proxy.corp.example:8080\r\n",
                // Invalid percent-encoding
                "http://alice%2G:s3cr3t@proxy.corp.example:8080",
                "http://alice:s3cr3t%2@proxy.corp.example:8080",
            )
        rejectedCases.forEach { rawProxy ->
            val error =
                assertFailsWith<SdkmanApiException>("Expected resolveProxy to reject: $rawProxy") {
                    JdkHttpSdkmanApiClient.resolveProxy(mapOf("HTTPS_PROXY" to rawProxy))
                }
            val combined = causeChainMessages(error)
            assertFalse("s3cr3t" in combined, "Proxy error leaked password for $rawProxy: $combined")
            assertFalse("alice" in combined, "Proxy error leaked username for $rawProxy: $combined")
            assertFalse(rawProxy in combined, "Proxy error echoed raw URL for $rawProxy: $combined")
        }

        // Colon inside password is permitted by RFC 7617.
        val colonInPassword =
            JdkHttpSdkmanApiClient.resolveProxy(
                mapOf("HTTPS_PROXY" to "http://alice:p%3Ass@proxy.corp.example:8080"),
            )
        assertNotNull(colonInPassword)
        assertEquals("alice", colonInPassword.username)
        assertEquals("p:ss", colonInPassword.password?.concatToString())
        colonInPassword.wipePassword()

        // Username-only userinfo (null password).
        val userOnly =
            JdkHttpSdkmanApiClient.resolveProxy(
                mapOf("HTTPS_PROXY" to "http://alice@proxy.corp.example:8080"),
            )
        assertNotNull(userOnly)
        assertEquals("alice", userOnly.username)
        assertNull(userOnly.password)
        assertEquals(8080, userOnly.port)

        // Implicit port 80 when no explicit port is provided.
        val implicitPort =
            JdkHttpSdkmanApiClient.resolveProxy(
                mapOf("HTTP_PROXY" to "http://proxy.corp.example"),
            )
        assertNotNull(implicitPort)
        assertEquals("proxy.corp.example", implicitPort.host)
        assertEquals(80, implicitPort.port)
        assertNull(implicitPort.username)
        assertNull(implicitPort.password)
    }

    @Test
    fun handlesTextRequestMultiHopRedirectsRedirectLoopsAndMissingLocationHeader() =
        runBlocking {
            withMockServer({ exchange ->
                when (exchange.requestURI.rawPath) {
                    "/chain/2/candidates/all" -> {
                        exchange.responseHeaders.add("Location", "/chain/hop2")
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }

                    "/chain/hop2" -> {
                        exchange.responseHeaders.add("Location", "/chain/final")
                        exchange.sendResponseHeaders(307, -1)
                        exchange.close()
                    }

                    "/chain/final" -> {
                        respondText(exchange, 200, "java,kotlin")
                    }

                    "/loop/2/candidates/all" -> {
                        exchange.responseHeaders.add("Location", "/loop/2/candidates/all")
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }

                    "/missing-loc/2/candidates/all" -> {
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }

                    else -> {
                        respondText(exchange, 404, "")
                    }
                }
            }) { baseUrl ->
                // 1. Valid multi-hop redirect chain (302 -> 307 -> 200).
                val chainClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/chain/2",
                        brokerApiBase = "$baseUrl/chain/2/broker",
                    )
                assertEquals(listOf("java", "kotlin"), chainClient.fetchCandidateIds(SdkmanConfig.Default, 5.seconds))

                // 2. Redirect loop > MAX_REDIRECT_HOPS.
                val loopClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/loop/2",
                        brokerApiBase = "$baseUrl/loop/2/broker",
                    )
                val loopErr =
                    assertFailsWith<SdkmanApiException> {
                        loopClient.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                    }
                assertEquals(302, loopErr.statusCode)
                assertTrue(loopErr.message.orEmpty().contains("Too many redirects", ignoreCase = true))

                // 3. 302 missing Location header.
                val missingLocClient =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "$baseUrl/missing-loc/2",
                        brokerApiBase = "$baseUrl/missing-loc/2/broker",
                    )
                val missingLocErr =
                    assertFailsWith<SdkmanApiException> {
                        missingLocClient.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
                    }
                assertEquals(302, missingLocErr.statusCode)
                assertTrue(missingLocErr.message.orEmpty().contains("Location", ignoreCase = true))
            }
        }

    @Test
    fun tracksProbeHealthRouteAcrossNoProxyRedirectsAndClassifiesTimeoutsAndNetworkExceptions() =
        runBlocking {
            // Direct unit checks for classifyConnectivityException.
            val classifierClient = JdkHttpSdkmanApiClient()
            assertEquals(
                ConnectivityOutcome.Timeout,
                classifierClient.classifyConnectivityException(HttpTimeoutException("request timed out"), usingProxy = false),
            )
            assertEquals(
                ConnectivityOutcome.Timeout,
                classifierClient.classifyConnectivityException(SocketTimeoutException("read timed out"), usingProxy = true),
            )
            assertEquals(
                ConnectivityOutcome.Service,
                classifierClient.classifyConnectivityException(UnknownHostException("api.sdkman.io"), usingProxy = false),
            )
            assertEquals(
                ConnectivityOutcome.Service,
                classifierClient.classifyConnectivityException(ConnectException("Connection refused"), usingProxy = true),
            )

            val expectedProxyAuth =
                "Basic " + Base64.getEncoder().encodeToString("alice:s3cr3t".toByteArray(StandardCharsets.UTF_8))
            val observedDirectOriginProxyAuth = AtomicReference<String?>("UNSET")
            val observedDirectOriginAuth = AtomicReference<String?>("UNSET")
            val releaseStalled = CountDownLatch(1)

            // Raw socket that accepts and never sends headers (for stalled-header timeout).
            val stalledHeaderSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            val stalledExecutor = Executors.newCachedThreadPool()
            stalledExecutor.execute {
                while (!stalledHeaderSocket.isClosed) {
                    val socket =
                        try {
                            stalledHeaderSocket.accept()
                        } catch (_: Exception) {
                            break
                        }
                    stalledExecutor.execute {
                        socket.use {
                            runCatching { releaseStalled.await(10, TimeUnit.SECONDS) }
                        }
                    }
                }
            }

            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/direct-ok" -> {
                            observedDirectOriginProxyAuth.set(exchange.requestHeaders.getFirst("Proxy-Authorization"))
                            observedDirectOriginAuth.set(exchange.requestHeaders.getFirst("Authorization"))
                            respondText(exchange, 200, "000000000000000000000000")
                        }

                        "/direct-401" -> {
                            observedDirectOriginProxyAuth.set(exchange.requestHeaders.getFirst("Proxy-Authorization"))
                            exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"origin\"")
                            respondText(exchange, 401, "Unauthorized")
                        }

                        "/direct-503" -> {
                            observedDirectOriginProxyAuth.set(exchange.requestHeaders.getFirst("Proxy-Authorization"))
                            respondText(exchange, 503, "Origin Unavailable")
                        }

                        "/direct-to-proxy-407/2/healthcheck" -> {
                            exchange.responseHeaders.add("Location", "http://localhost:80/proxied-407")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/direct-to-proxy-ok/2/healthcheck" -> {
                            exchange.responseHeaders.add("Location", "http://localhost:80/proxied-ok")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/stalled-body/2/healthcheck" -> {
                            exchange.sendResponseHeaders(200, 0)
                            exchange.responseBody.use { out ->
                                out.write("partial".toByteArray(StandardCharsets.UTF_8))
                                out.flush()
                                runCatching { releaseStalled.await(10, TimeUnit.SECONDS) }
                            }
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { originBase ->
                    withMockServer({ exchange ->
                        val auth = exchange.requestHeaders.getFirst("Proxy-Authorization")
                        val rawUri = exchange.requestURI.toString()
                        when {
                            rawUri.endsWith("/proxy-to-direct-ok/2/healthcheck") -> {
                                if (auth != expectedProxyAuth) {
                                    exchange.responseHeaders.add("Proxy-Authenticate", "Basic realm=\"zephyr-proxy\"")
                                    respondText(exchange, 407, "Proxy Auth Required")
                                } else {
                                    exchange.responseHeaders.add("Location", "$originBase/direct-ok")
                                    exchange.sendResponseHeaders(302, -1)
                                    exchange.close()
                                }
                            }

                            rawUri.endsWith("/proxy-to-direct-401/2/healthcheck") -> {
                                if (auth != expectedProxyAuth) {
                                    exchange.responseHeaders.add("Proxy-Authenticate", "Basic realm=\"zephyr-proxy\"")
                                    respondText(exchange, 407, "Proxy Auth Required")
                                } else {
                                    exchange.responseHeaders.add("Location", "$originBase/direct-401")
                                    exchange.sendResponseHeaders(302, -1)
                                    exchange.close()
                                }
                            }

                            rawUri.endsWith("/proxy-to-direct-503/2/healthcheck") -> {
                                if (auth != expectedProxyAuth) {
                                    exchange.responseHeaders.add("Proxy-Authenticate", "Basic realm=\"zephyr-proxy\"")
                                    respondText(exchange, 407, "Proxy Auth Required")
                                } else {
                                    exchange.responseHeaders.add("Location", "$originBase/direct-503")
                                    exchange.sendResponseHeaders(302, -1)
                                    exchange.close()
                                }
                            }

                            rawUri.endsWith("/proxied-407") -> {
                                exchange.responseHeaders.add("Proxy-Authenticate", "Basic realm=\"zephyr-proxy\"")
                                respondText(exchange, 407, "Proxy Auth Required")
                            }

                            rawUri.endsWith("/proxied-ok") -> {
                                if (auth != expectedProxyAuth) {
                                    exchange.responseHeaders.add("Proxy-Authenticate", "Basic realm=\"zephyr-proxy\"")
                                    respondText(exchange, 407, "Proxy Auth Required")
                                } else {
                                    respondText(exchange, 200, "000000000000000000000000")
                                }
                            }

                            else -> {
                                respondText(exchange, 404, "")
                            }
                        }
                    }) { proxyBase ->
                        val proxyPort = URI.create(proxyBase).port
                        val proxyEnv =
                            ProxyEnvironmentProvider {
                                mapOf(
                                    "HTTP_PROXY" to "http://alice:s3cr3t@127.0.0.1:$proxyPort",
                                    "NO_PROXY" to "127.0.0.1",
                                )
                            }

                        // 1. Proxy -> NO_PROXY origin (200 OK): route updates to Direct and Proxy-Authorization is never forwarded.
                        val proxyToDirectOk =
                            JdkHttpSdkmanApiClient(
                                candidatesApiBase = "http://localhost:80/proxy-to-direct-ok/2",
                                brokerApiBase = "http://localhost:80/proxy-to-direct-ok/2/broker",
                                proxyEnvironmentProvider = proxyEnv,
                            ).probeHealth(SdkmanConfig.Default, 5.seconds)
                        assertEquals(ConnectivityRouteKind.Direct, proxyToDirectOk.route)
                        assertEquals(ConnectivityOutcome.Online, proxyToDirectOk.outcome)
                        assertNull(
                            observedDirectOriginProxyAuth.get(),
                            "Proxy-Authorization must never be forwarded after redirect to NO_PROXY origin",
                        )
                        assertNull(observedDirectOriginAuth.get())

                        // 2. Proxy -> NO_PROXY origin (401 Unauthorized): route updates to Direct and does not misclassify as ProxyAuthentication.
                        observedDirectOriginProxyAuth.set("UNSET")
                        val proxyToDirect401 =
                            JdkHttpSdkmanApiClient(
                                candidatesApiBase = "http://localhost:80/proxy-to-direct-401/2",
                                brokerApiBase = "http://localhost:80/proxy-to-direct-401/2/broker",
                                proxyEnvironmentProvider = proxyEnv,
                            ).probeHealth(SdkmanConfig.Default, 5.seconds)
                        assertEquals(ConnectivityRouteKind.Direct, proxyToDirect401.route)
                        assertEquals(
                            ConnectivityOutcome.Service,
                            proxyToDirect401.outcome,
                            "Redirected NO_PROXY origin 401 must classify as Service",
                        )
                        assertNull(
                            observedDirectOriginProxyAuth.get(),
                            "Proxy-Authorization must never be forwarded to NO_PROXY origin on 401 path",
                        )

                        // 2b. Proxy -> NO_PROXY origin (503 Service Unavailable): route updates to Direct and outcome is Service.
                        observedDirectOriginProxyAuth.set("UNSET")
                        val proxyToDirect503 =
                            JdkHttpSdkmanApiClient(
                                candidatesApiBase = "http://localhost:80/proxy-to-direct-503/2",
                                brokerApiBase = "http://localhost:80/proxy-to-direct-503/2/broker",
                                proxyEnvironmentProvider = proxyEnv,
                            ).probeHealth(SdkmanConfig.Default, 5.seconds)
                        assertEquals(ConnectivityRouteKind.Direct, proxyToDirect503.route)
                        assertEquals(ConnectivityOutcome.Service, proxyToDirect503.outcome)
                        assertNull(observedDirectOriginProxyAuth.get())

                        // 3. Direct (NO_PROXY) -> Proxied host (407): route updates to Proxy and outcome is ProxyAuthentication.
                        val directToProxy407 =
                            JdkHttpSdkmanApiClient(
                                candidatesApiBase = "$originBase/direct-to-proxy-407/2",
                                brokerApiBase = "$originBase/direct-to-proxy-407/2/broker",
                                proxyEnvironmentProvider = proxyEnv,
                            ).probeHealth(SdkmanConfig.Default, 5.seconds)
                        assertEquals(ConnectivityRouteKind.Proxy, directToProxy407.route)
                        assertEquals(ConnectivityOutcome.ProxyAuthentication, directToProxy407.outcome)

                        // 4. Direct (NO_PROXY) -> Proxied host (200 OK): route updates to Proxy and outcome is Online.
                        val directToProxyOk =
                            JdkHttpSdkmanApiClient(
                                candidatesApiBase = "$originBase/direct-to-proxy-ok/2",
                                brokerApiBase = "$originBase/direct-to-proxy-ok/2/broker",
                                proxyEnvironmentProvider = proxyEnv,
                            ).probeHealth(SdkmanConfig.Default, 5.seconds)
                        assertEquals(ConnectivityRouteKind.Proxy, directToProxyOk.route)
                        assertEquals(ConnectivityOutcome.Online, directToProxyOk.outcome)

                        // 5. Stalled-header timeout on probeHealth yields ConnectivityOutcome.Timeout.
                        val stalledHeaderHealth =
                            JdkHttpSdkmanApiClient(
                                candidatesApiBase = "http://127.0.0.1:${stalledHeaderSocket.localPort}/2",
                                brokerApiBase = "http://127.0.0.1:${stalledHeaderSocket.localPort}/2/broker",
                            ).probeHealth(SdkmanConfig.Default, 300.milliseconds)
                        assertEquals(ConnectivityRouteKind.Direct, stalledHeaderHealth.route)
                        assertEquals(ConnectivityOutcome.Timeout, stalledHeaderHealth.outcome)

                        // 6. Stalled-body timeout on probeHealth yields ConnectivityOutcome.Timeout.
                        val stalledBodyHealth =
                            JdkHttpSdkmanApiClient(
                                candidatesApiBase = "$originBase/stalled-body/2",
                                brokerApiBase = "$originBase/stalled-body/2/broker",
                            ).probeHealth(SdkmanConfig.Default, 300.milliseconds)
                        assertEquals(ConnectivityRouteKind.Direct, stalledBodyHealth.route)
                        assertEquals(ConnectivityOutcome.Timeout, stalledBodyHealth.outcome)
                    }
                }
            } finally {
                releaseStalled.countDown()
                stalledHeaderSocket.close()
                stalledExecutor.shutdownNow()
            }
        }

    @Test
    fun rejectsAuthenticatedHttpsConnect407WrongCredentialsWithoutRetries() =
        runBlocking {
            val expectedWrongAuth =
                "Basic " + Base64.getEncoder().encodeToString("alice:wrongpass".toByteArray(StandardCharsets.UTF_8))
            val connectHits = AtomicInteger(0)
            val observedProxyAuth = AtomicReference<String?>(null)
            val proxySocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            val executor = Executors.newCachedThreadPool()
            val running = CompletableDeferred<Unit>()
            executor.execute {
                running.complete(Unit)
                while (!proxySocket.isClosed) {
                    val socket =
                        try {
                            proxySocket.accept()
                        } catch (_: Exception) {
                            break
                        }
                    executor.execute {
                        socket.use { conn ->
                            val (requestLine, headers) = readHttpRequestLineAndHeaderMap(conn.getInputStream())
                            if (requestLine.startsWith("CONNECT ")) {
                                connectHits.incrementAndGet()
                                headers["proxy-authorization"]?.let { observedProxyAuth.set(it) }
                            }
                            val response =
                                "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                    "Proxy-Authenticate: Basic realm=\"zephyr-wrong-creds-test\"\r\n" +
                                    "Content-Length: 0\r\n" +
                                    "Connection: close\r\n\r\n"
                            conn.getOutputStream().write(response.toByteArray(StandardCharsets.UTF_8))
                            conn.getOutputStream().flush()
                        }
                    }
                }
            }
            try {
                running.await()
                val proxyPort = proxySocket.localPort
                val client =
                    JdkHttpSdkmanApiClient(
                        candidatesApiBase = "https://127.0.0.1:4443/2",
                        brokerApiBase = "https://127.0.0.1:4443/2/broker",
                        proxyEnvironmentProvider =
                            ProxyEnvironmentProvider {
                                mapOf("HTTPS_PROXY" to "http://alice:wrongpass@127.0.0.1:$proxyPort")
                            },
                    )

                // Baseline with retryCount = 0.
                val noRetryHealth = client.probeHealth(SdkmanConfig(retryCount = 0, retryMaxTimeSeconds = 10), 5.seconds)
                assertEquals(ConnectivityRouteKind.Proxy, noRetryHealth.route)
                assertEquals(ConnectivityOutcome.ProxyAuthentication, noRetryHealth.outcome)
                val baselineHits = connectHits.get()
                assertTrue(baselineHits >= 1, "Expected at least one CONNECT attempt")
                assertEquals(
                    expectedWrongAuth,
                    observedProxyAuth.get(),
                    "Expected Proxy-Authorization to match configured credentials on HTTPS CONNECT",
                )

                // With retryCount = 3, our retry loop must perform zero retries (same CONNECT count as retryCount = 0).
                connectHits.set(0)
                val withRetriesHealth = client.probeHealth(SdkmanConfig(retryCount = 3, retryMaxTimeSeconds = 10), 5.seconds)
                assertEquals(ConnectivityRouteKind.Proxy, withRetriesHealth.route)
                assertEquals(ConnectivityOutcome.ProxyAuthentication, withRetriesHealth.outcome)
                assertEquals(
                    baselineHits,
                    connectHits.get(),
                    "Authenticated HTTPS CONNECT 407 wrong-credentials rejection must perform zero application retries",
                )

                // Also verify fetchCandidateIds fails closed without retrying CONNECT 407.
                connectHits.set(0)
                assertFailsWith<SdkmanApiException> {
                    client.fetchCandidateIds(SdkmanConfig(retryCount = 3, retryMaxTimeSeconds = 10), 5.seconds)
                }
                assertEquals(
                    baselineHits,
                    connectHits.get(),
                    "fetchCandidateIds must perform zero application retries on authenticated HTTPS CONNECT 407",
                )
            } finally {
                proxySocket.close()
                executor.shutdownNow()
            }
        }

    @Test
    fun tunnelsAuthenticatedHttpsConnectWithBasicProxyAuthWithoutForwardingToOrigin() =
        runBlocking {
            val expectedProxyAuth =
                "Basic " + Base64.getEncoder().encodeToString("alice:s3cr3t".toByteArray(StandardCharsets.UTF_8))
            val tlsFixture = createLoopbackTlsFixture()
            val connectHits = AtomicInteger(0)
            val observedConnectProxyAuth = AtomicReference<String?>(null)
            val originHits = AtomicInteger(0)
            val observedOriginProxyAuth = AtomicReference<String?>("UNSET")
            val observedOriginAuth = AtomicReference<String?>("UNSET")

            val proxySocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            val proxyExecutor = Executors.newCachedThreadPool()
            val proxyRunning = CompletableDeferred<Unit>()

            try {
                withMockHttpsServer(
                    sslContext = tlsFixture.serverSslContext,
                    handler = { exchange ->
                        originHits.incrementAndGet()
                        observedOriginProxyAuth.set(exchange.requestHeaders.getFirst("Proxy-Authorization"))
                        observedOriginAuth.set(exchange.requestHeaders.getFirst("Authorization"))
                        respondText(exchange, 200, "000000000000000000000000")
                    },
                ) { httpsBaseUrl ->
                    val originPort = URI.create(httpsBaseUrl).port
                    proxyExecutor.execute {
                        proxyRunning.complete(Unit)
                        while (!proxySocket.isClosed) {
                            val clientConn =
                                try {
                                    proxySocket.accept()
                                } catch (_: Exception) {
                                    break
                                }
                            proxyExecutor.execute {
                                clientConn.use { conn ->
                                    val (requestLine, headers) = readHttpRequestLineAndHeaderMap(conn.getInputStream())
                                    if (!requestLine.startsWith("CONNECT ")) {
                                        val bad = "HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                        conn.getOutputStream().write(bad.toByteArray(StandardCharsets.UTF_8))
                                        conn.getOutputStream().flush()
                                        return@use
                                    }
                                    connectHits.incrementAndGet()
                                    val auth = headers["proxy-authorization"]
                                    if (auth != expectedProxyAuth) {
                                        val challenge =
                                            "HTTP/1.1 407 Proxy Authentication Required\r\n" +
                                                "Proxy-Authenticate: Basic realm=\"zephyr-tunnel-test\"\r\n" +
                                                "Content-Length: 0\r\n" +
                                                "Connection: close\r\n\r\n"
                                        conn.getOutputStream().write(challenge.toByteArray(StandardCharsets.UTF_8))
                                        conn.getOutputStream().flush()
                                        return@use
                                    }
                                    observedConnectProxyAuth.set(auth)
                                    Socket("127.0.0.1", originPort).use { upstream ->
                                        conn
                                            .getOutputStream()
                                            .write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                                        conn.getOutputStream().flush()
                                        val upstreamToClient =
                                            proxyExecutor.submit {
                                                runCatching {
                                                    upstream.getInputStream().copyTo(conn.getOutputStream())
                                                    conn.shutdownOutput()
                                                }
                                            }
                                        runCatching {
                                            conn.getInputStream().copyTo(upstream.getOutputStream())
                                            upstream.shutdownOutput()
                                        }
                                        runCatching { upstreamToClient.get(5, TimeUnit.SECONDS) }
                                    }
                                }
                            }
                        }
                    }

                    proxyRunning.await()
                    val proxyPort = proxySocket.localPort
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$httpsBaseUrl/2",
                            brokerApiBase = "$httpsBaseUrl/2/broker",
                            proxyEnvironmentProvider =
                                ProxyEnvironmentProvider {
                                    mapOf("HTTPS_PROXY" to "http://alice:s3cr3t@127.0.0.1:$proxyPort")
                                },
                            sslContext = tlsFixture.clientSslContext,
                        )

                    val health = client.probeHealth(SdkmanConfig.Default, 5.seconds)
                    assertEquals(ConnectivityRouteKind.Proxy, health.route)
                    assertEquals(ConnectivityOutcome.Online, health.outcome)
                    assertEquals(
                        expectedProxyAuth,
                        observedConnectProxyAuth.get(),
                        "Expected Proxy-Authorization: Basic on HTTPS CONNECT",
                    )
                    assertTrue(connectHits.get() >= 2, "Expected 407 challenge followed by authenticated CONNECT tunnel")
                    assertEquals(1, originHits.get(), "Expected tunneled HTTPS origin to receive exactly one request")
                    assertNull(
                        observedOriginProxyAuth.get(),
                        "Proxy-Authorization must never be forwarded to the tunneled HTTPS origin",
                    )
                    assertNull(
                        observedOriginAuth.get(),
                        "Origin must not receive unexpected Authorization header",
                    )
                }
            } finally {
                proxySocket.close()
                proxyExecutor.shutdownNow()
            }
        }

    @Test
    fun classifiesProxiedAndNoProxyBypassedOrigin401AsServiceWithZeroRetries() =
        runBlocking {
            val expectedProxyAuth =
                "Basic " + Base64.getEncoder().encodeToString("alice:s3cr3t".toByteArray(StandardCharsets.UTF_8))
            val proxyHits = AtomicInteger(0)
            val originHits = AtomicInteger(0)
            val observedProxyAuth = AtomicReference<String?>(null)
            val observedOriginProxyAuth = AtomicReference<String?>("UNSET")

            // Direct unit check for ScopedProxyAuthenticator per-hop rejection tracking.
            val trackedProxy =
                JdkHttpSdkmanApiClient.ResolvedProxy(
                    host = "127.0.0.1",
                    port = 8080,
                    username = "alice",
                    password = "s3cr3t".toCharArray(),
                    noProxyHosts = emptySet(),
                )
            val authenticator = JdkHttpSdkmanApiClient.ScopedProxyAuthenticator(trackedProxy)
            assertEquals(emptySet(), authenticator.rejectedRequestorTypes())
            assertNull(
                authenticator.requestPasswordAuthenticationInstance(
                    "127.0.0.1",
                    null,
                    8080,
                    "http",
                    "origin",
                    "Basic",
                    null,
                    Authenticator.RequestorType.SERVER,
                ),
            )
            assertEquals(setOf(Authenticator.RequestorType.SERVER), authenticator.rejectedRequestorTypes())
            authenticator.clearRejectedRequestors()
            assertEquals(emptySet(), authenticator.rejectedRequestorTypes())
            assertNull(
                authenticator.requestPasswordAuthenticationInstance(
                    "127.0.0.1",
                    null,
                    9999,
                    "http",
                    "proxy",
                    "Basic",
                    null,
                    Authenticator.RequestorType.PROXY,
                ),
            )
            assertEquals(setOf(Authenticator.RequestorType.PROXY), authenticator.rejectedRequestorTypes())
            trackedProxy.wipePassword()

            withMockServer({ exchange ->
                originHits.incrementAndGet()
                observedOriginProxyAuth.set(exchange.requestHeaders.getFirst("Proxy-Authorization"))
                exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"origin-realm\"")
                respondText(exchange, 401, "Origin Unauthorized")
            }) { originBase ->
                withMockServer({ exchange ->
                    proxyHits.incrementAndGet()
                    val proxyAuth = exchange.requestHeaders.getFirst("Proxy-Authorization")
                    if (proxyAuth != expectedProxyAuth) {
                        exchange.responseHeaders.add("Proxy-Authenticate", "Basic realm=\"proxy-realm\"")
                        respondText(exchange, 407, "Proxy Auth Required")
                    } else {
                        observedProxyAuth.set(proxyAuth)
                        // Simulate authenticated proxy forwarding the request to origin, which returns 401.
                        originHits.incrementAndGet()
                        observedOriginProxyAuth.set(null)
                        exchange.responseHeaders.add("WWW-Authenticate", "Basic realm=\"origin-realm\"")
                        respondText(exchange, 401, "Origin Unauthorized")
                    }
                }) { proxyBase ->
                    val proxyPort = URI.create(proxyBase).port
                    val retryConfig = SdkmanConfig(retryCount = 3, retryMaxTimeSeconds = 10)

                    // 1. Proxied route with origin 401 -> Proxy route + ConnectivityOutcome.Service with zero retries.
                    val proxiedClient =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$originBase/2",
                            brokerApiBase = "$originBase/2/broker",
                            proxyEnvironmentProvider =
                                ProxyEnvironmentProvider {
                                    mapOf("HTTP_PROXY" to "http://alice:s3cr3t@127.0.0.1:$proxyPort")
                                },
                        )
                    val proxiedHealth = proxiedClient.probeHealth(retryConfig, 5.seconds)
                    assertEquals(ConnectivityRouteKind.Proxy, proxiedHealth.route)
                    assertEquals(ConnectivityOutcome.Service, proxiedHealth.outcome)
                    assertEquals(expectedProxyAuth, observedProxyAuth.get())
                    assertEquals(1, originHits.get(), "Proxied origin 401 must perform zero retries on probeHealth")

                    originHits.set(0)
                    val proxiedApiError =
                        assertFailsWith<SdkmanApiException> {
                            proxiedClient.fetchCandidateIds(retryConfig, 5.seconds)
                        }
                    assertEquals(401, proxiedApiError.statusCode)
                    assertEquals(1, originHits.get(), "Proxied origin 401 must perform zero retries on API calls")

                    // 2. NO_PROXY-bypassed route with credentialed proxy configured and origin 401 -> Direct + Service, zero retries.
                    originHits.set(0)
                    val proxyHitsBeforeBypass = proxyHits.get()
                    val bypassedClient =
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
                    val bypassedHealth = bypassedClient.probeHealth(retryConfig, 5.seconds)
                    assertEquals(ConnectivityRouteKind.Direct, bypassedHealth.route)
                    assertEquals(ConnectivityOutcome.Service, bypassedHealth.outcome)
                    assertEquals(proxyHitsBeforeBypass, proxyHits.get(), "NO_PROXY bypass must not contact proxy")
                    assertEquals(1, originHits.get(), "NO_PROXY-bypassed origin 401 must perform zero retries on probeHealth")
                    assertNull(observedOriginProxyAuth.get())

                    originHits.set(0)
                    val bypassedApiError =
                        assertFailsWith<SdkmanApiException> {
                            bypassedClient.fetchCandidateIds(retryConfig, 5.seconds)
                        }
                    assertEquals(401, bypassedApiError.statusCode)
                    assertEquals(1, originHits.get(), "NO_PROXY-bypassed origin 401 must perform zero retries on API calls")
                }
            }
        }

    @Test
    fun rejectsSymlinkedAncestorMissingParentFileParentAndDirectoryDestinationBeforeNetwork() =
        runBlocking {
            val tmpDir = sdkmanTestDirectory("sdkman-http-dest-boundaries-")
            val serverHits = AtomicInteger(0)
            try {
                withMockServer({ exchange ->
                    serverHits.incrementAndGet()
                    respondText(exchange, 200, "archive-bytes")
                }) { baseUrl ->
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )
                    val spec =
                        BrokerDownloadSpec(
                            candidate = "kotlin",
                            version = "2.5.0",
                            platform = SdkmanPlatform.LinuxX64,
                            downloadUrl = "$baseUrl/ok.zip",
                            archiveType = SdkmanArchiveType.Zip,
                        )

                    // 1. Symlinked intermediate ancestor directory (symlink-mid/real-sub/archive.zip).
                    val outsideRoot = tmpDir.resolve("outside-root")
                    val realSubDir = outsideRoot.resolve("real-sub")
                    Files.createDirectories(realSubDir)
                    val symlinkMid = tmpDir.resolve("symlink-mid")
                    Files.createSymbolicLink(symlinkMid, outsideRoot)
                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(
                            spec,
                            symlinkMid.resolve("real-sub").resolve("archive.zip"),
                            SdkmanConfig.Default,
                            5.seconds,
                        )
                    }
                    assertFalse(Files.exists(realSubDir.resolve("archive.zip")))

                    // 2. Missing parent directory.
                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(
                            spec,
                            tmpDir.resolve("missing-parent").resolve("archive.zip"),
                            SdkmanConfig.Default,
                            5.seconds,
                        )
                    }

                    // 3. Regular file used as parent path.
                    val fileAsParent = tmpDir.resolve("regular-file")
                    Files.writeString(fileAsParent, "not-a-directory")
                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(
                            spec,
                            fileAsParent.resolve("archive.zip"),
                            SdkmanConfig.Default,
                            5.seconds,
                        )
                    }

                    // 4. Existing directory used as destination path.
                    val existingDir = tmpDir.resolve("existing-dir")
                    Files.createDirectories(existingDir)
                    assertFailsWith<SdkmanApiException> {
                        client.downloadArtifact(spec, existingDir, SdkmanConfig.Default, 5.seconds)
                    }

                    assertEquals(0, serverHits.get(), "All invalid download destinations must fail before any HTTP request")
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun ignoresHostTldArchiveSuffixesAndHandlesUnencodedPathsInUrlFilenameHint() {
        val ignoredHostTldAndDirectoryUrls =
            listOf(
                "https://downloads.zip",
                "https://downloads.zip/",
                "https://downloads.zip?file=artifact.zip",
                "https://downloads.zip#artifact.zip",
                "https://mirror.xz",
                "https://mirror.xz/",
                "https://downloads.zip/releases/folder.zip/",
                "https://mirror.xz/releases/folder.tar.gz/",
                "https://bad host.zip",
                "mailto:user@downloads.zip",
            )
        ignoredHostTldAndDirectoryUrls.forEach { url ->
            assertEquals(
                SdkmanArchiveType.Unknown,
                SdkmanArchiveType.fromHeaderOrUrl(headerValue = null, url = url),
                "Host TLD or directory URL must not match archive extension: $url",
            )
        }

        assertEquals(
            SdkmanArchiveType.TarGz,
            SdkmanArchiveType.fromHeaderOrUrl(
                headerValue = null,
                url = "https://downloads.zip/releases/kotlin-2.5.0.tar.gz?sig=abc",
            ),
        )
        assertEquals(
            SdkmanArchiveType.Zip,
            SdkmanArchiveType.fromHeaderOrUrl(
                headerValue = null,
                url = "https://mirror.xz/releases/jdk-21.zip#frag",
            ),
        )
        assertEquals(
            SdkmanArchiveType.Zip,
            SdkmanArchiveType.fromHeaderOrUrl(
                headerValue = null,
                url = "https://downloads.zip/releases/jdk 21.zip?sig=1",
            ),
        )
    }

    @Test
    fun rejectsNonHttpsProductionBaseUrlsBeforeProxyLookupOrHttpClientAllocation() =
        runBlocking {
            val providerCalls = AtomicInteger(0)
            val client =
                JdkHttpSdkmanApiClient(
                    candidatesApiBase = "http://api.sdkman.io/2",
                    brokerApiBase = "http://api.sdkman.io/2/broker",
                    proxyEnvironmentProvider =
                        ProxyEnvironmentProvider {
                            providerCalls.incrementAndGet()
                            throw AssertionError("proxyEnvironmentProvider must not be invoked for invalid non-HTTPS production URLs")
                        },
                )

            val health = client.probeHealth(SdkmanConfig.Default, 5.seconds)
            assertEquals(ConnectivityRouteKind.Direct, health.route)
            assertEquals(ConnectivityOutcome.Service, health.outcome)

            assertFailsWith<SdkmanApiException> {
                client.fetchCandidateIds(SdkmanConfig.Default, 5.seconds)
            }
            assertFailsWith<SdkmanApiException> {
                client.fetchCandidatesCatalogRaw(SdkmanConfig.Default, 5.seconds)
            }
            assertFailsWith<SdkmanApiException> {
                client.fetchDefaultVersion("java", SdkmanConfig.Default, 5.seconds)
            }
            assertFailsWith<SdkmanApiException> {
                client.validateVersion("java", "21.0.5-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
            }
            assertFailsWith<SdkmanApiException> {
                client.fetchAllVersions("java", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
            }
            assertFailsWith<SdkmanApiException> {
                client.fetchVersionsListRaw(
                    candidate = "java",
                    platform = SdkmanPlatform.LinuxX64,
                    current = null,
                    installed = emptyList(),
                    config = SdkmanConfig.Default,
                    timeout = 5.seconds,
                )
            }
            assertFailsWith<SdkmanApiException> {
                client.resolveBrokerDownload("java", "21.0.5-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
            }
            assertEquals(0, providerCalls.get(), "Non-HTTPS production endpoints must fail closed before proxy environment lookup")
        }

    @Test
    fun fallsBackFromMissingOrBlankBrokerArchiveHeaderRejectsMalformedProxyUserinfoAndHostlessRedirects() =
        runBlocking {
            // 1. Malformed percent-encoding in proxy userinfo (%ZZ and truncated %2 in username and password).
            listOf(
                "http://alice%ZZ:s3cr3t@proxy.corp.example:8080",
                "http://alice%2:s3cr3t@proxy.corp.example:8080",
                "http://alice:s3cr3t%ZZ@proxy.corp.example:8080",
                "http://alice:s3cr3t%2@proxy.corp.example:8080",
            ).forEach { rawProxy ->
                val error =
                    assertFailsWith<SdkmanApiException>("Expected malformed percent-encoding rejection for $rawProxy") {
                        JdkHttpSdkmanApiClient.resolveProxy(mapOf("HTTPS_PROXY" to rawProxy))
                    }
                val combined = causeChainMessages(error)
                assertFalse("s3cr3t" in combined, "Proxy error leaked password for $rawProxy: $combined")
                assertFalse("alice" in combined, "Proxy error leaked username for $rawProxy: $combined")
                assertFalse(rawProxy in combined, "Proxy error echoed raw URL for $rawProxy: $combined")
            }

            // 2. Missing/blank X-Sdkman-ArchiveType broker fallback + hostless redirect URI -> UnsafeRedirect.
            val tmpDir = sdkmanTestDirectory("sdkman-http-fallback-hostless-")
            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/2/broker/download/java/21.0.5-tem/linuxx64" -> {
                            exchange.responseHeaders.add("Location", "/cdn/hop1/artifact")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/cdn/hop1/artifact" -> {
                            exchange.responseHeaders.add("Location", "/cdn/final/jdk-21.0.5-tem.tar.gz?sig=secret")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/cdn/final/jdk-21.0.5-tem.tar.gz" -> {
                            respondText(exchange, 200, "tar-gz-bytes")
                        }

                        "/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                            exchange.responseHeaders.add("Location", "/cdn/extensionless-kotlin")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "   ")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/cdn/extensionless-kotlin" -> {
                            exchange.responseHeaders.add("Content-Disposition", "attachment; filename=\"kotlin-2.5.0.zip\"")
                            respondText(exchange, 200, "zip-bytes")
                        }

                        "/redirect-hostless-https" -> {
                            exchange.responseHeaders.add("Location", "https:///no-host/file.zip")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/redirect-hostless-file" -> {
                            exchange.responseHeaders.add("Location", "file:///etc/passwd")
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        else -> {
                            respondText(exchange, 404, "")
                        }
                    }
                }) { baseUrl ->
                    val client =
                        JdkHttpSdkmanApiClient(
                            candidatesApiBase = "$baseUrl/2",
                            brokerApiBase = "$baseUrl/2/broker",
                        )

                    val missingHeaderSpec =
                        client.resolveBrokerDownload("java", "21.0.5-tem", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Unknown, missingHeaderSpec.archiveType)
                    assertFalse(missingHeaderSpec.hasExplicitArchiveTypeHeader)
                    val missingHeaderDl =
                        client.downloadArtifact(
                            missingHeaderSpec,
                            tmpDir.resolve("missing-header.bin"),
                            SdkmanConfig.Default,
                            5.seconds,
                        )
                    assertEquals(SdkmanArchiveType.TarGz, missingHeaderDl.resolvedArchiveType)

                    val blankHeaderSpec =
                        client.resolveBrokerDownload("kotlin", "2.5.0", SdkmanPlatform.LinuxX64, SdkmanConfig.Default, 5.seconds)
                    assertEquals(SdkmanArchiveType.Unknown, blankHeaderSpec.archiveType)
                    assertFalse(blankHeaderSpec.hasExplicitArchiveTypeHeader)
                    val blankHeaderDl =
                        client.downloadArtifact(
                            blankHeaderSpec,
                            tmpDir.resolve("blank-header.bin"),
                            SdkmanConfig.Default,
                            5.seconds,
                        )
                    assertEquals(SdkmanArchiveType.Zip, blankHeaderDl.resolvedArchiveType)

                    listOf("$baseUrl/redirect-hostless-https", "$baseUrl/redirect-hostless-file").forEachIndexed { idx, url ->
                        val hostlessError =
                            assertFailsWith<SdkmanApiException>("Expected hostless redirect rejection for $url") {
                                client.downloadArtifact(
                                    missingHeaderSpec.copy(downloadUrl = url),
                                    tmpDir.resolve("hostless-$idx.bin"),
                                    SdkmanConfig.Default,
                                    5.seconds,
                                )
                            }
                        assertTrue(
                            causeChainContains(hostlessError) {
                                it is JdkHttpSdkmanApiClient.ServiceRejectionCause &&
                                    it.reason == JdkHttpSdkmanApiClient.ServiceRejectionCause.Reason.UnsafeRedirect
                            },
                            "Expected UnsafeRedirect cause for hostless redirect $url, got: ${causeChainSummary(hostlessError)}",
                        )
                    }
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    private fun readHttpRequestLineAndHeaderMap(input: InputStream): Pair<String, Map<String, String>> {
        val buf = ByteArrayOutputStream()
        var prev = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            buf.write(b)
            if (prev == '\n'.code && b == '\r'.code) {
                input.read()
                break
            }
            if (buf.size() > 8192) break
            prev = b
        }
        val lines = buf.toString(StandardCharsets.UTF_8).lines()
        val requestLine = lines.firstOrNull().orEmpty()
        val headers = linkedMapOf<String, String>()
        lines.drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
        }
        return requestLine to headers
    }

    private fun readHttpRequestLineAndHeaders(input: java.io.InputStream): String {
        val buf = ByteArrayOutputStream()
        var prev = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            buf.write(b)
            if (prev == '\n'.code && b == '\r'.code) {
                input.read()
                break
            }
            if (buf.size() > 8192) break
            prev = b
        }
        return buf
            .toString(StandardCharsets.UTF_8)
            .lineSequence()
            .firstOrNull()
            .orEmpty()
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

    private suspend fun withMockHttpsServer(
        sslContext: SSLContext = createLoopbackTlsFixture().serverSslContext,
        onTlsConfigure: () -> Unit = {},
        handler: (HttpExchange) -> Unit,
        block: suspend (String) -> Unit,
    ) {
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.httpsConfigurator =
            object : HttpsConfigurator(sslContext) {
                override fun configure(params: HttpsParameters) {
                    onTlsConfigure()
                    super.configure(params)
                }
            }
        server.createContext("/") { exchange -> handler(exchange) }
        server.start()
        try {
            block("https://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private data class LoopbackTlsFixture(
        val serverSslContext: SSLContext,
        val clientSslContext: SSLContext,
    )

    private fun createLoopbackTlsFixture(): LoopbackTlsFixture {
        val keyPair =
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val sha256WithRsaOid =
            derTlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B))
        val sigAlg = derSequence(sha256WithRsaOid, derTlv(0x05, ByteArray(0)))
        val cnOid = derTlv(0x06, byteArrayOf(0x55, 0x04, 0x03))
        val cnValue = derTlv(0x0C, "localhost".toByteArray(StandardCharsets.UTF_8))
        val name = derSequence(derTlv(0x31, derSequence(cnOid, cnValue)))
        val validity =
            derSequence(
                derTlv(0x17, "200101000000Z".toByteArray(StandardCharsets.US_ASCII)),
                derTlv(0x17, "491231235959Z".toByteArray(StandardCharsets.US_ASCII)),
            )
        val sanOid = derTlv(0x06, byteArrayOf(0x55, 0x1D, 0x11))
        val sanValue =
            derSequence(
                derTlv(0x82, "localhost".toByteArray(StandardCharsets.US_ASCII)),
                derTlv(0x87, byteArrayOf(127, 0, 0, 1)),
            )
        val extensions = derTlv(0xA3, derSequence(derSequence(sanOid, derTlv(0x04, sanValue))))
        val tbsCert =
            derSequence(
                derTlv(0xA0, derTlv(0x02, byteArrayOf(0x02))),
                derTlv(0x02, byteArrayOf(0x01)),
                sigAlg,
                name,
                validity,
                name,
                keyPair.public.encoded,
                extensions,
            )
        val signatureBytes =
            Signature.getInstance("SHA256withRSA").run {
                initSign(keyPair.private)
                update(tbsCert)
                sign()
            }
        val certDer = derSequence(tbsCert, sigAlg, derTlv(0x03, byteArrayOf(0x00) + signatureBytes))
        val cert =
            CertificateFactory
                .getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(certDer)) as X509Certificate

        val password = "changeit".toCharArray()
        val keyStore =
            KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("loopback", keyPair.private, password, arrayOf(cert))
            }
        val kmf =
            KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore, password)
            }
        val serverSslContext =
            SSLContext.getInstance("TLS").apply {
                init(kmf.keyManagers, null, null)
            }

        val trustStore =
            KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("loopback", cert)
            }
        val tmf =
            TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(trustStore)
            }
        val clientSslContext =
            SSLContext.getInstance("TLS").apply {
                init(null, tmf.trustManagers, null)
            }
        return LoopbackTlsFixture(
            serverSslContext = serverSslContext,
            clientSslContext = clientSslContext,
        )
    }

    private fun derSequence(vararg elements: ByteArray): ByteArray {
        val content = ByteArrayOutputStream()
        elements.forEach { content.write(it) }
        return derTlv(0x30, content.toByteArray())
    }

    private fun derTlv(
        tag: Int,
        value: ByteArray,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = value.size
        when {
            len < 0x80 -> {
                out.write(len)
            }

            len <= 0xFF -> {
                out.write(0x81)
                out.write(len)
            }

            else -> {
                out.write(0x82)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
        }
        out.write(value)
        return out.toByteArray()
    }

    private fun causeChainContains(
        error: Throwable,
        predicate: (Throwable) -> Boolean,
    ): Boolean {
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth <= 12) {
            if (predicate(current)) return true
            current = current.cause
            depth += 1
        }
        return false
    }

    private fun causeChainMessages(error: Throwable): String {
        val builder = StringBuilder()
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth <= 12) {
            builder.append(current.message.orEmpty()).append('\n')
            current = current.cause
            depth += 1
        }
        return builder.toString()
    }

    private fun causeChainSummary(error: Throwable): String {
        val types = mutableListOf<String>()
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth <= 12) {
            types += "${current.javaClass.name}: ${current.message}"
            current = current.cause
            depth += 1
        }
        return types.joinToString(" -> ")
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
