package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.ProxyEnvironmentProvider
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.boundedConnectivityLatencyMillis
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Authenticator
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import javax.net.ssl.SSLException
import kotlin.time.Duration
import kotlin.time.toJavaDuration

class JdkHttpSdkmanApiClient(
    private val candidatesApiBase: String = SdkmanApiClient.DEFAULT_CANDIDATES_API_BASE,
    private val brokerApiBase: String = SdkmanApiClient.DEFAULT_BROKER_API_BASE,
    private val proxyEnvironmentProvider: ProxyEnvironmentProvider = ProxyEnvironmentProvider { emptyMap() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val userAgent: String = DEFAULT_USER_AGENT,
) : SdkmanApiClient {
    private val normalizedCandidatesBase = candidatesApiBase.trimEnd('/')
    private val normalizedBrokerBase = brokerApiBase.trimEnd('/')
    private val allowLoopbackHttp: Boolean =
        isLoopbackHttpUri(URI.create(normalizedCandidatesBase)) &&
            isLoopbackHttpUri(URI.create(normalizedBrokerBase))

    override suspend fun probeHealth(
        config: SdkmanConfig,
        timeout: Duration,
    ): ConnectivityDiagnostic =
        withContext(ioDispatcher) {
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val route = if (resolvedProxy != null) ConnectivityRouteKind.Proxy else ConnectivityRouteKind.Direct
            val startedNanos = System.nanoTime()
            val outcome =
                try {
                    val uri = URI.create("$normalizedCandidatesBase/healthcheck")
                    val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
                    classifyHealthResponse(response)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    classifyConnectivityException(exception)
                }
            val latencyMillis =
                boundedConnectivityLatencyMillis((System.nanoTime() - startedNanos) / NANOS_PER_MILLISECOND)
            ConnectivityDiagnostic(
                route = route,
                checkedAtEpochMillis = System.currentTimeMillis(),
                latencyMillis = latencyMillis,
                outcome = outcome,
            )
        }

    override suspend fun fetchCandidateIds(
        config: SdkmanConfig,
        timeout: Duration,
    ): List<String> =
        withContext(ioDispatcher) {
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val uri = URI.create("$normalizedCandidatesBase/candidates/all")
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "fetch candidate list")
            val ids = SdkmanApiResponseParser.parseCandidateIdsCsv(response.body)
            if (ids.isEmpty()) {
                throw SdkmanApiException("SDKMAN candidates/all returned no valid candidate identifiers.", response.statusCode)
            }
            ids
        }

    override suspend fun fetchCandidatesCatalogRaw(
        config: SdkmanConfig,
        timeout: Duration,
    ): String =
        withContext(ioDispatcher) {
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val uri = URI.create("$normalizedCandidatesBase/candidates/list")
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "fetch candidate catalog")
            if (looksLikeHtml(response.body)) {
                throw SdkmanApiException("SDKMAN candidates/list returned an unexpected HTML response.", response.statusCode)
            }
            response.body
        }

    override suspend fun fetchDefaultVersion(
        candidate: String,
        config: SdkmanConfig,
        timeout: Duration,
    ): String? =
        withContext(ioDispatcher) {
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val uri = URI.create("$normalizedCandidatesBase/candidates/default/${encodePathSegment(candidate)}")
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            if (response.statusCode == HTTP_BAD_REQUEST || response.statusCode == HTTP_NOT_FOUND) {
                return@withContext null
            }
            ensureSuccessText(response, "fetch default version for $candidate")
            val trimmed = response.body.trim()
            if (trimmed.isEmpty() || looksLikeHtml(trimmed)) null else trimmed
        }

    override suspend fun validateVersion(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): Boolean =
        withContext(ioDispatcher) {
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/validate/" +
                        "${encodePathSegment(candidate)}/${encodePathSegment(version)}/${encodePathSegment(platform.apiCode)}",
                )
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "validate $candidate $version")
            when (response.body.trim().lowercase()) {
                "valid" -> true
                "invalid" -> false
                else -> throw SdkmanApiException("Unexpected validation response for $candidate $version.", response.statusCode)
            }
        }

    override suspend fun fetchAllVersions(
        candidate: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): List<String> =
        withContext(ioDispatcher) {
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(platform.apiCode)}/versions/all",
                )
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "fetch all versions for $candidate")
            if (looksLikeHtml(response.body)) {
                throw SdkmanApiException("SDKMAN versions/all returned an unexpected HTML response.", response.statusCode)
            }
            SdkmanApiResponseParser.parseVersionsCsv(response.body)
        }

    override suspend fun fetchVersionsListRaw(
        candidate: String,
        platform: SdkmanPlatform,
        current: String?,
        installed: List<String>,
        config: SdkmanConfig,
        timeout: Duration,
    ): String =
        withContext(ioDispatcher) {
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val encodedCurrent = encodeQueryValue(current.orEmpty())
            val encodedInstalled = encodeQueryValue(installed.joinToString(","))
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(platform.apiCode)}/versions/list?current=$encodedCurrent&installed=$encodedInstalled",
                )
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "fetch version list for $candidate")
            if (looksLikeHtml(response.body)) {
                throw SdkmanApiException("SDKMAN versions/list returned an unexpected HTML response.", response.statusCode)
            }
            response.body
        }

    override suspend fun resolveBrokerDownload(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): BrokerDownloadSpec =
        withContext(ioDispatcher) {
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val brokerUri =
                URI.create(
                    "$normalizedBrokerBase/download/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(version)}/${encodePathSegment(platform.apiCode)}",
                )
            validateTargetUri(brokerUri)
            val client = buildHttpClient(config, resolvedProxy)
            val request =
                HttpRequest
                    .newBuilder(brokerUri)
                    .GET()
                    .timeout(effectiveTimeout(timeout, config).toJavaDuration())
                    .header("User-Agent", userAgent)
                    .header("Accept", "*/*")
                    .build()
            val response = sendRequest(client, request, HttpResponse.BodyHandlers.discarding(), "resolve broker download")
            val status = response.statusCode()
            if (status !in REDIRECT_STATUS_CODES) {
                throw SdkmanApiException(
                    "SDKMAN broker did not return a download redirect for $candidate $version (HTTP $status).",
                    statusCode = status,
                )
            }
            val rawLocation =
                response
                    .headers()
                    .firstValue("Location")
                    .orElse(null)
                    ?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: throw SdkmanApiException(
                        "SDKMAN broker redirect for $candidate $version is missing a Location header.",
                        statusCode = status,
                    )
            val resolvedTarget = brokerUri.resolve(rawLocation)
            validateTargetUri(resolvedTarget)

            val headersMap = response.headers().map()
            val rawSdkmanHeaders = extractSdkmanHeaders(headersMap)
            val archiveTypeHeader = response.headers().firstValue("X-Sdkman-ArchiveType").orElse(null)
            val contentDisposition = response.headers().firstValue("Content-Disposition").orElse(null)
            val archiveType =
                SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = archiveTypeHeader,
                    url = resolvedTarget.toString(),
                    contentDisposition = contentDisposition,
                )
            BrokerDownloadSpec(
                candidate = candidate,
                version = version,
                platform = platform,
                downloadUrl = resolvedTarget.toString(),
                archiveType = archiveType,
                checksums = SdkmanChecksumVerifier.extractChecksumHeaders(headersMap),
                rawSdkmanHeaders = rawSdkmanHeaders,
            )
        }

    override suspend fun downloadArtifact(
        spec: BrokerDownloadSpec,
        destination: Path,
        config: SdkmanConfig,
        timeout: Duration,
        maxBytes: Long,
    ): DownloadedArtifact =
        withContext(ioDispatcher) {
            require(maxBytes > 0L) { "maxBytes must be positive." }
            val resolvedProxy = resolveProxy(proxyEnvironmentProvider.environmentAsync())
            val client = buildHttpClient(config, resolvedProxy)
            var currentUri = URI.create(spec.downloadUrl)
            var hops = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                validateTargetUri(currentUri)
                val request =
                    HttpRequest
                        .newBuilder(currentUri)
                        .GET()
                        .timeout(timeout.toJavaDuration())
                        .header("User-Agent", userAgent)
                        .header("Accept", "*/*")
                        .build()
                val response =
                    sendRequest(client, request, HttpResponse.BodyHandlers.ofInputStream(), "download ${spec.candidate} ${spec.version}")
                val status = response.statusCode()
                if (status in REDIRECT_STATUS_CODES) {
                    response.body().closeQuietly()
                    hops += 1
                    if (hops > MAX_REDIRECT_HOPS) {
                        throw SdkmanApiException(
                            "Too many redirects while downloading ${spec.candidate} ${spec.version}.",
                            statusCode = status,
                        )
                    }
                    val nextLocation =
                        response
                            .headers()
                            .firstValue("Location")
                            .orElse(null)
                            ?.trim()
                            ?.takeIf(String::isNotEmpty)
                            ?: throw SdkmanApiException(
                                "Redirect response missing Location header while downloading ${spec.candidate} ${spec.version}.",
                                statusCode = status,
                            )
                    currentUri = currentUri.resolve(nextLocation)
                    continue
                }
                if (status !in HTTP_OK_RANGE) {
                    response.body().closeQuietly()
                    throw SdkmanApiException(
                        "Artifact download failed for ${spec.candidate} ${spec.version} (HTTP $status).",
                        statusCode = status,
                    )
                }
                val advertisedLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L)
                if (advertisedLength > maxBytes) {
                    response.body().closeQuietly()
                    throw SdkmanApiException(
                        "Artifact for ${spec.candidate} ${spec.version} exceeds maximum allowed download size ($maxBytes bytes).",
                        statusCode = status,
                    )
                }
                val contentDisposition = response.headers().firstValue("Content-Disposition").orElse(null)
                val resolvedType =
                    if (spec.archiveType != SdkmanArchiveType.Unknown) {
                        spec.archiveType
                    } else {
                        SdkmanArchiveType.fromHeaderOrUrl(
                            headerValue = null,
                            url = currentUri.toString(),
                            contentDisposition = contentDisposition,
                        )
                    }
                val bytesWritten = streamToFile(response.body(), destination, maxBytes)
                return@withContext DownloadedArtifact(
                    file = destination,
                    bytesWritten = bytesWritten,
                    resolvedArchiveType = resolvedType,
                    finalUrl = currentUri.toString(),
                )
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable download loop exit.")
        }

    private suspend fun executeTextRequest(
        initialUri: URI,
        config: SdkmanConfig,
        timeout: Duration,
        resolvedProxy: ResolvedProxy?,
        followRedirects: Boolean,
    ): TextHttpResponse {
        val client = buildHttpClient(config, resolvedProxy)
        var currentUri = initialUri
        var hops = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            validateTargetUri(currentUri)
            val request =
                HttpRequest
                    .newBuilder(currentUri)
                    .GET()
                    .timeout(effectiveTimeout(timeout, config).toJavaDuration())
                    .header("User-Agent", userAgent)
                    .header("Accept", "text/plain, */*;q=0.5")
                    .build()
            val response = sendRequest(client, request, HttpResponse.BodyHandlers.ofInputStream(), "query $currentUri")
            val status = response.statusCode()
            if (followRedirects && status in REDIRECT_STATUS_CODES) {
                response.body().closeQuietly()
                hops += 1
                if (hops > MAX_REDIRECT_HOPS) {
                    throw SdkmanApiException("Too many redirects while querying SDKMAN API.", statusCode = status)
                }
                val location =
                    response
                        .headers()
                        .firstValue("Location")
                        .orElse(null)
                        ?.trim()
                        ?.takeIf(String::isNotEmpty)
                        ?: throw SdkmanApiException("Redirect response missing Location header.", statusCode = status)
                currentUri = currentUri.resolve(location)
                continue
            }
            val bodyBytes = readBoundedStream(response.body(), SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES)
            return TextHttpResponse(
                statusCode = status,
                headers = response.headers(),
                body = bodyBytes.toString(StandardCharsets.UTF_8),
            )
        }
    }

    private suspend fun <T> sendRequest(
        client: HttpClient,
        request: HttpRequest,
        bodyHandler: HttpResponse.BodyHandler<T>,
        operation: String,
    ): HttpResponse<T> =
        try {
            client.sendAsync(request, bodyHandler).await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (timeout: HttpTimeoutException) {
            throw SdkmanApiException("SDKMAN request timed out while attempting to $operation.", timedOut = true, cause = timeout)
        } catch (timeout: SocketTimeoutException) {
            throw SdkmanApiException("SDKMAN request timed out while attempting to $operation.", timedOut = true, cause = timeout)
        } catch (exception: Exception) {
            val root = unwrapCause(exception)
            if (root is HttpTimeoutException || root is SocketTimeoutException) {
                throw SdkmanApiException("SDKMAN request timed out while attempting to $operation.", timedOut = true, cause = root)
            }
            throw SdkmanApiException(
                "SDKMAN network request failed while attempting to $operation: ${root.javaClass.simpleName}",
                cause = root,
            )
        }

    private suspend fun readBoundedStream(
        stream: InputStream,
        maxBytes: Long,
    ): ByteArray =
        coroutineScope {
            val closeOnCancel =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        stream.closeQuietly()
                    }
                }
            try {
                stream.use { input ->
                    val output = ByteArrayOutputStream()
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read =
                            try {
                                input.read(buffer)
                            } catch (io: IOException) {
                                currentCoroutineContext().ensureActive()
                                throw io
                            }
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            throw SdkmanApiException("SDKMAN response exceeded safety limit ($maxBytes bytes).")
                        }
                        output.write(buffer, 0, read)
                    }
                    output.toByteArray()
                }
            } finally {
                closeOnCancel.cancel()
            }
        }

    private suspend fun streamToFile(
        stream: InputStream,
        destination: Path,
        maxBytes: Long,
    ): Long =
        coroutineScope {
            var total = 0L
            val closeOnCancel =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        stream.closeQuietly()
                    }
                }
            try {
                stream.use { input ->
                    Files
                        .newOutputStream(
                            destination,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING,
                            StandardOpenOption.WRITE,
                        ).use { output ->
                            val buffer = ByteArray(STREAM_BUFFER_SIZE)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read =
                                    try {
                                        input.read(buffer)
                                    } catch (io: IOException) {
                                        currentCoroutineContext().ensureActive()
                                        throw io
                                    }
                                if (read < 0) break
                                total += read
                                if (total > maxBytes) {
                                    throw SdkmanApiException("Downloaded archive exceeded safety limit ($maxBytes bytes).")
                                }
                                output.write(buffer, 0, read)
                            }
                            output.flush()
                        }
                }
                total
            } catch (failure: Throwable) {
                runCatching { Files.deleteIfExists(destination) }
                throw failure
            } finally {
                closeOnCancel.cancel()
            }
        }

    private fun buildHttpClient(
        config: SdkmanConfig,
        resolvedProxy: ResolvedProxy?,
    ): HttpClient {
        val connectTimeout = java.time.Duration.ofSeconds(config.connectTimeoutSeconds.toLong())
        val builder =
            HttpClient
                .newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
        if (resolvedProxy != null) {
            builder.proxy(ScopedProxySelector(resolvedProxy))
            if (resolvedProxy.username != null && resolvedProxy.password != null) {
                builder.authenticator(ScopedProxyAuthenticator(resolvedProxy))
            }
        } else {
            builder.proxy(ProxySelector.of(null))
        }
        return builder.build()
    }

    private fun validateTargetUri(uri: URI) {
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) {
            throw SdkmanApiException("Refusing SDKMAN URL without a valid host.")
        }
        if (scheme == "https") return
        if (scheme == "http" && allowLoopbackHttp && isLoopbackHost(host)) return
        throw SdkmanApiException("Refusing non-HTTPS SDKMAN endpoint scheme '$scheme'.")
    }

    private fun ensureSuccessText(
        response: TextHttpResponse,
        operation: String,
    ) {
        if (response.statusCode !in HTTP_OK_RANGE) {
            throw SdkmanApiException(
                "SDKMAN API failed to $operation (HTTP ${response.statusCode}).",
                statusCode = response.statusCode,
            )
        }
    }

    private fun classifyHealthResponse(response: TextHttpResponse): ConnectivityOutcome =
        when {
            response.statusCode == HTTP_PROXY_AUTH_REQUIRED -> {
                ConnectivityOutcome.ProxyAuthentication
            }

            response.statusCode in HTTP_OK_RANGE -> {
                val body = response.body.trim()
                when {
                    body.isEmpty() || looksLikeHtml(body) -> ConnectivityOutcome.Service
                    else -> ConnectivityOutcome.Online
                }
            }

            else -> {
                ConnectivityOutcome.Service
            }
        }

    private fun classifyConnectivityException(exception: Exception): ConnectivityOutcome {
        val root = unwrapCause(exception)
        val message = root.message.orEmpty().lowercase()
        return when {
            exception is SdkmanApiException && exception.timedOut -> {
                ConnectivityOutcome.Timeout
            }

            root is HttpConnectTimeoutException || root is HttpTimeoutException || root is SocketTimeoutException -> {
                ConnectivityOutcome.Timeout
            }

            "407" in message || "proxy authentication" in message -> {
                ConnectivityOutcome.ProxyAuthentication
            }

            root is SSLException -> {
                ConnectivityOutcome.Tls
            }

            root is UnknownHostException || root is ConnectException -> {
                ConnectivityOutcome.Service
            }

            else -> {
                ZephyrLogger.warn("SDKMAN healthcheck failed with ${root.javaClass.simpleName}.")
                ConnectivityOutcome.Indeterminate
            }
        }
    }

    private fun effectiveTimeout(
        requested: Duration,
        config: SdkmanConfig,
    ): Duration {
        val configMax = Duration.parse("${config.maxTimeSeconds}s")
        return if (requested < configMax) requested else maxOf(requested, configMax)
    }

    private data class TextHttpResponse(
        val statusCode: Int,
        val headers: HttpHeaders,
        val body: String,
    )

    internal data class ResolvedProxy(
        val host: String,
        val port: Int,
        val username: String?,
        val password: CharArray?,
        val noProxyHosts: Set<String>,
    ) {
        fun bypasses(targetHost: String): Boolean {
            if (noProxyHosts.isEmpty()) return false
            val host = targetHost.lowercase()
            return noProxyHosts.any { entry ->
                entry == "*" ||
                    host == entry ||
                    (entry.startsWith(".") && host.endsWith(entry)) ||
                    (!entry.startsWith(".") && host.endsWith(".$entry"))
            }
        }
    }

    private class ScopedProxySelector(
        private val proxy: ResolvedProxy,
    ) : ProxySelector() {
        private val httpProxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(proxy.host, proxy.port))

        override fun select(uri: URI?): List<Proxy> {
            val host = uri?.host ?: return listOf(Proxy.NO_PROXY)
            return if (proxy.bypasses(host)) listOf(Proxy.NO_PROXY) else listOf(httpProxy)
        }

        override fun connectFailed(
            uri: URI?,
            sa: SocketAddress?,
            ioe: IOException?,
        ) {
            ZephyrLogger.warn("Connection to configured HTTP proxy failed.")
        }
    }

    private class ScopedProxyAuthenticator(
        private val proxy: ResolvedProxy,
    ) : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            if (requestorType != RequestorType.PROXY) return null
            if (!requestingHost.equals(proxy.host, ignoreCase = true) || requestingPort != proxy.port) {
                return null
            }
            val user = proxy.username ?: return null
            val pass = proxy.password ?: return null
            return PasswordAuthentication(user, pass.copyOf())
        }
    }

    companion object {
        private const val DEFAULT_USER_AGENT = "Zephyr/Native-SDKMAN-Client"
        private const val STREAM_BUFFER_SIZE = 64 * 1024
        private const val MAX_REDIRECT_HOPS = 10
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_PROXY_AUTH_REQUIRED = 407
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private val HTTP_OK_RANGE = 200..299
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        internal fun resolveProxy(environment: Map<String, String>): ResolvedProxy? {
            val rawUrl =
                sequenceOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
                    .mapNotNull { key -> environment[key]?.trim()?.takeIf(String::isNotEmpty) }
                    .firstOrNull()
                    ?: return null
            val uri =
                try {
                    URI.create(rawUrl)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            val host = uri.host?.trim()?.takeIf(String::isNotEmpty) ?: return null
            val port =
                when {
                    uri.port in 1..65535 -> uri.port
                    uri.scheme.equals("https", ignoreCase = true) -> 443
                    else -> 80
                }
            val rawUserInfo = uri.rawUserInfo
            val (username, password) =
                if (!rawUserInfo.isNullOrEmpty()) {
                    val colon = rawUserInfo.indexOf(':')
                    if (colon >= 0) {
                        val user = decodeUrlComponent(rawUserInfo.substring(0, colon))
                        val pass = decodeUrlComponent(rawUserInfo.substring(colon + 1))
                        user to pass.toCharArray()
                    } else {
                        decodeUrlComponent(rawUserInfo) to null
                    }
                } else {
                    null to null
                }
            val noProxy =
                sequenceOf("NO_PROXY", "no_proxy")
                    .mapNotNull { key -> environment[key] }
                    .flatMap { it.split(',').asSequence() }
                    .map { it.trim().lowercase() }
                    .filter(String::isNotEmpty)
                    .toSet()
            return ResolvedProxy(
                host = host,
                port = port,
                username = username,
                password = password,
                noProxyHosts = noProxy,
            )
        }

        internal fun extractSdkmanHeaders(headers: Map<String, List<String>>): Map<String, String> {
            val result = linkedMapOf<String, String>()
            headers.forEach { (name, values) ->
                if (name.startsWith("X-Sdkman", ignoreCase = true)) {
                    val value = values.firstOrNull()?.trim().orEmpty()
                    if (value.isNotEmpty()) {
                        result[name] = value
                    }
                }
            }
            return result
        }

        internal fun encodePathSegment(segment: String): String =
            URLEncoder
                .encode(segment, StandardCharsets.UTF_8)
                .replace("+", "%20")

        internal fun encodeQueryValue(value: String): String =
            URLEncoder
                .encode(value, StandardCharsets.UTF_8)
                .replace("+", "%20")

        private fun decodeUrlComponent(raw: String): String = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8)

        private fun isLoopbackHttpUri(uri: URI): Boolean =
            uri.scheme.equals("http", ignoreCase = true) && isLoopbackHost(uri.host.orEmpty())

        private fun isLoopbackHost(host: String): Boolean {
            val normalized = host.trim().lowercase().removeSurrounding("[", "]")
            if (normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1") return true
            return try {
                InetAddress.getByName(normalized).isLoopbackAddress
            } catch (_: Exception) {
                false
            }
        }

        private fun looksLikeHtml(body: String): Boolean {
            val lower = body.lowercase()
            return "<html" in lower || "<!doctype html" in lower || "<body" in lower
        }

        private fun unwrapCause(error: Throwable): Throwable {
            var current: Throwable = error
            var depth = 0
            while (current.cause != null && current.cause !== current && depth < 12) {
                current = current.cause!!
                depth += 1
            }
            return current
        }

        private fun InputStream.closeQuietly() {
            runCatching { close() }
        }
    }
}
