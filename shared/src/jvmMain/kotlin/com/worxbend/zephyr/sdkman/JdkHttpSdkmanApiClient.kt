package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.ProxyEnvironmentProvider
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.boundedConnectivityLatencyMillis
import com.worxbend.zephyr.domain.containsControlCharacters
import com.worxbend.zephyr.domain.isControlCharacter
import com.worxbend.zephyr.domain.isValidSdkmanCandidateName
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.logging.ZephyrLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Authenticator
import java.net.ConnectException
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
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.cert.CertPathBuilderException
import java.security.cert.CertificateException
import java.util.EnumSet
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.toJavaDuration

class JdkHttpSdkmanApiClient internal constructor(
    private val candidatesApiBase: String = SdkmanApiClient.DEFAULT_CANDIDATES_API_BASE,
    private val brokerApiBase: String = SdkmanApiClient.DEFAULT_BROKER_API_BASE,
    private val proxyEnvironmentProvider: ProxyEnvironmentProvider = ProxyEnvironmentProvider { emptyMap() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val userAgent: String = DEFAULT_USER_AGENT,
    private val onStreamReadProgress: () -> Unit = {},
    private val sslContext: SSLContext? = null,
) : SdkmanApiClient {
    constructor(
        candidatesApiBase: String = SdkmanApiClient.DEFAULT_CANDIDATES_API_BASE,
        brokerApiBase: String = SdkmanApiClient.DEFAULT_BROKER_API_BASE,
        proxyEnvironmentProvider: ProxyEnvironmentProvider = ProxyEnvironmentProvider { emptyMap() },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        userAgent: String = DEFAULT_USER_AGENT,
    ) : this(
        candidatesApiBase = candidatesApiBase,
        brokerApiBase = brokerApiBase,
        proxyEnvironmentProvider = proxyEnvironmentProvider,
        ioDispatcher = ioDispatcher,
        userAgent = userAgent,
        onStreamReadProgress = {},
        sslContext = null,
    )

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
            val startedNanos = System.nanoTime()
            var route = ConnectivityRouteKind.Direct
            var resolvedProxy: ResolvedProxy? = null
            val outcome =
                try {
                    val uri = parseTargetUri("$normalizedCandidatesBase/healthcheck", "probing SDKMAN healthcheck")
                    validateTargetUri(uri)
                    resolvedProxy =
                        try {
                            resolveConfiguredProxy()
                        } catch (proxyFailure: SdkmanApiException) {
                            route = ConnectivityRouteKind.Proxy
                            throw proxyFailure
                        }
                    route =
                        if (resolvedProxy != null && !resolvedProxy.bypasses(uri.host.orEmpty())) {
                            ConnectivityRouteKind.Proxy
                        } else {
                            ConnectivityRouteKind.Direct
                        }
                    val response =
                        executeTextRequestWithProxy(
                            initialUri = uri,
                            config = config,
                            timeout = timeout,
                            resolvedProxy = resolvedProxy,
                            followRedirects = true,
                            onHopRoute = { usingProxy ->
                                route = if (usingProxy) ConnectivityRouteKind.Proxy else ConnectivityRouteKind.Direct
                            },
                        )
                    classifyHealthResponse(response)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    classifyConnectivityException(exception, usingProxy = route == ConnectivityRouteKind.Proxy)
                } finally {
                    resolvedProxy?.wipePassword()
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
            val uri = URI.create("$normalizedCandidatesBase/candidates/all")
            val response = executeTextRequest(uri, config, timeout, followRedirects = true)
            ensureSuccessText(response, "fetch candidate list")
            if (isHtmlResponse(response)) {
                throw SdkmanApiException(
                    "SDKMAN candidates/all returned an unexpected HTML response.",
                    response.statusCode,
                    cause = ServiceRejectionCause(ServiceRejectionCause.Reason.CaptivePortal, "Unexpected HTML candidate list response."),
                )
            }
            val ids =
                SdkmanApiResponseParser.parseCandidateIdsCsvStrict(response.body)
                    ?: throw SdkmanApiException(
                        "SDKMAN candidates/all returned an invalid candidate list response.",
                        response.statusCode,
                    )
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
            val uri = URI.create("$normalizedCandidatesBase/candidates/list")
            val response = executeTextRequest(uri, config, timeout, followRedirects = true)
            ensureSuccessText(response, "fetch candidate catalog")
            if (isHtmlResponse(response)) {
                throw SdkmanApiException(
                    "SDKMAN candidates/list returned an unexpected HTML response.",
                    response.statusCode,
                    cause = ServiceRejectionCause(ServiceRejectionCause.Reason.CaptivePortal, "Unexpected HTML catalog response."),
                )
            }
            response.body
        }

    override suspend fun fetchDefaultVersion(
        candidate: String,
        config: SdkmanConfig,
        timeout: Duration,
    ): String? =
        withContext(ioDispatcher) {
            require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
            val uri = URI.create("$normalizedCandidatesBase/candidates/default/${encodePathSegment(candidate)}")
            val response = executeTextRequest(uri, config, timeout, followRedirects = true)
            if (response.statusCode == HTTP_BAD_REQUEST || response.statusCode == HTTP_NOT_FOUND) {
                return@withContext null
            }
            ensureSuccessText(response, "fetch default version for $candidate")
            if (isHtmlResponse(response)) return@withContext null
            val trimmed = response.body.trim()
            if (trimmed.isEmpty() || !isValidSdkmanVersion(trimmed)) null else trimmed
        }

    override suspend fun validateVersion(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): Boolean =
        withContext(ioDispatcher) {
            require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
            require(isValidSdkmanVersion(version)) { "Invalid SDKMAN version identifier." }
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/validate/" +
                        "${encodePathSegment(candidate)}/${encodePathSegment(version)}/${encodePathSegment(platform.apiCode)}",
                )
            val response = executeTextRequest(uri, config, timeout, followRedirects = true)
            ensureSuccessText(response, "validate $candidate $version")
            if (isHtmlResponse(response)) {
                throw SdkmanApiException(
                    "SDKMAN candidates/validate returned an unexpected HTML response.",
                    response.statusCode,
                    cause = ServiceRejectionCause(ServiceRejectionCause.Reason.CaptivePortal, "Unexpected HTML validation response."),
                )
            }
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
            require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(platform.apiCode)}/versions/all",
                )
            val response = executeTextRequest(uri, config, timeout, followRedirects = true)
            ensureSuccessText(response, "fetch all versions for $candidate")
            if (isHtmlResponse(response)) {
                throw SdkmanApiException(
                    "SDKMAN versions/all returned an unexpected HTML response.",
                    response.statusCode,
                    cause = ServiceRejectionCause(ServiceRejectionCause.Reason.CaptivePortal, "Unexpected HTML versions response."),
                )
            }
            SdkmanApiResponseParser.parseVersionsCsvStrict(response.body)
                ?: throw SdkmanApiException(
                    "SDKMAN versions/all returned an invalid version list for $candidate.",
                    response.statusCode,
                )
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
            require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
            require(current == null || isValidSdkmanVersion(current)) { "Invalid SDKMAN current version identifier." }
            require(installed.all(::isValidSdkmanVersion)) { "Invalid SDKMAN installed version identifier." }
            val encodedCurrent = encodeQueryValue(current.orEmpty())
            val encodedInstalled = encodeQueryValue(installed.joinToString(","))
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(platform.apiCode)}/versions/list?current=$encodedCurrent&installed=$encodedInstalled",
                )
            val response = executeTextRequest(uri, config, timeout, followRedirects = true)
            ensureSuccessText(response, "fetch version list for $candidate")
            if (isHtmlResponse(response)) {
                throw SdkmanApiException(
                    "SDKMAN versions/list returned an unexpected HTML response.",
                    response.statusCode,
                    cause = ServiceRejectionCause(ServiceRejectionCause.Reason.CaptivePortal, "Unexpected HTML version list response."),
                )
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
            require(isValidSdkmanCandidateName(candidate)) { "Invalid SDKMAN candidate name." }
            require(isValidSdkmanVersion(version)) { "Invalid SDKMAN version identifier." }
            val brokerUri =
                URI.create(
                    "$normalizedBrokerBase/download/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(version)}/${encodePathSegment(platform.apiCode)}",
                )
            validateTargetUri(brokerUri)
            val resolvedProxy = resolveConfiguredProxy()
            val usingProxy = resolvedProxy != null && !resolvedProxy.bypasses(brokerUri.host.orEmpty())
            val requestTimeout = effectiveTimeout(timeout, config, isArtifactDownload = false)
            val operation = "resolve broker download"
            withHttpClient(config, resolvedProxy) { client ->
                executeWithRetries(config = config, attemptTimeout = requestTimeout) { attemptDeadline, canRetry ->
                    withRequestDeadline(attemptDeadline, operation) {
                        val request =
                            HttpRequest
                                .newBuilder(brokerUri)
                                .GET()
                                .timeout(attemptDeadline.coerceAtLeast(1.milliseconds).toJavaDuration())
                                .header("User-Agent", userAgent)
                                .header("Accept", "*/*")
                                .build()
                        val response = sendRequest(client, request, HttpResponse.BodyHandlers.ofInputStream(), operation, usingProxy)
                        val responseBody: InputStream? = response.body()
                        try {
                            val status = response.statusCode()
                            if (canRetry && status in RETRYABLE_HTTP_STATUS_CODES) {
                                throw RetryableRequestFailure(
                                    SdkmanApiException(
                                        "SDKMAN broker returned transient HTTP $status for $candidate $version.",
                                        statusCode = status,
                                    ),
                                )
                            }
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
                            val resolvedTarget =
                                resolveRedirectUri(
                                    baseUri = brokerUri,
                                    rawLocation = rawLocation,
                                    statusCode = status,
                                    context = "resolving broker download for $candidate $version",
                                )
                            validateTargetUri(resolvedTarget, redirectStatusCode = status)

                            val headersMap = response.headers().map()
                            val rawSdkmanHeaders = extractSdkmanHeaders(headersMap)
                            val archiveTypeHeaders = response.headers().allValues("X-Sdkman-ArchiveType")
                            val contentDisposition = response.headers().firstValue("Content-Disposition").orElse(null)
                            val (archiveType, hasExplicitArchiveTypeHeader) =
                                resolveBrokerArchiveType(
                                    headerValues = archiveTypeHeaders,
                                    resolvedTargetUrl = sanitizeUri(resolvedTarget),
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
                                hasExplicitArchiveTypeHeader = hasExplicitArchiveTypeHeader,
                            )
                        } finally {
                            responseBody.closeQuietly()
                        }
                    }
                }
            }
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
            validateDownloadDestination(destination)
            val initialUri = parseTargetUri(spec.downloadUrl, "downloading ${spec.candidate} ${spec.version}")
            validateTargetUri(initialUri)
            val resolvedProxy = resolveConfiguredProxy()
            val requestTimeout = effectiveTimeout(timeout, config, isArtifactDownload = true)
            val operation = "download ${spec.candidate} ${spec.version}"
            var destinationOpened = false
            withHttpClient(config, resolvedProxy) { client ->
                executeWithRetries(
                    config = config,
                    attemptTimeout = requestTimeout,
                    isArtifactDownload = true,
                    onRetryCleanup = {
                        if (destinationOpened) {
                            runCatching { Files.deleteIfExists(destination) }
                            destinationOpened = false
                        }
                    },
                ) { attemptDeadline, canRetry ->
                    executeStreamingGetWithRedirects(
                        client = client,
                        initialUri = initialUri,
                        attemptDeadline = attemptDeadline,
                        resolvedProxy = resolvedProxy,
                        acceptHeader = "*/*",
                        followRedirects = true,
                        redirectContext = "downloading ${spec.candidate} ${spec.version}",
                        deadlineOperation = operation,
                        hopOperation = { operation },
                    ) { hop ->
                        val status = hop.response.statusCode()
                        if (status !in HTTP_OK_RANGE) {
                            val error =
                                SdkmanApiException(
                                    "Artifact download failed for ${spec.candidate} ${spec.version} (HTTP $status).",
                                    statusCode = status,
                                )
                            if (canRetry && status in RETRYABLE_HTTP_STATUS_CODES) {
                                throw RetryableRequestFailure(error)
                            }
                            throw error
                        }
                        val advertisedLength =
                            hop.response
                                .headers()
                                .firstValueAsLong("Content-Length")
                                .orElse(-1L)
                        if (advertisedLength > maxBytes) {
                            throw SdkmanApiException(
                                "Artifact for ${spec.candidate} ${spec.version} exceeds maximum allowed " +
                                    "download size ($maxBytes bytes).",
                                statusCode = status,
                                cause =
                                    ServiceRejectionCause(
                                        ServiceRejectionCause.Reason.OversizedResponse,
                                        "Advertised artifact size exceeded limit.",
                                    ),
                            )
                        }
                        val contentDisposition =
                            hop.response
                                .headers()
                                .firstValue("Content-Disposition")
                                .orElse(null)
                        val safeFinalUrl = sanitizeUri(hop.uri)
                        val explicitBrokerArchiveHeader =
                            spec.rawSdkmanHeaders.entries
                                .firstOrNull { it.key.equals("X-Sdkman-ArchiveType", ignoreCase = true) }
                                ?.value
                        val resolvedType =
                            when {
                                spec.archiveType != SdkmanArchiveType.Unknown -> {
                                    spec.archiveType
                                }

                                spec.hasExplicitArchiveTypeHeader -> {
                                    SdkmanArchiveType.Unknown
                                }

                                else -> {
                                    SdkmanArchiveType.fromHeaderOrUrl(
                                        headerValue = explicitBrokerArchiveHeader,
                                        url = safeFinalUrl,
                                        contentDisposition = contentDisposition,
                                    )
                                }
                            }
                        val stream =
                            hop.response.body()
                                ?: throw SdkmanApiException(
                                    "Artifact download returned an empty response body for ${spec.candidate} ${spec.version}.",
                                    statusCode = status,
                                )
                        val bytesWritten =
                            streamToFile(
                                stream = stream,
                                destination = destination,
                                maxBytes = maxBytes,
                                operation = operation,
                                usingProxy = hop.usingProxy,
                                onDestinationOpened = { destinationOpened = true },
                            )
                        DownloadedArtifact(
                            file = destination,
                            bytesWritten = bytesWritten,
                            resolvedArchiveType = resolvedType,
                            finalUrl = safeFinalUrl,
                        )
                    }
                }
            }
        }

    private suspend fun executeTextRequest(
        initialUri: URI,
        config: SdkmanConfig,
        timeout: Duration,
        followRedirects: Boolean,
        onHopRoute: (usingProxy: Boolean) -> Unit = {},
    ): TextHttpResponse {
        validateTargetUri(initialUri)
        val resolvedProxy = resolveConfiguredProxy()
        return executeTextRequestWithProxy(
            initialUri = initialUri,
            config = config,
            timeout = timeout,
            resolvedProxy = resolvedProxy,
            followRedirects = followRedirects,
            onHopRoute = onHopRoute,
        )
    }

    private suspend fun executeTextRequestWithProxy(
        initialUri: URI,
        config: SdkmanConfig,
        timeout: Duration,
        resolvedProxy: ResolvedProxy?,
        followRedirects: Boolean,
        onHopRoute: (usingProxy: Boolean) -> Unit = {},
    ): TextHttpResponse {
        validateTargetUri(initialUri)
        val requestTimeout = effectiveTimeout(timeout, config, isArtifactDownload = false)
        val initialOperation = "query ${sanitizeUri(initialUri)}"
        return withHttpClient(config, resolvedProxy) { client ->
            executeWithRetries(config = config, attemptTimeout = requestTimeout) { attemptDeadline, canRetry ->
                executeStreamingGetWithRedirects(
                    client = client,
                    initialUri = initialUri,
                    attemptDeadline = attemptDeadline,
                    resolvedProxy = resolvedProxy,
                    acceptHeader = "text/plain, */*;q=0.5",
                    followRedirects = followRedirects,
                    redirectContext = "querying SDKMAN API",
                    deadlineOperation = initialOperation,
                    hopOperation = { uri -> "query ${sanitizeUri(uri)}" },
                    onHopRoute = onHopRoute,
                ) { hop ->
                    val status = hop.response.statusCode()
                    if (canRetry && status in RETRYABLE_HTTP_STATUS_CODES) {
                        throw RetryableRequestFailure(
                            SdkmanApiException(
                                "SDKMAN API returned transient HTTP $status while attempting to ${hop.operation}.",
                                statusCode = status,
                            ),
                        )
                    }
                    if (status !in HTTP_OK_RANGE) {
                        return@executeStreamingGetWithRedirects TextHttpResponse(
                            statusCode = status,
                            headers = hop.response.headers(),
                            body = "",
                        )
                    }
                    val advertisedLength =
                        hop.response
                            .headers()
                            .firstValueAsLong("Content-Length")
                            .orElse(-1L)
                    if (advertisedLength > SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES) {
                        throw SdkmanApiException(
                            "SDKMAN response exceeded safety limit (${SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES} bytes).",
                            statusCode = status,
                            cause =
                                ServiceRejectionCause(
                                    ServiceRejectionCause.Reason.OversizedResponse,
                                    "Advertised response size exceeded limit.",
                                ),
                        )
                    }
                    val responseBody: InputStream? = hop.response.body()
                    val bodyBytes =
                        if (responseBody != null) {
                            readBoundedStream(
                                stream = responseBody,
                                maxBytes = SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES,
                                operation = hop.operation,
                                usingProxy = hop.usingProxy,
                            )
                        } else {
                            ByteArray(0)
                        }
                    TextHttpResponse(
                        statusCode = status,
                        headers = hop.response.headers(),
                        body = bodyBytes.toString(StandardCharsets.UTF_8),
                    )
                }
            }
        }
    }

    private suspend fun <T> executeStreamingGetWithRedirects(
        client: HttpClient,
        initialUri: URI,
        attemptDeadline: Duration,
        resolvedProxy: ResolvedProxy?,
        acceptHeader: String,
        followRedirects: Boolean,
        redirectContext: String,
        deadlineOperation: String,
        hopOperation: (URI) -> String,
        onHopRoute: (usingProxy: Boolean) -> Unit = {},
        onResponse: suspend (StreamingHopContext) -> T,
    ): T =
        withRequestDeadline(attemptDeadline, deadlineOperation) {
            val attemptStart = TimeSource.Monotonic.markNow()
            var currentUri = initialUri
            var hops = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                validateTargetUri(currentUri)
                val usingProxy = resolvedProxy != null && !resolvedProxy.bypasses(currentUri.host.orEmpty())
                onHopRoute(usingProxy)
                val operation = hopOperation(currentUri)
                val hopTimeout = remainingHopTimeout(attemptStart, attemptDeadline, operation)
                val request =
                    HttpRequest
                        .newBuilder(currentUri)
                        .GET()
                        .timeout(hopTimeout.toJavaDuration())
                        .header("User-Agent", userAgent)
                        .header("Accept", acceptHeader)
                        .build()
                val response =
                    sendRequest(
                        client = client,
                        request = request,
                        bodyHandler = HttpResponse.BodyHandlers.ofInputStream(),
                        operation = operation,
                        usingProxy = usingProxy,
                    )
                val responseBody: InputStream? = response.body()
                try {
                    val status = response.statusCode()
                    if (followRedirects && status in REDIRECT_STATUS_CODES) {
                        hops += 1
                        if (hops > MAX_REDIRECT_HOPS) {
                            throw SdkmanApiException(
                                "Too many redirects while $redirectContext.",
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
                                    "Redirect response missing Location header while $redirectContext.",
                                    statusCode = status,
                                )
                        currentUri =
                            resolveRedirectUri(
                                baseUri = currentUri,
                                rawLocation = nextLocation,
                                statusCode = status,
                                context = redirectContext,
                            )
                        validateTargetUri(currentUri, redirectStatusCode = status)
                        continue
                    }
                    return@withRequestDeadline onResponse(
                        StreamingHopContext(
                            uri = currentUri,
                            response = response,
                            usingProxy = usingProxy,
                            operation = operation,
                        ),
                    )
                } finally {
                    responseBody.closeQuietly()
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable redirect loop exit.")
        }

    internal suspend fun <T> withHttpClient(
        config: SdkmanConfig,
        resolvedProxy: ResolvedProxy?,
        block: suspend (HttpClient) -> T,
    ): T {
        var client: HttpClient? = null
        var completedNormally = false
        try {
            val created = buildHttpClient(config, resolvedProxy)
            client = created
            val result = block(created)
            completedNormally = true
            return result
        } finally {
            try {
                val created = client
                if (created != null) {
                    closeHttpClientBounded(created, graceful = completedNormally)
                }
            } finally {
                resolvedProxy?.wipePassword()
            }
        }
    }

    private fun closeHttpClientBounded(
        client: HttpClient,
        graceful: Boolean,
    ) {
        if (!graceful) {
            client.shutdownNow()
            return
        }
        client.shutdown()
        try {
            if (!client.awaitTermination(CLOSE_GRACE_TIMEOUT.toJavaDuration())) {
                client.shutdownNow()
            }
        } catch (_: InterruptedException) {
            client.shutdownNow()
            Thread.currentThread().interrupt()
        }
    }

    private suspend fun resolveConfiguredProxy(): ResolvedProxy? =
        try {
            resolveProxy(proxyEnvironmentProvider.environmentAsync())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (apiFailure: SdkmanApiException) {
            throw apiFailure
        } catch (failure: IllegalStateException) {
            ZephyrLogger.warn("Unable to resolve configured proxy credentials (${failure.javaClass.simpleName}).")
            throw SdkmanApiException(
                "Proxy credential lookup failed; proxy authentication cannot be completed.",
                cause = failure,
            )
        }

    internal suspend fun <T> executeWithRetries(
        config: SdkmanConfig,
        attemptTimeout: Duration,
        isArtifactDownload: Boolean = false,
        onRetryCleanup: () -> Unit = {},
        timeSource: TimeSource = TimeSource.Monotonic,
        delayFn: suspend (Duration) -> Unit = { delay(it) },
        block: suspend (attemptDeadline: Duration, canRetry: Boolean) -> T,
    ): T {
        val maxRetries = config.retryCount.coerceIn(0, MAX_RETRY_COUNT)
        val retryBudget = config.retryMaxTimeSeconds.coerceAtLeast(1).seconds
        val retryStart = timeSource.markNow()
        var attempt = 0
        var lastRetryableFailure: RetryableRequestFailure? = null
        while (true) {
            currentCoroutineContext().ensureActive()
            val remainingBudget = retryBudget - retryStart.elapsedNow()
            if (remainingBudget <= Duration.ZERO) {
                lastRetryableFailure?.let { throw it.apiException }
            }
            val hasMoreAttempts = attempt < maxRetries && remainingBudget > Duration.ZERO
            val effectiveAttemptDeadline =
                when {
                    attempt == 0 -> attemptTimeout
                    isArtifactDownload -> attemptTimeout
                    else -> minOf(attemptTimeout, remainingBudget).coerceAtLeast(MIN_EFFECTIVE_TIMEOUT)
                }
            try {
                return block(effectiveAttemptDeadline, hasMoreAttempts)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (retryable: RetryableRequestFailure) {
                lastRetryableFailure = retryable
                onRetryCleanup()
                val remainingAfterFailure = retryBudget - retryStart.elapsedNow()
                if (attempt >= maxRetries || remainingAfterFailure <= Duration.ZERO) {
                    throw retryable.apiException
                }
                attempt += 1
                val backoff = minOf(RETRY_BASE_DELAY_MS * (1L shl (attempt - 1)), RETRY_MAX_DELAY_MS).milliseconds
                if (backoff >= remainingAfterFailure) {
                    throw retryable.apiException
                }
                delayFn(backoff)
                if (retryBudget - retryStart.elapsedNow() <= Duration.ZERO) {
                    throw retryable.apiException
                }
            }
        }
    }

    private suspend fun <T> withRequestDeadline(
        deadline: Duration,
        operation: String,
        block: suspend () -> T,
    ): T =
        try {
            withTimeout(deadline) {
                block()
            }
        } catch (timeout: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw RetryableRequestFailure(
                SdkmanApiException(
                    "SDKMAN request timed out while attempting to $operation.",
                    timedOut = true,
                    cause = timeout,
                ),
            )
        }

    private fun remainingHopTimeout(
        attemptStart: TimeSource.Monotonic.ValueTimeMark,
        attemptDeadline: Duration,
        operation: String,
    ): Duration {
        val remaining = attemptDeadline - attemptStart.elapsedNow()
        if (remaining <= Duration.ZERO) {
            throw RetryableRequestFailure(
                SdkmanApiException("SDKMAN request timed out while attempting to $operation.", timedOut = true),
            )
        }
        return remaining.coerceAtLeast(1.milliseconds)
    }

    private suspend fun <T> sendRequest(
        client: HttpClient,
        request: HttpRequest,
        bodyHandler: HttpResponse.BodyHandler<T>,
        operation: String,
        usingProxy: Boolean,
    ): HttpResponse<T> {
        val scopedAuthenticator = client.authenticator().orElse(null) as? ScopedProxyAuthenticator
        scopedAuthenticator?.clearRejectedRequestors()
        val future = client.sendAsync(request, bodyHandler)
        return try {
            future.await()
        } catch (cancelled: CancellationException) {
            future.cancel(true)
            future.whenComplete { response, _ ->
                (response?.body() as? InputStream)?.closeQuietly()
            }
            throw cancelled
        } catch (timeout: HttpTimeoutException) {
            throw RetryableRequestFailure(
                SdkmanApiException("SDKMAN request timed out while attempting to $operation.", timedOut = true, cause = timeout),
            )
        } catch (timeout: SocketTimeoutException) {
            throw RetryableRequestFailure(
                SdkmanApiException("SDKMAN request timed out while attempting to $operation.", timedOut = true, cause = timeout),
            )
        } catch (exception: Exception) {
            val unwrapped = unwrapAsyncWrapper(exception)
            if (isTimeoutThrowable(unwrapped)) {
                throw RetryableRequestFailure(
                    SdkmanApiException(
                        "SDKMAN request timed out while attempting to $operation.",
                        timedOut = true,
                        cause = unwrapped,
                    ),
                )
            }
            if (isServerAuthNoCredentialsFailure(unwrapped, scopedAuthenticator)) {
                throw SdkmanApiException(
                    "SDKMAN origin returned HTTP $HTTP_UNAUTHORIZED while attempting to $operation.",
                    statusCode = HTTP_UNAUTHORIZED,
                    cause = unwrapped,
                )
            }
            val apiException =
                SdkmanApiException(
                    "SDKMAN network request failed while attempting to $operation: ${unwrapped.javaClass.simpleName}",
                    cause = unwrapped,
                )
            if (isRetryableNetworkFailure(unwrapped, usingProxy = usingProxy)) {
                throw RetryableRequestFailure(apiException)
            }
            throw apiException
        }
    }

    internal suspend fun readBoundedStream(
        stream: InputStream,
        maxBytes: Long,
        operation: String,
        usingProxy: Boolean,
    ): ByteArray =
        try {
            stream.use { input ->
                val cancelJob = Job(parent = currentCoroutineContext()[Job])
                val cancelHandle =
                    cancelJob.invokeOnCompletion { cause ->
                        if (cause != null) {
                            input.closeQuietly()
                        }
                    }
                try {
                    currentCoroutineContext().ensureActive()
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
                                throw wrapStreamIoException(io, operation, retryable = true, usingProxy = usingProxy)
                            }
                        if (read < 0) break
                        total += read
                        if (total > maxBytes) {
                            throw SdkmanApiException(
                                "SDKMAN response exceeded safety limit ($maxBytes bytes).",
                                cause =
                                    ServiceRejectionCause(
                                        ServiceRejectionCause.Reason.OversizedResponse,
                                        "Response exceeded safety limit.",
                                    ),
                            )
                        }
                        output.write(buffer, 0, read)
                        onStreamReadProgress()
                    }
                    currentCoroutineContext().ensureActive()
                    output.toByteArray()
                } finally {
                    cancelHandle.dispose()
                    cancelJob.complete()
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (api: SdkmanApiException) {
            throw api
        } catch (retryable: RetryableRequestFailure) {
            throw retryable
        } catch (io: IOException) {
            currentCoroutineContext().ensureActive()
            throw wrapStreamIoException(io, operation, retryable = true, usingProxy = usingProxy)
        }

    internal suspend fun streamToFile(
        stream: InputStream,
        destination: Path,
        maxBytes: Long,
        operation: String,
        usingProxy: Boolean,
        onDestinationOpened: () -> Unit = {},
    ): Long {
        var total = 0L
        var destinationOpened = false
        return try {
            stream.use { input ->
                validateDownloadDestination(destination)
                val cancelJob = Job(parent = currentCoroutineContext()[Job])
                val cancelHandle =
                    cancelJob.invokeOnCompletion { cause ->
                        if (cause != null) {
                            input.closeQuietly()
                        }
                    }
                try {
                    currentCoroutineContext().ensureActive()
                    Files
                        .newOutputStream(
                            destination,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.TRUNCATE_EXISTING,
                            StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS,
                        ).use { output ->
                            destinationOpened = true
                            onDestinationOpened()
                            val buffer = ByteArray(STREAM_BUFFER_SIZE)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read =
                                    try {
                                        input.read(buffer)
                                    } catch (io: IOException) {
                                        currentCoroutineContext().ensureActive()
                                        throw wrapStreamIoException(io, operation, retryable = true, usingProxy = usingProxy)
                                    }
                                if (read < 0) break
                                total += read
                                if (total > maxBytes) {
                                    throw SdkmanApiException(
                                        "Downloaded archive exceeded safety limit ($maxBytes bytes).",
                                        cause =
                                            ServiceRejectionCause(
                                                ServiceRejectionCause.Reason.OversizedResponse,
                                                "Download exceeded safety limit.",
                                            ),
                                    )
                                }
                                output.write(buffer, 0, read)
                                onStreamReadProgress()
                            }
                            currentCoroutineContext().ensureActive()
                            output.flush()
                        }
                    total
                } finally {
                    cancelHandle.dispose()
                    cancelJob.complete()
                }
            }
        } catch (failure: Throwable) {
            if (destinationOpened) {
                runCatching { Files.deleteIfExists(destination) }
            }
            when (failure) {
                is CancellationException,
                is SdkmanApiException,
                is RetryableRequestFailure,
                -> {
                    throw failure
                }

                is IOException -> {
                    currentCoroutineContext().ensureActive()
                    throw wrapStreamIoException(failure, operation, retryable = false, usingProxy = usingProxy)
                }

                else -> {
                    throw failure
                }
            }
        }
    }

    private fun validateDownloadDestination(destination: Path) {
        val normalized = destination.toAbsolutePath().normalize()
        val parent =
            normalized.parent
                ?: throw SdkmanApiException("Download destination has no parent directory.")
        if (Files.isSymbolicLink(parent)) {
            throw SdkmanApiException("Refusing to write downloaded archive into a symlinked parent directory.")
        }
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw SdkmanApiException("Download destination parent directory does not exist.")
        }
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            throw SdkmanApiException("Download destination parent is not a directory.")
        }
        val canonicalParent =
            try {
                parent.toRealPath()
            } catch (io: IOException) {
                throw SdkmanApiException("Unable to resolve canonical download destination parent directory.", cause = io)
            }
        if (canonicalParent != parent) {
            throw SdkmanApiException("Refusing to write downloaded archive through a symlinked ancestor directory.")
        }
        if (Files.isSymbolicLink(normalized)) {
            throw SdkmanApiException("Refusing to write downloaded archive to a symbolic link destination.")
        }
        if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
            throw SdkmanApiException("Download destination is not a regular file.")
        }
    }

    private fun wrapStreamIoException(
        io: IOException,
        operation: String,
        retryable: Boolean,
        usingProxy: Boolean,
    ): Exception {
        val unwrapped = unwrapAsyncWrapper(io)
        val timedOut = isTimeoutThrowable(unwrapped)
        val apiException =
            if (timedOut) {
                SdkmanApiException(
                    "SDKMAN request timed out while reading response for $operation.",
                    timedOut = true,
                    cause = unwrapped,
                )
            } else {
                SdkmanApiException(
                    "SDKMAN stream read failed while attempting to $operation: ${unwrapped.javaClass.simpleName}",
                    cause = unwrapped,
                )
            }
        val shouldRetry = retryable && (timedOut || isRetryableNetworkFailure(unwrapped, usingProxy = usingProxy))
        return if (shouldRetry) RetryableRequestFailure(apiException) else apiException
    }

    private fun buildHttpClient(
        config: SdkmanConfig,
        resolvedProxy: ResolvedProxy?,
    ): HttpClient {
        val connectTimeout = java.time.Duration.ofSeconds(config.connectTimeoutSeconds.coerceAtLeast(1).toLong())
        val builder =
            HttpClient
                .newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .version(HttpClient.Version.HTTP_1_1)
        if (resolvedProxy != null) {
            builder.proxy(ScopedProxySelector(resolvedProxy))
            if (resolvedProxy.username != null) {
                builder.authenticator(ScopedProxyAuthenticator(resolvedProxy))
            }
        } else {
            builder.proxy(ProxySelector.of(null))
        }
        if (sslContext != null) {
            builder.sslContext(sslContext)
        }
        return builder.build()
    }

    private fun parseTargetUri(
        rawUrl: String,
        context: String,
    ): URI =
        try {
            URI.create(rawUrl)
        } catch (_: IllegalArgumentException) {
            throw SdkmanApiException("Refusing malformed SDKMAN target URL while $context.")
        }

    private fun resolveRedirectUri(
        baseUri: URI,
        rawLocation: String,
        statusCode: Int,
        context: String,
    ): URI =
        try {
            val parsedLocation = URI.create(rawLocation)
            baseUri.resolve(parsedLocation)
        } catch (_: IllegalArgumentException) {
            throw SdkmanApiException(
                "SDKMAN redirect response contained a malformed Location header while $context.",
                statusCode = statusCode,
            )
        }

    private fun validateTargetUri(
        uri: URI,
        redirectStatusCode: Int? = null,
    ) {
        if (uri.rawUserInfo != null) {
            throw SdkmanApiException(
                "Refusing SDKMAN URL containing embedded credentials.",
                statusCode = redirectStatusCode,
                cause = ServiceRejectionCause(ServiceRejectionCause.Reason.UnsafeRedirect, "URL contained embedded credentials."),
            )
        }
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase().orEmpty()
        if (host.isEmpty()) {
            throw SdkmanApiException(
                "Refusing SDKMAN URL without a valid host.",
                statusCode = redirectStatusCode,
                cause = ServiceRejectionCause(ServiceRejectionCause.Reason.UnsafeRedirect, "URL lacked a valid host."),
            )
        }
        val hasInvalidPort =
            (uri.port != -1 && uri.port !in 1..65535) ||
                (hasExplicitPortColon(uri) && uri.port !in 1..65535)
        if (hasInvalidPort) {
            throw SdkmanApiException(
                "Refusing SDKMAN URL with an invalid port.",
                statusCode = redirectStatusCode,
                cause = ServiceRejectionCause(ServiceRejectionCause.Reason.UnsafeRedirect, "URL specified an invalid port."),
            )
        }
        if (scheme == "https") return
        if (scheme == "http" && allowLoopbackHttp && isLoopbackHost(host)) return
        throw SdkmanApiException(
            "Refusing non-HTTPS SDKMAN endpoint scheme '$scheme'.",
            statusCode = redirectStatusCode,
            cause = ServiceRejectionCause(ServiceRejectionCause.Reason.UnsafeRedirect, "Refusing non-HTTPS endpoint scheme."),
        )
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
                    body.isEmpty() || isHtmlResponse(response) -> ConnectivityOutcome.Service
                    else -> ConnectivityOutcome.Online
                }
            }

            else -> {
                ConnectivityOutcome.Service
            }
        }

    internal fun classifyConnectivityException(
        exception: Exception,
        usingProxy: Boolean,
    ): ConnectivityOutcome {
        val apiException = findCause<SdkmanApiException>(exception)
        return when {
            apiException?.statusCode == HTTP_PROXY_AUTH_REQUIRED -> {
                ConnectivityOutcome.ProxyAuthentication
            }

            apiException?.timedOut == true || isTimeoutThrowable(exception) -> {
                ConnectivityOutcome.Timeout
            }

            isTlsThrowable(exception) -> {
                ConnectivityOutcome.Tls
            }

            apiException?.statusCode != null -> {
                ConnectivityOutcome.Service
            }

            isProxyAuthThrowable(exception, usingProxy = usingProxy) -> {
                ConnectivityOutcome.ProxyAuthentication
            }

            findCause<ServiceRejectionCause>(exception) != null -> {
                ConnectivityOutcome.Service
            }

            anyCause(exception) { it is UnknownHostException || it is ConnectException } -> {
                ConnectivityOutcome.Service
            }

            else -> {
                val unwrapped = unwrapAsyncWrapper(exception)
                ZephyrLogger.warn("SDKMAN healthcheck failed with ${unwrapped.javaClass.simpleName}.")
                ConnectivityOutcome.Indeterminate
            }
        }
    }

    internal class RetryableRequestFailure(
        val apiException: SdkmanApiException,
    ) : Exception(apiException.message, apiException)

    internal class ServiceRejectionCause(
        val reason: Reason,
        message: String,
    ) : Exception(message) {
        enum class Reason {
            CaptivePortal,
            UnsafeRedirect,
            OversizedResponse,
        }
    }

    private data class StreamingHopContext(
        val uri: URI,
        val response: HttpResponse<InputStream>,
        val usingProxy: Boolean,
        val operation: String,
    )

    private data class TextHttpResponse(
        val statusCode: Int,
        val headers: HttpHeaders,
        val body: String,
    )

    internal class ResolvedProxy(
        val host: String,
        val port: Int,
        val username: String?,
        val password: CharArray?,
        val noProxyHosts: Set<String>,
    ) {
        private val passwordLock = Any()
        private var wiped: Boolean = false

        fun bypasses(targetHost: String): Boolean {
            if (noProxyHosts.isEmpty()) return false
            val host = normalizeBracketedHost(targetHost).lowercase()
            return noProxyHosts.any { entry ->
                val normalizedEntry = normalizeBracketedHost(entry).lowercase()
                normalizedEntry == "*" ||
                    host == normalizedEntry ||
                    (normalizedEntry.startsWith(".") && host.endsWith(normalizedEntry)) ||
                    (!normalizedEntry.startsWith(".") && host.endsWith(".$normalizedEntry"))
            }
        }

        internal fun createPasswordAuthentication(): PasswordAuthentication? {
            val user = username ?: return null
            val copy =
                synchronized(passwordLock) {
                    if (wiped) return null
                    password?.copyOf() ?: CharArray(0)
                }
            return try {
                PasswordAuthentication(user, copy)
            } finally {
                copy.fill('\u0000')
            }
        }

        internal fun wipePassword() {
            synchronized(passwordLock) {
                wiped = true
                password?.fill('\u0000')
            }
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ResolvedProxy) return false
            if (host != other.host || port != other.port || username != other.username || noProxyHosts != other.noProxyHosts) {
                return false
            }
            val selfCopy = synchronized(passwordLock) { password?.copyOf() }
            val otherCopy = synchronized(other.passwordLock) { other.password?.copyOf() }
            return try {
                selfCopy contentEquals otherCopy
            } finally {
                selfCopy?.fill('\u0000')
                otherCopy?.fill('\u0000')
            }
        }

        override fun hashCode(): Int {
            var result = host.hashCode()
            result = 31 * result + port
            result = 31 * result + (username?.hashCode() ?: 0)
            result = 31 * result + synchronized(passwordLock) { password?.contentHashCode() ?: 0 }
            result = 31 * result + noProxyHosts.hashCode()
            return result
        }

        override fun toString(): String {
            val authSummary =
                when {
                    username == null -> "none"
                    password != null -> "username=<redacted>, password=<redacted>"
                    else -> "username=<redacted>"
                }
            return "ResolvedProxy(host=$host, port=$port, auth=$authSummary, noProxyHostsCount=${noProxyHosts.size})"
        }
    }

    internal class ScopedProxySelector(
        private val proxy: ResolvedProxy,
    ) : ProxySelector() {
        private val httpProxy =
            Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved(normalizeBracketedHost(proxy.host), proxy.port))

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

    internal class ScopedProxyAuthenticator(
        private val proxy: ResolvedProxy,
    ) : Authenticator() {
        private val expectedHost = normalizeBracketedHost(proxy.host)
        private val rejectedLock = Any()
        private val rejectedRequestors = EnumSet.noneOf(RequestorType::class.java)

        internal fun clearRejectedRequestors() {
            synchronized(rejectedLock) {
                rejectedRequestors.clear()
            }
        }

        internal fun rejectedRequestorTypes(): Set<RequestorType> =
            synchronized(rejectedLock) {
                if (rejectedRequestors.isEmpty()) emptySet() else EnumSet.copyOf(rejectedRequestors)
            }

        private fun recordRejection(type: RequestorType?): PasswordAuthentication? {
            if (type != null) {
                synchronized(rejectedLock) {
                    rejectedRequestors.add(type)
                }
            }
            return null
        }

        override fun getPasswordAuthentication(): PasswordAuthentication? {
            val type = requestorType
            if (type != RequestorType.PROXY) return recordRejection(type)
            val actualHost = requestingHost?.let(::normalizeBracketedHost) ?: return recordRejection(type)
            if (!actualHost.equals(expectedHost, ignoreCase = true) || requestingPort != proxy.port) {
                return recordRejection(type)
            }
            return proxy.createPasswordAuthentication() ?: recordRejection(type)
        }
    }

    companion object {
        private const val DEFAULT_USER_AGENT = "Zephyr/Native-SDKMAN-Client"
        private const val STREAM_BUFFER_SIZE = 64 * 1024
        private const val MAX_REDIRECT_HOPS = 10
        private const val MAX_RETRY_COUNT = 5
        private const val RETRY_BASE_DELAY_MS = 100L
        private const val RETRY_MAX_DELAY_MS = 1_000L
        private const val HTTP_BAD_REQUEST = 400
        private const val HTTP_UNAUTHORIZED = 401
        private const val HTTP_NOT_FOUND = 404
        private const val HTTP_PROXY_AUTH_REQUIRED = 407
        private const val MAX_CAUSE_DEPTH = 12
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private val CLOSE_GRACE_TIMEOUT = 1.seconds
        private val MIN_EFFECTIVE_TIMEOUT = 100.milliseconds
        private val MAX_ARTIFACT_DOWNLOAD_TIMEOUT = 60.minutes
        private val HTTP_OK_RANGE = 200..299
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val RETRYABLE_HTTP_STATUS_CODES = setOf(408, 429, 500, 502, 503, 504)
        private val HTTP_407_PATTERN = Regex("""\bhttp/\d(?:\.\d)?\s+407\b""")
        private val PROXY_407_STATUS_PATTERN = Regex("""\b407\b""")

        internal fun effectiveTimeout(
            requested: Duration,
            config: SdkmanConfig,
            isArtifactDownload: Boolean = false,
        ): Duration {
            if (isArtifactDownload) {
                return requested.coerceIn(MIN_EFFECTIVE_TIMEOUT, MAX_ARTIFACT_DOWNLOAD_TIMEOUT)
            }
            val configMax = config.maxTimeSeconds.coerceAtLeast(1).seconds
            return minOf(requested, configMax).coerceAtLeast(MIN_EFFECTIVE_TIMEOUT)
        }

        internal fun sanitizeUri(uri: URI): String {
            val scheme = uri.scheme?.lowercase().orEmpty()
            val host = uri.host.orEmpty()
            val portSuffix = if (uri.port > 0) ":${uri.port}" else ""
            val path = uri.rawPath.orEmpty()
            return "$scheme://$host$portSuffix$path"
        }

        internal fun resolveProxy(environment: Map<String, String>): ResolvedProxy? {
            val (envKey, untrimmedUrl) =
                sequenceOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
                    .mapNotNull { key ->
                        environment[key]?.takeIf(String::isNotBlank)?.let { value -> key to value }
                    }.firstOrNull()
                    ?: return null
            if (untrimmedUrl.containsControlCharacters()) {
                throw SdkmanApiException("Configured proxy in $envKey is not a valid URI.")
            }
            val rawUrl = untrimmedUrl.trim()
            val uri =
                try {
                    URI.create(rawUrl)
                } catch (_: IllegalArgumentException) {
                    throw SdkmanApiException("Configured proxy in $envKey is not a valid URI.")
                }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http") {
                throw SdkmanApiException(
                    "Configured proxy in $envKey must use the 'http' scheme; missing or other proxy schemes are unsupported.",
                )
            }
            val host =
                uri.host?.trim()?.takeIf(String::isNotEmpty)
                    ?: throw SdkmanApiException("Configured proxy in $envKey does not specify a valid host.")
            val port = parseProxyPort(uri, envKey)
            val rawUserInfo = uri.rawUserInfo
            var password: CharArray? = null
            val username =
                try {
                    if (!rawUserInfo.isNullOrEmpty()) {
                        val colon = rawUserInfo.indexOf(':')
                        if (colon >= 0) {
                            val user = decodeUrlComponent(rawUserInfo.substring(0, colon))
                            password = decodeUrlComponent(rawUserInfo.substring(colon + 1)).toCharArray()
                            user
                        } else {
                            decodeUrlComponent(rawUserInfo)
                        }
                    } else {
                        null
                    }
                } catch (_: IllegalArgumentException) {
                    password?.fill('\u0000')
                    throw SdkmanApiException("Configured proxy in $envKey contains invalid percent-encoded userinfo.")
                }
            if (username != null && (':' in username || username.containsControlCharacters())) {
                password?.fill('\u0000')
                throw SdkmanApiException("Configured proxy in $envKey contains invalid characters in proxy username.")
            }
            if (password != null && password.any(Char::isControlCharacter)) {
                password.fill('\u0000')
                throw SdkmanApiException("Configured proxy in $envKey contains invalid characters in proxy password.")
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

        private fun hasExplicitPortColon(uri: URI): Boolean {
            val rawAuthority = uri.rawAuthority.orEmpty()
            val hostPort = rawAuthority.substringAfter('@', rawAuthority)
            return if (hostPort.startsWith('[')) {
                hostPort.substringAfter(']', "").startsWith(':')
            } else {
                ':' in hostPort
            }
        }

        private fun parseProxyPort(
            uri: URI,
            envKey: String,
        ): Int {
            if (hasExplicitPortColon(uri)) {
                if (uri.port !in 1..65535) {
                    throw SdkmanApiException("Configured proxy in $envKey does not specify a valid port.")
                }
                return uri.port
            }
            if (uri.port != -1 && uri.port !in 1..65535) {
                throw SdkmanApiException("Configured proxy in $envKey does not specify a valid port.")
            }
            return if (uri.port in 1..65535) uri.port else 80
        }

        internal fun resolveBrokerArchiveType(
            headerValues: List<String>,
            resolvedTargetUrl: String,
            contentDisposition: String?,
        ): Pair<SdkmanArchiveType, Boolean> {
            if (headerValues.isEmpty()) {
                return SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = null,
                    url = resolvedTargetUrl,
                    contentDisposition = contentDisposition,
                ) to false
            }
            if (headerValues.any(String::containsControlCharacters)) {
                return SdkmanArchiveType.Unknown to true
            }
            val normalized = headerValues.map { it.trim().lowercase() }
            val hasBlank = normalized.any(String::isEmpty)
            val distinctValues = normalized.filterTo(linkedSetOf(), String::isNotEmpty)
            if (distinctValues.isEmpty()) {
                return SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = null,
                    url = resolvedTargetUrl,
                    contentDisposition = contentDisposition,
                ) to false
            }
            if (hasBlank || distinctValues.size > 1) {
                return SdkmanArchiveType.Unknown to true
            }
            val resolved =
                SdkmanArchiveType.fromHeaderOrUrl(
                    headerValue = distinctValues.single(),
                    url = resolvedTargetUrl,
                    contentDisposition = contentDisposition,
                )
            return resolved to true
        }

        internal fun extractSdkmanHeaders(headers: Map<String, List<String>>): Map<String, String> {
            val result = linkedMapOf<String, String>()
            headers.forEach { (name, values) ->
                if (!name.startsWith("X-Sdkman", ignoreCase = true) || name.containsControlCharacters()) {
                    return@forEach
                }
                if (values.any(String::containsControlCharacters)) {
                    return@forEach
                }
                val value = values.firstOrNull()?.trim().orEmpty()
                if (value.isNotEmpty()) {
                    result[name] = value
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

        private fun normalizeBracketedHost(host: String): String = host.trim().trim('[', ']')

        private fun decodeUrlComponent(raw: String): String = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8)

        private fun isLoopbackHttpUri(uri: URI): Boolean =
            uri.scheme.equals("http", ignoreCase = true) && isLoopbackHost(uri.host.orEmpty())

        private fun isLoopbackHost(host: String): Boolean {
            val normalized = normalizeBracketedHost(host).lowercase()
            return normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1"
        }

        private fun isHtmlResponse(response: TextHttpResponse): Boolean {
            val hasHtmlContentType =
                response.headers.allValues("Content-Type").any { rawHeader ->
                    val mediaType = rawHeader.substringBefore(';').trim().lowercase()
                    mediaType == "text/html" || mediaType == "application/xhtml+xml"
                }
            return hasHtmlContentType || looksLikeHtml(response.body)
        }

        private fun looksLikeHtml(body: String): Boolean {
            val lower = body.lowercase()
            return "<!doctype" in lower ||
                "<html" in lower ||
                "<head" in lower ||
                "<body" in lower ||
                "<script" in lower ||
                "<meta" in lower ||
                "<title" in lower
        }

        private inline fun <reified T : Throwable> findCause(error: Throwable): T? {
            var current: Throwable? = error
            val visited = ArrayList<Throwable>(MAX_CAUSE_DEPTH + 1)
            var depth = 0
            while (current != null && depth <= MAX_CAUSE_DEPTH) {
                if (current is T) return current
                visited.add(current)
                val next = current.cause
                if (next == null || visited.any { it === next }) break
                current = next
                depth += 1
            }
            return null
        }

        private fun anyCause(
            error: Throwable,
            predicate: (Throwable) -> Boolean,
        ): Boolean {
            var current: Throwable? = error
            val visited = ArrayList<Throwable>(MAX_CAUSE_DEPTH + 1)
            var depth = 0
            while (current != null && depth <= MAX_CAUSE_DEPTH) {
                if (predicate(current)) return true
                visited.add(current)
                val next = current.cause
                if (next == null || visited.any { it === next }) break
                current = next
                depth += 1
            }
            return false
        }

        private fun unwrapAsyncWrapper(error: Throwable): Throwable {
            var current = error
            val visited = ArrayList<Throwable>(MAX_CAUSE_DEPTH + 1)
            var depth = 0
            while ((current is CompletionException || current is ExecutionException) && depth < MAX_CAUSE_DEPTH) {
                visited.add(current)
                val next = current.cause ?: break
                if (visited.any { it === next }) break
                current = next
                depth += 1
            }
            return current
        }

        private fun isTlsThrowable(error: Throwable): Boolean =
            anyCause(error) { cause ->
                cause is SSLException ||
                    cause is CertificateException ||
                    cause is CertPathBuilderException
            }

        private fun isTimeoutThrowable(error: Throwable): Boolean =
            anyCause(error) { cause ->
                cause is HttpConnectTimeoutException ||
                    cause is HttpTimeoutException ||
                    cause is SocketTimeoutException
            }

        private fun isServerAuthNoCredentialsFailure(
            error: Throwable,
            scopedAuthenticator: ScopedProxyAuthenticator?,
        ): Boolean {
            if (scopedAuthenticator == null) return false
            val rejected = scopedAuthenticator.rejectedRequestorTypes()
            if (Authenticator.RequestorType.SERVER !in rejected || Authenticator.RequestorType.PROXY in rejected) {
                return false
            }
            return anyCause(error) { cause ->
                cause is IOException &&
                    cause !is SdkmanApiException &&
                    "no credentials provided" in cause.message.orEmpty().lowercase()
            }
        }

        private fun isProxyAuthThrowable(
            error: Throwable,
            usingProxy: Boolean,
        ): Boolean =
            anyCause(error) { cause ->
                if (cause is SdkmanApiException && cause.statusCode == HTTP_PROXY_AUTH_REQUIRED) {
                    return@anyCause true
                }
                val msg = cause.message.orEmpty().lowercase()
                val hasHttp407 =
                    HTTP_407_PATTERN.containsMatchIn(msg) ||
                        (
                            (
                                "unable to tunnel through proxy" in msg ||
                                    "proxy returns" in msg ||
                                    "tunnel failed" in msg ||
                                    "proxy-authenticate" in msg
                            ) &&
                                PROXY_407_STATUS_PATTERN.containsMatchIn(msg)
                        )
                val hasExplicitProxyAuthMessage =
                    "proxy authentication" in msg ||
                        "proxy credential" in msg
                val hasProxyAuthFilterMessage =
                    usingProxy &&
                        (
                            "too many authentication attempts" in msg ||
                                "no credentials provided" in msg ||
                                "no authenticator set" in msg
                        )
                hasHttp407 || hasExplicitProxyAuthMessage || hasProxyAuthFilterMessage
            }

        private fun isRetryableNetworkFailure(
            error: Throwable,
            usingProxy: Boolean,
        ): Boolean {
            if (isTlsThrowable(error)) return false
            if (isProxyAuthThrowable(error, usingProxy = usingProxy)) return false
            return anyCause(error) { it is IOException && it !is SdkmanApiException }
        }

        private fun InputStream?.closeQuietly() {
            if (this != null) {
                runCatching { close() }
            }
        }
    }
}
