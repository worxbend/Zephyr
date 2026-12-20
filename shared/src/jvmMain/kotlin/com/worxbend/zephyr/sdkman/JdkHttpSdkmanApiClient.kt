package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.data.ProxyEnvironmentProvider
import com.worxbend.zephyr.domain.ConnectivityDiagnostic
import com.worxbend.zephyr.domain.ConnectivityOutcome
import com.worxbend.zephyr.domain.ConnectivityRouteKind
import com.worxbend.zephyr.domain.boundedConnectivityLatencyMillis
import com.worxbend.zephyr.domain.containsControlCharacters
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
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.cert.CertPathBuilderException
import java.security.cert.CertificateException
import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import javax.net.ssl.SSLException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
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
            val startedNanos = System.nanoTime()
            var route = ConnectivityRouteKind.Direct
            var resolvedProxy: ResolvedProxy? = null
            val outcome =
                try {
                    val uri = URI.create("$normalizedCandidatesBase/healthcheck")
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
                    val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
                    classifyHealthResponse(response)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (exception: Exception) {
                    classifyConnectivityException(exception)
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
            val resolvedProxy = resolveConfiguredProxy()
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "fetch candidate list")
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
            val resolvedProxy = resolveConfiguredProxy()
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "fetch candidate catalog")
            if (looksLikeHtml(response.body)) {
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
            val uri = URI.create("$normalizedCandidatesBase/candidates/default/${encodePathSegment(candidate)}")
            val resolvedProxy = resolveConfiguredProxy()
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            if (response.statusCode == HTTP_BAD_REQUEST || response.statusCode == HTTP_NOT_FOUND) {
                return@withContext null
            }
            ensureSuccessText(response, "fetch default version for $candidate")
            val trimmed = response.body.trim()
            if (trimmed.isEmpty() || looksLikeHtml(trimmed) || !isValidSdkmanVersion(trimmed)) null else trimmed
        }

    override suspend fun validateVersion(
        candidate: String,
        version: String,
        platform: SdkmanPlatform,
        config: SdkmanConfig,
        timeout: Duration,
    ): Boolean =
        withContext(ioDispatcher) {
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/validate/" +
                        "${encodePathSegment(candidate)}/${encodePathSegment(version)}/${encodePathSegment(platform.apiCode)}",
                )
            val resolvedProxy = resolveConfiguredProxy()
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
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(platform.apiCode)}/versions/all",
                )
            val resolvedProxy = resolveConfiguredProxy()
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "fetch all versions for $candidate")
            if (looksLikeHtml(response.body)) {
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
            val encodedCurrent = encodeQueryValue(current.orEmpty())
            val encodedInstalled = encodeQueryValue(installed.joinToString(","))
            val uri =
                URI.create(
                    "$normalizedCandidatesBase/candidates/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(platform.apiCode)}/versions/list?current=$encodedCurrent&installed=$encodedInstalled",
                )
            val resolvedProxy = resolveConfiguredProxy()
            val response = executeTextRequest(uri, config, timeout, resolvedProxy, followRedirects = true)
            ensureSuccessText(response, "fetch version list for $candidate")
            if (looksLikeHtml(response.body)) {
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
            val brokerUri =
                URI.create(
                    "$normalizedBrokerBase/download/${encodePathSegment(candidate)}/" +
                        "${encodePathSegment(version)}/${encodePathSegment(platform.apiCode)}",
                )
            validateTargetUri(brokerUri)
            val resolvedProxy = resolveConfiguredProxy()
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
                        val response = sendRequest(client, request, HttpResponse.BodyHandlers.discarding(), operation)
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
                        val archiveTypeHeader = response.headers().firstValue("X-Sdkman-ArchiveType").orElse(null)
                        val contentDisposition = response.headers().firstValue("Content-Disposition").orElse(null)
                        val archiveType =
                            SdkmanArchiveType.fromHeaderOrUrl(
                                headerValue = archiveTypeHeader,
                                url = sanitizeUri(resolvedTarget),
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
            val initialUri = parseTargetUri(spec.downloadUrl, "downloading ${spec.candidate} ${spec.version}")
            validateTargetUri(initialUri)
            val resolvedProxy = resolveConfiguredProxy()
            val requestTimeout = effectiveTimeout(timeout, config, isArtifactDownload = true)
            val operation = "download ${spec.candidate} ${spec.version}"
            withHttpClient(config, resolvedProxy) { client ->
                executeWithRetries(
                    config = config,
                    attemptTimeout = requestTimeout,
                    isArtifactDownload = true,
                    onRetryCleanup = { runCatching { Files.deleteIfExists(destination) } },
                ) { attemptDeadline, canRetry ->
                    withRequestDeadline(attemptDeadline, operation) {
                        val attemptStart = TimeSource.Monotonic.markNow()
                        var currentUri = initialUri
                        var hops = 0
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            validateTargetUri(currentUri)
                            val hopTimeout = remainingHopTimeout(attemptStart, attemptDeadline, operation)
                            val request =
                                HttpRequest
                                    .newBuilder(currentUri)
                                    .GET()
                                    .timeout(hopTimeout.toJavaDuration())
                                    .header("User-Agent", userAgent)
                                    .header("Accept", "*/*")
                                    .build()
                            val response =
                                sendRequest(
                                    client = client,
                                    request = request,
                                    bodyHandler = HttpResponse.BodyHandlers.ofInputStream(),
                                    operation = operation,
                                )
                            var bodyHandled = false
                            try {
                                val status = response.statusCode()
                                if (status in REDIRECT_STATUS_CODES) {
                                    response.body().closeQuietly()
                                    bodyHandled = true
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
                                                "Redirect response missing Location header while downloading " +
                                                    "${spec.candidate} ${spec.version}.",
                                                statusCode = status,
                                            )
                                    currentUri =
                                        resolveRedirectUri(
                                            baseUri = currentUri,
                                            rawLocation = nextLocation,
                                            statusCode = status,
                                            context = "downloading ${spec.candidate} ${spec.version}",
                                        )
                                    validateTargetUri(currentUri, redirectStatusCode = status)
                                    continue
                                }
                                if (status !in HTTP_OK_RANGE) {
                                    response.body().closeQuietly()
                                    bodyHandled = true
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
                                val advertisedLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L)
                                if (advertisedLength > maxBytes) {
                                    response.body().closeQuietly()
                                    bodyHandled = true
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
                                val contentDisposition = response.headers().firstValue("Content-Disposition").orElse(null)
                                val safeFinalUrl = sanitizeUri(currentUri)
                                val explicitBrokerArchiveHeader =
                                    spec.rawSdkmanHeaders.entries
                                        .firstOrNull { it.key.equals("X-Sdkman-ArchiveType", ignoreCase = true) }
                                        ?.value
                                val resolvedType =
                                    if (spec.archiveType != SdkmanArchiveType.Unknown) {
                                        spec.archiveType
                                    } else {
                                        SdkmanArchiveType.fromHeaderOrUrl(
                                            headerValue = explicitBrokerArchiveHeader,
                                            url = safeFinalUrl,
                                            contentDisposition = contentDisposition,
                                        )
                                    }
                                bodyHandled = true
                                val bytesWritten = streamToFile(response.body(), destination, maxBytes, operation)
                                return@withRequestDeadline DownloadedArtifact(
                                    file = destination,
                                    bytesWritten = bytesWritten,
                                    resolvedArchiveType = resolvedType,
                                    finalUrl = safeFinalUrl,
                                )
                            } finally {
                                if (!bodyHandled) {
                                    response.body().closeQuietly()
                                }
                            }
                        }
                        @Suppress("UNREACHABLE_CODE")
                        error("Unreachable download loop exit.")
                    }
                }
            }
        }

    private suspend fun executeTextRequest(
        initialUri: URI,
        config: SdkmanConfig,
        timeout: Duration,
        resolvedProxy: ResolvedProxy?,
        followRedirects: Boolean,
    ): TextHttpResponse {
        val requestTimeout = effectiveTimeout(timeout, config, isArtifactDownload = false)
        val initialOperation = "query ${sanitizeUri(initialUri)}"
        return withHttpClient(config, resolvedProxy) { client ->
            validateTargetUri(initialUri)
            executeWithRetries(config = config, attemptTimeout = requestTimeout) { attemptDeadline, canRetry ->
                withRequestDeadline(attemptDeadline, initialOperation) {
                    val attemptStart = TimeSource.Monotonic.markNow()
                    var currentUri = initialUri
                    var hops = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        validateTargetUri(currentUri)
                        val operation = "query ${sanitizeUri(currentUri)}"
                        val hopTimeout = remainingHopTimeout(attemptStart, attemptDeadline, operation)
                        val request =
                            HttpRequest
                                .newBuilder(currentUri)
                                .GET()
                                .timeout(hopTimeout.toJavaDuration())
                                .header("User-Agent", userAgent)
                                .header("Accept", "text/plain, */*;q=0.5")
                                .build()
                        val response = sendRequest(client, request, HttpResponse.BodyHandlers.ofInputStream(), operation)
                        var bodyHandled = false
                        try {
                            val status = response.statusCode()
                            if (followRedirects && status in REDIRECT_STATUS_CODES) {
                                response.body().closeQuietly()
                                bodyHandled = true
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
                                currentUri =
                                    resolveRedirectUri(
                                        baseUri = currentUri,
                                        rawLocation = location,
                                        statusCode = status,
                                        context = "querying SDKMAN API",
                                    )
                                validateTargetUri(currentUri, redirectStatusCode = status)
                                continue
                            }
                            if (canRetry && status in RETRYABLE_HTTP_STATUS_CODES) {
                                response.body().closeQuietly()
                                bodyHandled = true
                                throw RetryableRequestFailure(
                                    SdkmanApiException(
                                        "SDKMAN API returned transient HTTP $status while attempting to $operation.",
                                        statusCode = status,
                                    ),
                                )
                            }
                            val advertisedLength = response.headers().firstValueAsLong("Content-Length").orElse(-1L)
                            if (advertisedLength > SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES) {
                                response.body().closeQuietly()
                                bodyHandled = true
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
                            bodyHandled = true
                            val bodyBytes = readBoundedStream(response.body(), SdkmanApiClient.DEFAULT_MAX_METADATA_BYTES, operation)
                            return@withRequestDeadline TextHttpResponse(
                                statusCode = status,
                                headers = response.headers(),
                                body = bodyBytes.toString(StandardCharsets.UTF_8),
                            )
                        } finally {
                            if (!bodyHandled) {
                                response.body().closeQuietly()
                            }
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    error("Unreachable text request loop exit.")
                }
            }
        }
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
    ): HttpResponse<T> {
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
            val apiException =
                SdkmanApiException(
                    "SDKMAN network request failed while attempting to $operation: ${unwrapped.javaClass.simpleName}",
                    cause = unwrapped,
                )
            if (isRetryableNetworkFailure(unwrapped)) {
                throw RetryableRequestFailure(apiException)
            }
            throw apiException
        }
    }

    private suspend fun readBoundedStream(
        stream: InputStream,
        maxBytes: Long,
        operation: String,
    ): ByteArray {
        val cancelJob = Job(parent = currentCoroutineContext()[Job])
        val cancelHandle =
            cancelJob.invokeOnCompletion { cause ->
                if (cause != null) {
                    stream.closeQuietly()
                }
            }
        return try {
            currentCoroutineContext().ensureActive()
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
                            throw wrapStreamIoException(io, operation, retryable = true)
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
                }
                currentCoroutineContext().ensureActive()
                output.toByteArray()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (api: SdkmanApiException) {
            throw api
        } catch (retryable: RetryableRequestFailure) {
            throw retryable
        } catch (io: IOException) {
            currentCoroutineContext().ensureActive()
            throw wrapStreamIoException(io, operation, retryable = true)
        } finally {
            cancelHandle.dispose()
            cancelJob.complete()
        }
    }

    private suspend fun streamToFile(
        stream: InputStream,
        destination: Path,
        maxBytes: Long,
        operation: String,
    ): Long {
        var total = 0L
        val cancelJob = Job(parent = currentCoroutineContext()[Job])
        val cancelHandle =
            cancelJob.invokeOnCompletion { cause ->
                if (cause != null) {
                    stream.closeQuietly()
                }
            }
        return try {
            currentCoroutineContext().ensureActive()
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
                                    throw wrapStreamIoException(io, operation, retryable = true)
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
                        }
                        currentCoroutineContext().ensureActive()
                        output.flush()
                    }
            }
            total
        } catch (failure: Throwable) {
            runCatching { Files.deleteIfExists(destination) }
            when (failure) {
                is CancellationException,
                is SdkmanApiException,
                is RetryableRequestFailure,
                -> {
                    throw failure
                }

                is IOException -> {
                    currentCoroutineContext().ensureActive()
                    throw wrapStreamIoException(failure, operation, retryable = false)
                }

                else -> {
                    throw failure
                }
            }
        } finally {
            cancelHandle.dispose()
            cancelJob.complete()
        }
    }

    private fun wrapStreamIoException(
        io: IOException,
        operation: String,
        retryable: Boolean,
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
        val shouldRetry = retryable && (timedOut || isRetryableNetworkFailure(unwrapped))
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
                    body.isEmpty() || looksLikeHtml(body) -> ConnectivityOutcome.Service
                    else -> ConnectivityOutcome.Online
                }
            }

            else -> {
                ConnectivityOutcome.Service
            }
        }

    private fun classifyConnectivityException(exception: Exception): ConnectivityOutcome {
        val apiException = findCause<SdkmanApiException>(exception)
        return when {
            apiException?.statusCode == HTTP_PROXY_AUTH_REQUIRED -> {
                ConnectivityOutcome.ProxyAuthentication
            }

            apiException?.timedOut == true || isTimeoutThrowable(exception) -> {
                ConnectivityOutcome.Timeout
            }

            isProxyAuthThrowable(exception) -> {
                ConnectivityOutcome.ProxyAuthentication
            }

            isTlsThrowable(exception) -> {
                ConnectivityOutcome.Tls
            }

            apiException?.statusCode != null -> {
                ConnectivityOutcome.Service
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

        internal fun wipePassword() {
            password?.fill('\u0000')
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ResolvedProxy) return false
            return host == other.host &&
                port == other.port &&
                username == other.username &&
                (password contentEquals other.password) &&
                noProxyHosts == other.noProxyHosts
        }

        override fun hashCode(): Int {
            var result = host.hashCode()
            result = 31 * result + port
            result = 31 * result + (username?.hashCode() ?: 0)
            result = 31 * result + (password?.contentHashCode() ?: 0)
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

        override fun getPasswordAuthentication(): PasswordAuthentication? {
            if (requestorType != RequestorType.PROXY) return null
            val actualHost = requestingHost?.let(::normalizeBracketedHost) ?: return null
            if (!actualHost.equals(expectedHost, ignoreCase = true) || requestingPort != proxy.port) {
                return null
            }
            val user = proxy.username ?: return null
            val pass = proxy.password?.copyOf() ?: CharArray(0)
            return PasswordAuthentication(user, pass)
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
            val (envKey, rawUrl) =
                sequenceOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy")
                    .mapNotNull { key ->
                        environment[key]?.trim()?.takeIf(String::isNotEmpty)?.let { value -> key to value }
                    }.firstOrNull()
                    ?: return null
            if (rawUrl.containsControlCharacters()) {
                throw SdkmanApiException("Configured proxy in $envKey is not a valid URI.")
            }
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
            val (username, password) =
                try {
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
                } catch (_: IllegalArgumentException) {
                    throw SdkmanApiException("Configured proxy in $envKey contains invalid percent-encoded userinfo.")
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

        private fun parseProxyPort(
            uri: URI,
            envKey: String,
        ): Int {
            val rawAuthority = uri.rawAuthority.orEmpty()
            val hostPort = rawAuthority.substringAfter('@', rawAuthority)
            val hasExplicitColon =
                if (hostPort.startsWith('[')) {
                    hostPort.substringAfter(']', "").startsWith(':')
                } else {
                    ':' in hostPort
                }
            if (hasExplicitColon) {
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

        private fun normalizeBracketedHost(host: String): String = host.trim().trim('[', ']')

        private fun decodeUrlComponent(raw: String): String = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8)

        private fun isLoopbackHttpUri(uri: URI): Boolean =
            uri.scheme.equals("http", ignoreCase = true) && isLoopbackHost(uri.host.orEmpty())

        private fun isLoopbackHost(host: String): Boolean {
            val normalized = normalizeBracketedHost(host).lowercase()
            return normalized == "localhost" || normalized == "127.0.0.1" || normalized == "::1"
        }

        private fun looksLikeHtml(body: String): Boolean {
            val lower = body.lowercase()
            return "<html" in lower || "<!doctype html" in lower || "<body" in lower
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

        private fun isProxyAuthThrowable(error: Throwable): Boolean =
            anyCause(error) { cause ->
                if (cause is SdkmanApiException && cause.statusCode == HTTP_PROXY_AUTH_REQUIRED) {
                    return@anyCause true
                }
                val msg = cause.message.orEmpty().lowercase()
                "407" in msg ||
                    "proxy authentication" in msg ||
                    "proxy credential" in msg ||
                    "too many authentication attempts" in msg ||
                    "no credentials provided" in msg
            }

        private fun isRetryableNetworkFailure(error: Throwable): Boolean {
            if (isTlsThrowable(error)) return false
            if (isProxyAuthThrowable(error)) return false
            return anyCause(error) { it is IOException && it !is SdkmanApiException }
        }

        private fun InputStream.closeQuietly() {
            runCatching { close() }
        }
    }
}
