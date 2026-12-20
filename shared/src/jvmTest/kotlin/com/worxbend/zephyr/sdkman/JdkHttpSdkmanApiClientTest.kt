package com.worxbend.zephyr.sdkman

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.worxbend.zephyr.data.ProxyEnvironmentProvider
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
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
    fun resolvesBrokerHeadersAndFollowsBoundedRedirectsForArtifactDownload() =
        runBlocking {
            val payload = createZipArchive(mapOf("kotlin-2.5.0/bin/kotlinc" to "#!/bin/sh\n".toByteArray()))
            val sha256 = sha256Hex(payload)
            val tmpDir = sdkmanTestDirectory("sdkman-http-dl-")
            try {
                withMockServer({ exchange ->
                    when (exchange.requestURI.rawPath) {
                        "/2/broker/download/kotlin/2.5.0/linuxx64" -> {
                            exchange.responseHeaders.add("Location", "/cdn/hop1/kotlin-2.5.0.zip")
                            exchange.responseHeaders.add("X-Sdkman-ArchiveType", "zip")
                            exchange.responseHeaders.add("X-Sdkman-Checksum-SHA-256", sha256)
                            exchange.sendResponseHeaders(302, -1)
                            exchange.close()
                        }

                        "/cdn/hop1/kotlin-2.5.0.zip" -> {
                            exchange.responseHeaders.add("Location", "/cdn/final/kotlin-2.5.0.zip")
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
                    assertTrue(spec.downloadUrl.endsWith("/cdn/hop1/kotlin-2.5.0.zip"))

                    val dest = tmpDir.resolve("kotlin.zip")
                    val downloaded = client.downloadArtifact(spec, dest, SdkmanConfig.Default, 10.seconds)
                    assertEquals(payload.size.toLong(), downloaded.bytesWritten)
                    assertEquals(SdkmanArchiveType.Zip, downloaded.resolvedArchiveType)
                    assertTrue(Files.readAllBytes(dest).contentEquals(payload))
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun rejectsExcessiveRedirectsNonHttpsProductionTargetsAndOversizedDownloads() =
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
            val started = CompletableDeferred<Unit>()
            val tmpDir = sdkmanTestDirectory("sdkman-http-cancel-")
            try {
                withMockServer({ exchange ->
                    exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { out ->
                        out.write(ByteArray(4096) { 0x41 })
                        out.flush()
                        started.complete(Unit)
                        try {
                            Thread.sleep(5_000)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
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
                        async {
                            client.downloadArtifact(spec, dest, SdkmanConfig.Default, 15.seconds)
                        }
                    withTimeout(5.seconds) { started.await() }
                    delay(50)
                    job.cancel(CancellationException("user cancelled"))
                    assertFailsWith<CancellationException> { job.await() }
                    assertFalse(Files.exists(dest), "Partial download must be removed on cancellation")
                }
            } finally {
                tmpDir.toFile().deleteRecursively()
            }
        }

    @Test
    fun parsesProxyEnvironmentCredentialsAndNoProxyRules() {
        val resolved =
            JdkHttpSdkmanApiClient.resolveProxy(
                mapOf(
                    "HTTPS_PROXY" to "http://alice:p%40ss%2Bword@proxy.corp.example:8443",
                    "NO_PROXY" to "localhost, .internal.example, 127.0.0.1",
                ),
            )
        assertNotNull(resolved)
        assertEquals("proxy.corp.example", resolved.host)
        assertEquals(8443, resolved.port)
        assertEquals("alice", resolved.username)
        assertEquals("p@ss+word", resolved.password?.concatToString())
        assertTrue(resolved.bypasses("localhost"))
        assertTrue(resolved.bypasses("api.internal.example"))
        assertFalse(resolved.bypasses("api.sdkman.io"))

        // Proxy env provider integration works without touching process environment.
        val client =
            JdkHttpSdkmanApiClient(
                proxyEnvironmentProvider = ProxyEnvironmentProvider { emptyMap() },
            )
        assertNotNull(client)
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
