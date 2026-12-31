package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.ktorclientext.useOwned
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray

internal sealed interface KodexDistributionManifestResult {
    data class Available(val manifest: KodexDistributionManifest) : KodexDistributionManifestResult
    data class NotModified(val etag: String?) : KodexDistributionManifestResult
    data object NotFound : KodexDistributionManifestResult
    data class RedirectForbidden(val statusCode: Int) : KodexDistributionManifestResult
    data class HttpError(
        val statusCode: Int,
        val retryAfterSeconds: Long?,
        val retryable: Boolean,
    ) : KodexDistributionManifestResult
    data object TooLarge : KodexDistributionManifestResult
    data class InvalidManifest(
        val kind: KodexDistributionManifestInvalidKind,
        val reason: String,
    ) : KodexDistributionManifestResult
    data object TimedOut : KodexDistributionManifestResult
    data class TransportError(val reason: String) : KodexDistributionManifestResult
}

internal enum class KodexDistributionTransport {
    StaticOss,
    BackendOrigin,
}

internal enum class KodexDistributionDownloadFailureKind {
    TimedOut,
    RedirectForbidden,
    HttpError,
    InvalidResponse,
    WireSizeExceeded,
    DecodedSizeExceeded,
    CorruptStream,
    SizeMismatch,
    Sha256Mismatch,
    InvalidExecutableHeader,
    TransportError,
    LocalStorageError,
}

internal data class KodexDistributionAttemptFailure(
    val transport: KodexDistributionTransport,
    val kind: KodexDistributionDownloadFailureKind,
    val reason: String,
    val httpStatus: Int? = null,
    val retryAfterSeconds: Long? = null,
)

internal sealed interface KodexDistributionDownloadEvent {
    data class AttemptStarted(
        val transport: KodexDistributionTransport,
        val candidate: KodexDistributionCandidate,
    ) : KodexDistributionDownloadEvent

    data class StaticFallback(
        val failure: KodexDistributionAttemptFailure,
        val candidate: KodexDistributionCandidate,
    ) : KodexDistributionDownloadEvent
}

internal sealed interface KodexDistributionDownloadResult<out T> {
    data class Verified<T>(
        val staged: T,
        val candidate: KodexDistributionCandidate,
        val transport: KodexDistributionTransport,
        val sha256: String,
        val size: Long,
        val staticAttemptFailure: KodexDistributionAttemptFailure? = null,
    ) : KodexDistributionDownloadResult<T>

    data class Failed(
        val failure: KodexDistributionAttemptFailure,
        val staticAttemptFailure: KodexDistributionAttemptFailure? = null,
    ) : KodexDistributionDownloadResult<Nothing>
}

/**
 * Runs [block] against an exclusively owned, credential-free, redirect-disabled platform
 * [HttpClient] configured with [budgets].
 */
internal suspend fun <R> withKodexDistributionHttp(
    budgets: KodexDistributionBudgets = KodexDistributionBudgets(),
    block: suspend (KodexDistributionClient) -> R,
): R = createPlatformHttpClient {
    followRedirects = false
    expectSuccess = false
    install(HttpTimeout) {
        connectTimeoutMillis = budgets.connectTimeoutMillis
    }
}.useOwned { http ->
    block(KodexDistributionClient(http = http, budgets = budgets))
}

/**
 * Credential-free, redirect-forbidding manifest and single-binary distribution client (§1).
 *
 * Consumes only the caller-supplied [KodexDistributionSource] / [KodexDistributionCandidate] and
 * delivers bounded, verified chunks to the installation transaction's [KodexDistributionWritePort].
 */
internal class KodexDistributionClient(
    private val http: HttpClient,
    val budgets: KodexDistributionBudgets = KodexDistributionBudgets(),
) {
    /**
     * Fetches and strictly validates `/downloads/cli/manifest.json` from [source] within the 5s
     * manifest timeout (and any remaining enclosing [budget]).
     */
    suspend fun fetchManifest(
        source: KodexDistributionSource,
        ifNoneMatch: String? = null,
        bypassCache: Boolean = false,
        budget: KodexDistributionBudgetWindow? = null,
    ): KodexDistributionManifestResult {
        val timeoutMillis = budget?.nextManifestTimeoutMillis() ?: budgets.manifestTimeoutMillis
        if (timeoutMillis <= 0L) return KodexDistributionManifestResult.TimedOut

        val sentEtag = if (!bypassCache) ifNoneMatch?.takeIf(KodexDistributionEtagPattern::matches) else null
        val url = source.manifestUrl
        val expectedUrl = Url(url)

        return try {
            withTimeoutOrNull(timeoutMillis) {
                http.prepareGet(url) {
                    expectSuccess = false
                    applyRequestTimeouts(timeoutMillis)
                    header(HttpHeaders.Accept, "application/json")
                    header(HttpHeaders.AcceptEncoding, "identity")
                    if (bypassCache) {
                        header(HttpHeaders.CacheControl, "no-cache")
                    } else if (sentEtag != null) {
                        header(HttpHeaders.IfNoneMatch, sentEtag)
                    }
                }.execute { response ->
                    if (!responseMatchesRequestedUrl(response, expectedUrl)) {
                        return@execute KodexDistributionManifestResult.RedirectForbidden(response.status.value)
                    }
                    when (response.status) {
                        HttpStatusCode.NotModified -> {
                            if (sentEtag == null) {
                                KodexDistributionManifestResult.HttpError(
                                    statusCode = HttpStatusCode.NotModified.value,
                                    retryAfterSeconds = null,
                                    retryable = false,
                                )
                            } else {
                                val responseEtag = response.headers[HttpHeaders.ETag]
                                    ?.takeIf(KodexDistributionEtagPattern::matches)
                                KodexDistributionManifestResult.NotModified(responseEtag ?: sentEtag)
                            }
                        }
                        HttpStatusCode.NotFound -> KodexDistributionManifestResult.NotFound
                        HttpStatusCode.OK -> {
                            val encodings = normalizedContentEncodings(response)
                            if (encodings.isNotEmpty() && encodings != listOf("identity")) {
                                return@execute KodexDistributionManifestResult.InvalidManifest(
                                    KodexDistributionManifestInvalidKind.BadJson,
                                    "CLI manifest returned unexpected Content-Encoding.",
                                )
                            }
                            val declaredLength = response.headers[HttpHeaders.ContentLength]?.trim()?.toLongOrNull()
                            if (declaredLength != null && declaredLength > KodexDistributionMaxManifestBytes.toLong()) {
                                return@execute KodexDistributionManifestResult.TooLarge
                            }
                            val channel = response.bodyAsChannel()
                            val bytes = try {
                                channel.readBuffer(KodexDistributionMaxManifestBytes + 1L).readByteArray()
                            } finally {
                                channel.cancel(null)
                            }
                            if (bytes.size > KodexDistributionMaxManifestBytes) {
                                return@execute KodexDistributionManifestResult.TooLarge
                            }
                            val responseEtag = response.headers[HttpHeaders.ETag]
                                ?.takeIf(KodexDistributionEtagPattern::matches)
                            when (val parsed = parseAndValidateKodexDistributionManifest(source, bytes, responseEtag)) {
                                is KodexDistributionManifestParseResult.Valid ->
                                    KodexDistributionManifestResult.Available(parsed.manifest)
                                is KodexDistributionManifestParseResult.Invalid ->
                                    KodexDistributionManifestResult.InvalidManifest(parsed.kind, parsed.reason)
                            }
                        }
                        else -> {
                            val code = response.status.value
                            if (code in 300..399) {
                                KodexDistributionManifestResult.RedirectForbidden(code)
                            } else {
                                KodexDistributionManifestResult.HttpError(
                                    statusCode = code,
                                    retryAfterSeconds = parseRetryAfterSeconds(response.headers[HttpHeaders.RetryAfter]),
                                    retryable = code == HttpStatusCode.TooManyRequests.value || code in 500..599,
                                )
                            }
                        }
                    }
                }
            } ?: KodexDistributionManifestResult.TimedOut
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            KodexDistributionManifestResult.TransportError(failure.safeClientAgentCause())
        }
    }

    /**
     * Downloads and authenticates [candidate] into the caller's exclusive same-directory
     * [writePort] within the unified 90s download budget (and any enclosing 120s [budget]).
     *
     * When [candidate.staticGzipUrl] is present (official bound source with `static_base_url` and
     * `gzip_available = true`), tries OSS first for at most 30s. If the OSS attempt fails for a
     * non-storage reason, its temporary stage is discarded cleanly before falling back once to the
     * bound backend origin. Local storage or cleanup failures abort immediately without retrying.
     */
    suspend fun <T> downloadAndVerify(
        candidate: KodexDistributionCandidate,
        writePort: KodexDistributionWritePort<T>,
        budget: KodexDistributionBudgetWindow? = null,
        onEvent: ((KodexDistributionDownloadEvent) -> Unit)? = null,
    ): KodexDistributionDownloadResult<T> {
        val effectiveBudget = budget ?: KodexDistributionBudgetWindow(budgets)
        val downloadWindow = effectiveBudget.beginDownloadWindow()
        var staticFailure: KodexDistributionAttemptFailure? = null

        val staticUrl = candidate.staticGzipUrl
        if (staticUrl != null) {
            val staticTimeout = downloadWindow.nextStaticTimeoutMillis()
            if (staticTimeout <= 0L) {
                return KodexDistributionDownloadResult.Failed(
                    failure = KodexDistributionAttemptFailure(
                        transport = KodexDistributionTransport.StaticOss,
                        kind = KodexDistributionDownloadFailureKind.TimedOut,
                        reason = "Download budget exhausted before static OSS attempt.",
                    ),
                )
            }
            onEvent?.invoke(
                KodexDistributionDownloadEvent.AttemptStarted(
                    transport = KodexDistributionTransport.StaticOss,
                    candidate = candidate,
                ),
            )
            when (
                val attempt = attemptSingleDownload(
                    url = staticUrl,
                    transport = KodexDistributionTransport.StaticOss,
                    timeoutMillis = staticTimeout,
                    acceptGzip = false,
                    gzipObject = true,
                    candidate = candidate,
                    writePort = writePort,
                )
            ) {
                is SingleAttemptResult.Verified -> return KodexDistributionDownloadResult.Verified(
                    staged = attempt.staged,
                    candidate = candidate,
                    transport = KodexDistributionTransport.StaticOss,
                    sha256 = attempt.sha256,
                    size = attempt.size,
                )
                is SingleAttemptResult.Failed -> {
                    if (attempt.failure.kind == KodexDistributionDownloadFailureKind.LocalStorageError) {
                        return KodexDistributionDownloadResult.Failed(failure = attempt.failure)
                    }
                    currentCoroutineContext().ensureActive()
                    staticFailure = attempt.failure
                    onEvent?.invoke(
                        KodexDistributionDownloadEvent.StaticFallback(
                            failure = attempt.failure,
                            candidate = candidate,
                        ),
                    )
                }
            }
        }

        val backendTimeout = downloadWindow.nextBackendTimeoutMillis()
        if (backendTimeout <= 0L) {
            return KodexDistributionDownloadResult.Failed(
                failure = KodexDistributionAttemptFailure(
                    transport = KodexDistributionTransport.BackendOrigin,
                    kind = KodexDistributionDownloadFailureKind.TimedOut,
                    reason = "Download budget (${budgets.totalDownloadBudgetMillis}ms) exhausted before backend download.",
                ),
                staticAttemptFailure = staticFailure,
            )
        }
        onEvent?.invoke(
            KodexDistributionDownloadEvent.AttemptStarted(
                transport = KodexDistributionTransport.BackendOrigin,
                candidate = candidate,
            ),
        )
        return when (
            val attempt = attemptSingleDownload(
                url = candidate.backendBinaryUrl,
                transport = KodexDistributionTransport.BackendOrigin,
                timeoutMillis = backendTimeout,
                acceptGzip = candidate.artifact.gzipAvailable,
                gzipObject = false,
                candidate = candidate,
                writePort = writePort,
            )
        ) {
            is SingleAttemptResult.Verified -> KodexDistributionDownloadResult.Verified(
                staged = attempt.staged,
                candidate = candidate,
                transport = KodexDistributionTransport.BackendOrigin,
                sha256 = attempt.sha256,
                size = attempt.size,
                staticAttemptFailure = staticFailure,
            )
            is SingleAttemptResult.Failed -> KodexDistributionDownloadResult.Failed(
                failure = attempt.failure,
                staticAttemptFailure = staticFailure,
            )
        }
    }

    private suspend fun <T> attemptSingleDownload(
        url: String,
        transport: KodexDistributionTransport,
        timeoutMillis: Long,
        acceptGzip: Boolean,
        gzipObject: Boolean,
        candidate: KodexDistributionCandidate,
        writePort: KodexDistributionWritePort<T>,
    ): SingleAttemptResult<T> {
        val expectedSize = candidate.artifact.size
        val session = try {
            writePort.openExclusiveStage(expectedSize)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return SingleAttemptResult.Failed(
                KodexDistributionAttemptFailure(
                    transport = transport,
                    kind = KodexDistributionDownloadFailureKind.LocalStorageError,
                    reason = "Could not open exclusive staging file: ${failure.safeClientAgentCause()}",
                ),
            )
        }

        var finished = false
        try {
            val verifier = KodexDistributionBinaryVerifier(
                target = candidate.target,
                expectedSize = expectedSize,
                expectedSha256 = candidate.artifact.sha256,
            )
            val streamOutcome = executeBoundedBinaryTransfer(
                url = url,
                transport = transport,
                timeoutMillis = timeoutMillis,
                acceptGzip = acceptGzip,
                gzipObject = gzipObject,
                expectedSize = expectedSize,
                maxGzipWireBytes = candidate.maxGzipWireBytes,
                verifier = verifier,
                session = session,
            )
            when (streamOutcome) {
                is BinaryTransferOutcome.Failed -> {
                    discardOrStorageError(session, transport)?.let { return SingleAttemptResult.Failed(it) }
                    return SingleAttemptResult.Failed(streamOutcome.failure)
                }
                BinaryTransferOutcome.Completed -> Unit
            }

            return when (val verified = verifier.finish()) {
                is KodexDistributionVerificationResult.Failed -> {
                    discardOrStorageError(session, transport)?.let { return SingleAttemptResult.Failed(it) }
                    SingleAttemptResult.Failed(
                        KodexDistributionAttemptFailure(
                            transport = transport,
                            kind = verified.kind.toDownloadFailureKind(),
                            reason = verified.reason,
                        ),
                    )
                }
                is KodexDistributionVerificationResult.Verified -> {
                    currentCoroutineContext().ensureActive()
                    val staged = try {
                        session.finish()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        val cleanupFailure = runCatching { session.discard() }.exceptionOrNull()
                        if (cleanupFailure is CancellationException) throw cleanupFailure
                        val detail = if (cleanupFailure != null) {
                            "Could not finalize staged binary (${failure.safeClientAgentCause()}); " +
                                "cleanup also failed (${cleanupFailure.safeClientAgentCause()})."
                        } else {
                            "Could not finalize staged binary: ${failure.safeClientAgentCause()}"
                        }
                        return SingleAttemptResult.Failed(
                            KodexDistributionAttemptFailure(
                                transport = transport,
                                kind = KodexDistributionDownloadFailureKind.LocalStorageError,
                                reason = detail,
                            ),
                        )
                    }
                    finished = true
                    SingleAttemptResult.Verified(staged, verified.sha256, verified.size)
                }
            }
        } catch (cancelled: CancellationException) {
            if (!finished) {
                withContext(NonCancellable) {
                    runCatching { session.discard() }
                }
            }
            throw cancelled
        } catch (local: LocalStageWriteException) {
            val cleanupFailure = runCatching { session.discard() }.exceptionOrNull()
            if (cleanupFailure is CancellationException) throw cleanupFailure
            val detail = if (cleanupFailure != null) {
                "Local staging write failed (${local.failure.safeClientAgentCause()}); " +
                    "cleanup also failed (${cleanupFailure.safeClientAgentCause()})."
            } else {
                "Local staging write failed: ${local.failure.safeClientAgentCause()}"
            }
            return SingleAttemptResult.Failed(
                KodexDistributionAttemptFailure(
                    transport = transport,
                    kind = KodexDistributionDownloadFailureKind.LocalStorageError,
                    reason = detail,
                ),
            )
        }
    }

    private suspend fun executeBoundedBinaryTransfer(
        url: String,
        transport: KodexDistributionTransport,
        timeoutMillis: Long,
        acceptGzip: Boolean,
        gzipObject: Boolean,
        expectedSize: Long,
        maxGzipWireBytes: Long,
        verifier: KodexDistributionBinaryVerifier,
        session: KodexDistributionWriteSession<*>,
    ): BinaryTransferOutcome {
        val expectedUrl = Url(url)
        val streamMode = when {
            gzipObject -> KodexDistributionStreamMode.RequireGzip
            acceptGzip -> KodexDistributionStreamMode.AutoDetectGzip
            else -> KodexDistributionStreamMode.RawOnly
        }
        val maxWireBytes = if (gzipObject || acceptGzip) maxGzipWireBytes else expectedSize
        var localWriteFailure: Exception? = null

        return try {
            val completed = withTimeoutOrNull(timeoutMillis) {
                http.prepareGet(url) {
                    expectSuccess = false
                    applyRequestTimeouts(timeoutMillis)
                    header(HttpHeaders.AcceptEncoding, if (acceptGzip && !gzipObject) "gzip" else "identity")
                }.execute { response ->
                    if (!responseMatchesRequestedUrl(response, expectedUrl)) {
                        return@execute BinaryTransferOutcome.Failed(
                            KodexDistributionAttemptFailure(
                                transport = transport,
                                kind = KodexDistributionDownloadFailureKind.RedirectForbidden,
                                reason = "Download endpoint attempted a redirect, which is forbidden.",
                                httpStatus = response.status.value,
                            ),
                        )
                    }
                    val statusCode = response.status.value
                    if (statusCode in 300..399) {
                        return@execute BinaryTransferOutcome.Failed(
                            KodexDistributionAttemptFailure(
                                transport = transport,
                                kind = KodexDistributionDownloadFailureKind.RedirectForbidden,
                                reason = "Download endpoint returned redirect HTTP $statusCode, which is forbidden.",
                                httpStatus = statusCode,
                            ),
                        )
                    }
                    if (response.status != HttpStatusCode.OK) {
                        return@execute BinaryTransferOutcome.Failed(
                            KodexDistributionAttemptFailure(
                                transport = transport,
                                kind = KodexDistributionDownloadFailureKind.HttpError,
                                reason = "Binary download failed with HTTP $statusCode.",
                                httpStatus = statusCode,
                                retryAfterSeconds = parseRetryAfterSeconds(response.headers[HttpHeaders.RetryAfter]),
                            ),
                        )
                    }

                    val encodings = normalizedContentEncodings(response)
                    if (gzipObject) {
                        if (response.headers.getAll(HttpHeaders.ContentEncoding).orEmpty().isNotEmpty()) {
                            return@execute BinaryTransferOutcome.Failed(
                                KodexDistributionAttemptFailure(
                                    transport = transport,
                                    kind = KodexDistributionDownloadFailureKind.InvalidResponse,
                                    reason = "Static binary object must be a bare gzip file without Content-Encoding.",
                                    httpStatus = statusCode,
                                ),
                            )
                        }
                    } else {
                        val validEncoding = encodings.isEmpty() ||
                            encodings == listOf("identity") ||
                            (acceptGzip && encodings == listOf("gzip"))
                        if (!validEncoding) {
                            return@execute BinaryTransferOutcome.Failed(
                                KodexDistributionAttemptFailure(
                                    transport = transport,
                                    kind = KodexDistributionDownloadFailureKind.InvalidResponse,
                                    reason = "Backend returned unsupported Content-Encoding for binary download.",
                                    httpStatus = statusCode,
                                ),
                            )
                        }
                    }

                    val contentLengthHeader = response.headers[HttpHeaders.ContentLength]?.trim()
                    if (contentLengthHeader != null) {
                        val declaredLength = contentLengthHeader.toLongOrNull()
                        if (declaredLength == null || declaredLength < 1L || declaredLength > maxWireBytes) {
                            return@execute BinaryTransferOutcome.Failed(
                                KodexDistributionAttemptFailure(
                                    transport = transport,
                                    kind = KodexDistributionDownloadFailureKind.WireSizeExceeded,
                                    reason = "Declared Content-Length exceeds allowed wire bound ($maxWireBytes bytes).",
                                    httpStatus = statusCode,
                                ),
                            )
                        }
                        if (!gzipObject && !acceptGzip && declaredLength != expectedSize) {
                            return@execute BinaryTransferOutcome.Failed(
                                KodexDistributionAttemptFailure(
                                    transport = transport,
                                    kind = KodexDistributionDownloadFailureKind.SizeMismatch,
                                    reason = "Declared Content-Length ($declaredLength) does not match manifest size ($expectedSize).",
                                    httpStatus = statusCode,
                                ),
                            )
                        }
                    }

                    val channel = response.bodyAsChannel()
                    try {
                        streamKodexDistributionBytes(
                            channel = channel,
                            mode = streamMode,
                            maxWireBytes = maxWireBytes,
                            maxDecodedBytes = expectedSize,
                        ) { chunk, count ->
                            if (!verifier.update(chunk, 0, count)) {
                                throw KodexDistributionStreamException(
                                    KodexDistributionStreamFailureKind.DecodedSizeExceeded,
                                    "Decoded binary exceeds manifest size ($expectedSize bytes).",
                                )
                            }
                            try {
                                session.write(chunk, 0, count)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                localWriteFailure = failure
                                throw LocalStageWriteException(failure)
                            }
                        }
                    } finally {
                        channel.cancel(null)
                    }
                    BinaryTransferOutcome.Completed
                }
            }
            completed ?: BinaryTransferOutcome.Failed(
                KodexDistributionAttemptFailure(
                    transport = transport,
                    kind = KodexDistributionDownloadFailureKind.TimedOut,
                    reason = "Binary download timed out after ${timeoutMillis}ms.",
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (local: LocalStageWriteException) {
            throw local
        } catch (stream: KodexDistributionStreamException) {
            localWriteFailure?.let { throw LocalStageWriteException(it) }
            BinaryTransferOutcome.Failed(
                KodexDistributionAttemptFailure(
                    transport = transport,
                    kind = stream.kind.toDownloadFailureKind(),
                    reason = stream.message ?: "Binary stream validation failed.",
                ),
            )
        } catch (failure: Exception) {
            localWriteFailure?.let { throw LocalStageWriteException(it) }
            BinaryTransferOutcome.Failed(
                KodexDistributionAttemptFailure(
                    transport = transport,
                    kind = KodexDistributionDownloadFailureKind.TransportError,
                    reason = failure.safeClientAgentCause(),
                ),
            )
        }
    }

    private fun HttpRequestBuilder.applyRequestTimeouts(timeoutMillis: Long) {
        if (http.pluginOrNull(HttpTimeout) != null) {
            timeout {
                connectTimeoutMillis = minOf(budgets.connectTimeoutMillis, timeoutMillis)
                requestTimeoutMillis = timeoutMillis
                socketTimeoutMillis = timeoutMillis
            }
        }
    }
}

private sealed interface SingleAttemptResult<out T> {
    data class Verified<T>(val staged: T, val sha256: String, val size: Long) : SingleAttemptResult<T>
    data class Failed(val failure: KodexDistributionAttemptFailure) : SingleAttemptResult<Nothing>
}

private sealed interface BinaryTransferOutcome {
    data object Completed : BinaryTransferOutcome
    data class Failed(val failure: KodexDistributionAttemptFailure) : BinaryTransferOutcome
}

private class LocalStageWriteException(val failure: Throwable) : IllegalStateException(failure.message, failure)

private suspend fun discardOrStorageError(
    session: KodexDistributionWriteSession<*>,
    transport: KodexDistributionTransport,
): KodexDistributionAttemptFailure? = try {
    session.discard()
    null
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    KodexDistributionAttemptFailure(
        transport = transport,
        kind = KodexDistributionDownloadFailureKind.LocalStorageError,
        reason = "Could not discard temporary staging artifact: ${failure.safeClientAgentCause()}",
    )
}

private fun responseMatchesRequestedUrl(response: HttpResponse, expected: Url): Boolean {
    val actual = response.request.url
    return actual.protocol.name.equals(expected.protocol.name, ignoreCase = true) &&
        actual.host.equals(expected.host, ignoreCase = true) &&
        actual.port == expected.port &&
        actual.encodedPath == expected.encodedPath &&
        actual.encodedQuery == expected.encodedQuery &&
        actual.fragment == expected.fragment &&
        '@' !in actual.toString()
}

private fun normalizedContentEncodings(response: HttpResponse): List<String> =
    response.headers.getAll(HttpHeaders.ContentEncoding)
        .orEmpty()
        .flatMap { it.split(',') }
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }

private fun parseRetryAfterSeconds(raw: String?): Long? =
    raw?.trim()?.toLongOrNull()?.takeIf { it >= 0L }

private fun KodexDistributionVerificationFailureKind.toDownloadFailureKind(): KodexDistributionDownloadFailureKind =
    when (this) {
        KodexDistributionVerificationFailureKind.SizeExceeded -> KodexDistributionDownloadFailureKind.DecodedSizeExceeded
        KodexDistributionVerificationFailureKind.SizeMismatch -> KodexDistributionDownloadFailureKind.SizeMismatch
        KodexDistributionVerificationFailureKind.Sha256Mismatch -> KodexDistributionDownloadFailureKind.Sha256Mismatch
        KodexDistributionVerificationFailureKind.InvalidExecutableHeader ->
            KodexDistributionDownloadFailureKind.InvalidExecutableHeader
    }

private fun KodexDistributionStreamFailureKind.toDownloadFailureKind(): KodexDistributionDownloadFailureKind =
    when (this) {
        KodexDistributionStreamFailureKind.WireSizeExceeded -> KodexDistributionDownloadFailureKind.WireSizeExceeded
        KodexDistributionStreamFailureKind.DecodedSizeExceeded ->
            KodexDistributionDownloadFailureKind.DecodedSizeExceeded
        KodexDistributionStreamFailureKind.MissingGzipHeader,
        KodexDistributionStreamFailureKind.CorruptGzipStream,
        KodexDistributionStreamFailureKind.TrailingBytes,
        KodexDistributionStreamFailureKind.TruncatedGzipStream,
        -> KodexDistributionDownloadFailureKind.CorruptStream
    }
