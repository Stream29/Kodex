package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliOperationEnvelope
import io.github.stream29.kodex.backend.http.CliOperationProtocol
import io.github.stream29.kodex.backend.http.CliResultKind
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.ktorclientext.useOwned
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.charsets.MalformedInputException
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readLineStrict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal fun newCliHttpClient(): HttpClient = createPlatformHttpClient {
    // Redirects could cross the scope of the selected credential or replay the command.
    followRedirects = false
    install(HttpTimeout) { connectTimeoutMillis = 10_000 }
}

internal const val DefaultRootHelpReadBudgetMillis: Long = 1_750L

internal class CliRemote(
    private val protocolVersion: String,
    private val env: (String) -> String?,
    private val resolveBackend: suspend () -> CloudBackendConfig = { resolveCloudBackendConfig(env) },
    private val newHttpClient: () -> HttpClient = ::newCliHttpClient,
    private val withInterrupt: suspend (suspend () -> Int) -> Int = { it() },
    private val currentWorkingDirectory: () -> String? = ::cliCurrentWorkingDirectory,
) {
    suspend fun execute(args: List<String>, output: (text: String, error: Boolean) -> Boolean): Int {
        val config = resolveBackend()
        val workingDirectory = currentWorkingDirectory()
        val contextHeaders = CliContextHeaders(env)
        val request = CliInvocation.Command(args, workingDirectory)
        val dispatchCheck = CliReentryDispatchCheck(
            operationKind = CliReentryOperationKind.RemoteCommand,
            backendUrl = config.backendUrl,
            workingDirectory = workingDirectory,
            contextHeaders = contextHeaders,
            authCheck = config.toReentryAuthCheck(),
        )
        val recovery = currentCoroutineContext()[CliLauncherRecovery]
        recovery?.verifyBeforeDispatch(dispatchCheck)
        return try {
            withInterrupt {
                newHttpClient().useOwned { http ->
                    postCli(http, config, request, contextHeaders, protocolVersion, output)
                }
            }
        } catch (upgrade: CliUpgradeRequired) {
            recovery?.recoverAndHandoff(dispatchCheck)
            throw upgrade
        }
    }

    /**
     * Fetches remote root `--help` within [readBudgetMillis] (default 1.75s), moving initial HTTP
     * 426 recovery strictly OUTSIDE the read timeout budget (§3).
     *
     * Returns `null` on missing config, timeout, or non-fatal recovery/update failure so
     * `CliDispatch` falls back cleanly to local offline root help and exits `0`.
     * Propagates [CancellationException] and [CliReentryVerificationException].
     */
    suspend fun executeRootHelp(
        readBudgetMillis: Long = DefaultRootHelpReadBudgetMillis,
        output: (text: String, error: Boolean) -> Boolean,
    ): Int? {
        val recovery = currentCoroutineContext()[CliLauncherRecovery]
        val config = try {
            resolveBackend()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            recovery?.ensureNotExpectingCredentialReentry()
            return null
        }
        val workingDirectory = currentWorkingDirectory()
        val contextHeaders = CliContextHeaders(env)
        val request = CliInvocation.Command(listOf("--help"), workingDirectory)
        val dispatchCheck = CliReentryDispatchCheck(
            operationKind = CliReentryOperationKind.RootHelp,
            backendUrl = config.backendUrl,
            workingDirectory = workingDirectory,
            contextHeaders = contextHeaders,
            authCheck = config.toReentryAuthCheck(),
        )
        recovery?.verifyBeforeDispatch(dispatchCheck)

        var upgradeRequired: CliUpgradeRequired? = null
        val status = try {
            withTimeoutOrNull(readBudgetMillis) {
                withInterrupt {
                    newHttpClient().useOwned { http ->
                        postCli(http, config, request, contextHeaders, protocolVersion, output)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (upgrade: CliUpgradeRequired) {
            upgradeRequired = upgrade
            null
        } catch (_: Exception) {
            return null
        }

        if (upgradeRequired != null) {
            // Handle HTTP 426 update and single re-entry strictly outside the 1.75s read budget.
            try {
                recovery?.recoverAndHandoff(dispatchCheck)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Pre-start handoff/update failure falls back to local offline help (exit 0).
                // ProcessHandoffStatusException already terminated with exit 1 inside recoverAndHandoff.
            }
            return null
        }
        return status
    }
}

internal class CliContextHeaders(env: (String) -> String?) {
    val agentId: String? = env(CliWireProtocol.AgentIdHeader)
    val invocationId: String? = env(CliWireProtocol.InvocationIdHeader)
}

private const val CliEndpointPath = BusinessHttpPrefix + CliWireProtocol.Path

private fun HttpRequestBuilder.cliRequest(
    config: CloudBackendConfig,
    context: CliContextHeaders,
    protocolVersion: String,
    payload: ByteArray,
) {
    expectSuccess = false
    contentType(ContentType.parse(CliWireProtocol.RequestContentType))
    accept(ContentType.Text.EventStream)
    accept(ContentType.Text.Plain)
    accept(ContentType.Application.Json)
    header(HttpHeaders.Authorization, "Bearer ${config.token}")
    header(BusinessProtocolHeader, protocolVersion)
    context.agentId?.let { header(CliWireProtocol.AgentIdHeader, it) }
    context.invocationId?.let { header(CliWireProtocol.InvocationIdHeader, it) }
    setBody(payload)
}

private class CliUpgradeRequired(summary: String, protocolVersion: String, credential: String) :
    CliCredentialFailure(
        "$summary Backend does not accept CLI protocol $protocolVersion. Update Kodex for this backend.",
        null,
        credential,
    )

internal suspend fun postCli(
    http: HttpClient,
    config: CloudBackendConfig,
    request: CliInvocation.Command,
    context: CliContextHeaders,
    protocolVersion: String,
    output: (text: String, error: Boolean) -> Boolean,
    clock: TimeSource = TimeSource.Monotonic,
): Int {
    var cursor: CliResumeCursor? = null
    var retryUntil: TimeMark? = null
    var backoff = InitialResumeDelay
    val interruptActive = currentCoroutineContext()[CliInterruptActive]
    fun publish(text: String, error: Boolean): Boolean {
        if (text.isEmpty()) return true
        val written = withCliCredentialDiagnostics("Could not write CLI output.", config.token) {
            output(text, error)
        }
        if (!written && interruptActive?.interrupted == true) throw CliStartupInterrupted()
        return written
    }
    while (true) {
        val resume = cursor?.let { CliInvocation.Resume(it) }
        val payload = CliWireProtocol.encodeRequest(resume ?: request)
        var responseSummary: String? = null
        var readingStream = false
        var attached: TimeMark? = null
        val result = try {
            receiveUntilAttached(retryUntil) { onAttached ->
                http.preparePost(config.backendUrl + CliEndpointPath) {
                    cliRequest(config, context, protocolVersion, payload)
                }.execute { response ->
                    val status = response.status.value
                    val requestId = response.headers["X-Request-Id"]?.let { " (requestId=$it)" }.orEmpty()
                    val summary = "POST $CliEndpointPath returned HTTP $status$requestId."
                        .redactCliDiagnostic(listOf(config.token))
                    responseSummary = summary
                    if (response.status == HttpStatusCode.UpgradeRequired) {
                        val upgrade = CliUpgradeRequired(summary, protocolVersion, config.token)
                        // Only an initial rejection proves the original operation did not start.
                        if (resume == null) throw upgrade
                        throw CliOutcomeUnknown(upgrade, config.token, summary)
                    }
                    // Only an unmarked 503 (drain or pre-stream PG failure) or a gateway 502/504
                    // without a business receipt enters Resume's transient retry window.
                    val resultKindHeaders = response.headers.getAll(CliOperationProtocol.ResultKindHeader).orEmpty()
                    val markedOperation = resultKindHeaders.any { it == CliResultKind.Operation.wireName }
                    val invalidResultKind = resultKindHeaders.size > 1 ||
                        (resultKindHeaders.size == 1 && CliResultKind.fromWireNameOrNull(resultKindHeaders.single()) == null)
                    val gatewayFailure = (status == 502 || status == 504) &&
                        response.headers.getAll(CliWireProtocol.ExitCodeHeader).isNullOrEmpty() &&
                        !markedOperation && !invalidResultKind
                    if (resume != null && ((status == 503 && !markedOperation && !invalidResultKind) || gatewayFailure)) {
                        throw IOException("Backend unavailable during CLI resume.")
                    }
                    if (status !in 200..299 || response.singleContentTypeOrNull()?.withoutParameters() != ContentType.Text.EventStream) {
                        return@execute response.readCliResult(summary, config.token)
                    }
                    readingStream = true
                    response.readCliStream(resume?.cursor, summary, config.token, ::publish) { checkpoint ->
                        cursor = checkpoint
                        if (attached == null) {
                            onAttached()
                            attached = clock.markNow()
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (diagnosed: CliCredentialFailure) {
            throw diagnosed
        } catch (failure: Exception) {
            val summary = responseSummary
            if (resume == null && summary != null && !readingStream) {
                throw CliCredentialFailure("$summary Could not complete the CLI response.", failure, config.token)
            }
            if (cursor == null || !failure.isCliDisconnect()) {
                throw CliOutcomeUnknown(failure, config.token, summary)
            }
            // Repeated acknowledgements followed by immediate EOF must not extend an outage.
            val progressed = cursor != resume?.cursor || attached?.elapsedNow()?.let { it >= ResumeWindow } == true
            val deadline = if (retryUntil == null || progressed) {
                backoff = InitialResumeDelay
                clock.markNow() + ResumeWindow
            } else retryUntil
            if (-deadline.elapsedNow() <= backoff) {
                throw CliOutcomeUnknown(failure, config.token, summary)
            }
            retryUntil = deadline
            delay(backoff)
            backoff = minOf(backoff * 2, 2.seconds)
            continue
        }
        if (result == null) return 1
        publish(result.stdout, false)
        publish(result.stderr, true)
        return result.exitCode
    }
}

private val InitialResumeDelay = 100.milliseconds
private val ResumeWindow = 12.seconds

private fun Exception.isCliDisconnect(): Boolean = this is IOException && this !is MalformedInputException

// Bound connection establishment and the first checkpoint, not the resumed business wait.
private suspend fun receiveUntilAttached(
    deadline: TimeMark?,
    receive: suspend (onAttached: () -> Unit) -> CliStreamFrame.TerminalResult?,
): CliStreamFrame.TerminalResult? {
    if (deadline == null) return receive {}
    return coroutineScope {
        val timeout = launch {
            delay(-deadline.elapsedNow())
            throw IOException("CLI resume did not attach before its deadline.")
        }
        try {
            if (deadline.hasPassedNow()) throw IOException("CLI resume deadline expired.")
            receive { timeout.cancel() }
        } finally {
            timeout.cancel()
        }
    }
}

private fun HttpResponse.singleContentTypeOrNull(): ContentType? {
    val raw = headers.getAll(HttpHeaders.ContentType)?.singleOrNull() ?: return null
    return try {
        ContentType.parse(raw)
    } catch (_: Exception) {
        null
    }
}

private suspend fun HttpResponse.readCliResult(summary: String, token: String): CliStreamFrame.TerminalResult {
    val resultKindHeaders = headers.getAll(CliOperationProtocol.ResultKindHeader).orEmpty()
    val resultKind = resultKindHeaders.singleOrNull()?.let(CliResultKind::fromWireNameOrNull)
    if (resultKind == null) {
        val problem = when {
            status.value in 300..399 -> "Backend redirected the request; redirect not followed."
            resultKindHeaders.isEmpty() -> "Missing ${CliOperationProtocol.ResultKindHeader}."
            resultKindHeaders.size > 1 -> "Duplicate ${CliOperationProtocol.ResultKindHeader}."
            else -> "Invalid ${CliOperationProtocol.ResultKindHeader}."
        }
        val failureSummary = "$summary $problem"
        throw try {
            val detail = failureSummary.withCliResponseDetail(readCliDiagnosticBody(), token)
            CliCredentialFailure(detail, null, token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            CliCredentialFailure("$failureSummary Could not read response body.", failure, token)
        }
    }
    return when (resultKind) {
        CliResultKind.Operation -> readCliOperationResult(summary, token)
        CliResultKind.Raw -> readCliRawResult(summary, token)
    }
}

private suspend fun HttpResponse.readCliOperationResult(summary: String, token: String): CliStreamFrame.TerminalResult {
    val statusCode = status.value
    val exitHeaders = headers.getAll(CliWireProtocol.ExitCodeHeader).orEmpty()
    val exitHeader = exitHeaders.singleOrNull()
    val code = when (exitHeader) {
        "0" -> 0
        "1" -> 1
        else -> null
    }
    val headerProblem = when {
        statusCode in 300..399 -> "Backend redirected the request; redirect not followed."
        statusCode !in 200..299 && statusCode !in 400..599 -> "CLI operation HTTP status must be 2xx, 4xx, or 5xx."
        exitHeaders.isEmpty() -> "Missing ${CliWireProtocol.ExitCodeHeader}."
        exitHeaders.size > 1 -> "Duplicate ${CliWireProtocol.ExitCodeHeader}."
        code == null -> "Invalid ${CliWireProtocol.ExitCodeHeader} for CLI operation receipt."
        statusCode !in 200..299 && code == 0 -> "An HTTP failure cannot carry a successful command exit."
        singleContentTypeOrNull()?.withoutParameters() != ContentType.Application.Json ->
            "CLI operation response requires Content-Type application/json."
        else -> null
    }
    if (headerProblem != null) {
        throw CliCredentialFailure("$summary $headerProblem The command was not replayed.", null, token)
    }
    val exitCode = checkNotNull(code)
    val maxBytes = if (exitCode == 1 || statusCode !in 200..299) CliOperationProtocol.MaxFailureBodyBytes else null
    val body = try {
        val bytes = readCliOperationBody(maxBytes)
        val decoded = bytes.decodeToString(throwOnInvalidSequence = true)
        CliOperationEnvelope.validateHttpReceipt(statusCode, exitCode, decoded)
        decoded
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Never let a short-response body read/validation failure enter Resume's IOException retry loop.
        throw CliCredentialFailure("$summary Invalid CLI operation response. The command was not replayed.", failure, token)
    }
    return CliStreamFrame.TerminalResult(body, "", exitCode, CliResultKind.Operation)
}

private suspend fun HttpResponse.readCliOperationBody(maxBytes: Int?): ByteArray {
    val channel = bodyAsChannel()
    val buffer = Buffer()
    val chunk = ByteArray(8192)
    var total = 0L
    try {
        while (true) {
            val count = channel.readAvailable(chunk, 0, chunk.size)
            if (count < 0) break
            if (count == 0) continue
            total += count
            if (maxBytes != null && total > maxBytes.toLong()) {
                throw IllegalStateException("CLI operation failure body exceeds $maxBytes bytes.")
            }
            buffer.write(chunk, 0, count)
        }
        channel.closedCause?.let { throw it }
        return buffer.readByteArray()
    } finally {
        if (maxBytes != null && total > maxBytes.toLong()) {
            channel.cancel(CancellationException("CLI operation failure response exceeded limit."))
        }
    }
}

private suspend fun HttpResponse.readCliRawResult(summary: String, token: String): CliStreamFrame.TerminalResult {
    val exitHeaders = headers.getAll(CliWireProtocol.ExitCodeHeader).orEmpty()
    val exitHeader = exitHeaders.singleOrNull()
    val code = exitHeader?.toIntOrNull()
    val httpFailure = status.value !in 200..299
    val problem = when {
        status.value in 300..399 -> "Backend redirected the request; redirect not followed."
        exitHeaders.isEmpty() -> "Missing ${CliWireProtocol.ExitCodeHeader}."
        exitHeaders.size > 1 -> "Duplicate ${CliWireProtocol.ExitCodeHeader}."
        code == null -> "Invalid ${CliWireProtocol.ExitCodeHeader}."
        httpFailure && code == 0 -> "An HTTP failure cannot carry a successful command exit."
        else -> null
    }
    if (httpFailure || problem != null) {
        val failureSummary = if (problem == null) summary else "$summary $problem"
        val failure = try {
            val detail = failureSummary.withCliResponseDetail(readCliDiagnosticBody(), token)
            CliCredentialFailure(detail, null, token)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            CliCredentialFailure("$failureSummary Could not read response body.", failure, token)
        }
        if (problem != null) throw failure
        // The backend can report a nonzero CLI exit with an HTTP error status.
        val diagnostic = failure.cliDiagnostic()
        return CliStreamFrame.TerminalResult("", if (diagnostic.endsWith('\n')) diagnostic else "$diagnostic\n", checkNotNull(code), CliResultKind.Raw)
    }
    val body = try {
        bodyAsText()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        // Never let a short-response body read error enter Resume's IOException retry loop.
        throw CliCredentialFailure("$summary Could not read response body.", failure, token)
    }
    checkNotNull(code)
    return if (code == 0) CliStreamFrame.TerminalResult(body, "", 0, CliResultKind.Raw)
    else CliStreamFrame.TerminalResult("", body, code, CliResultKind.Raw)
}

internal class CliOutcomeUnknown(cause: Exception, credential: String? = null, responseSummary: String? = null) :
    CliCredentialFailure(
        "CLI response interrupted; the command outcome is unknown. The command was not replayed." +
            responseSummary?.let { " $it" }.orEmpty(),
        cause,
        credential,
    )

// JSON encodes text line breaks. Still accept SSE comments, CRLF, and multi-line data fields.
// A partial final event must not be accepted as a receipt.
private suspend fun HttpResponse.readCliStream(
    resume: CliResumeCursor?,
    summary: String,
    token: String,
    output: (text: String, error: Boolean) -> Boolean,
    checkpoint: (CliResumeCursor) -> Unit,
): CliStreamFrame.TerminalResult? {
    val channel = bodyAsChannel()
    var cursor = resume
    var sawNonOperationFrame = false
    fun invalidFrame(reason: String): Nothing {
        val tail = if (cursor != null) {
            "The command outcome is unknown; the command was not replayed."
        } else {
            "The command was not replayed."
        }
        throw CliCredentialFailure("$summary $reason $tail", null, token)
    }
    while (true) {
        when (val frame = channel.readCliFrame()) {
            is CliStreamFrame.TerminalResult -> {
                val expectedKind = when (cursor) {
                    is CliResumeCursor.OAuthAttempt -> CliResultKind.Operation
                    is CliResumeCursor.TerminalFollow -> CliResultKind.Raw
                    null -> null
                }
                if (expectedKind != null && frame.resultKind != expectedKind) {
                    invalidFrame("CLI stream terminal_result kind '${frame.resultKind.wireName}' does not match expected '${expectedKind.wireName}'.")
                }
                if (frame.resultKind == CliResultKind.Operation) {
                    if (sawNonOperationFrame) {
                        invalidFrame("Unexpected operation terminal_result after non-operation stream output.")
                    }
                    try {
                        CliOperationEnvelope.validateOperationTerminalResult(frame.exitCode, frame.stdout, frame.stderr)
                    } catch (failure: SerializationException) {
                        invalidFrame(failure.message ?: "Invalid CLI operation terminal frame.")
                    }
                }
                return frame
            }
            is CliStreamFrame.Exit -> {
                if (cursor is CliResumeCursor.OAuthAttempt) {
                    invalidFrame("CLI OAuth operation stream does not allow bare exit frames.")
                }
                return CliStreamFrame.TerminalResult("", "", frame.code, CliResultKind.Raw)
            }
            is CliStreamFrame.Cursor -> {
                if (cursor != null && cursor != frame.cursor) invalidFrame("Unexpected CLI resume cursor.")
                if (frame.cursor is CliResumeCursor.OAuthAttempt && sawNonOperationFrame) {
                    invalidFrame("Unexpected OAuth cursor after non-operation stream output.")
                }
                if (cursor == null && frame.stderr.isNotEmpty() && !output(frame.stderr, true)) return null
                cursor = frame.cursor
                checkpoint(frame.cursor)
            }
            is CliStreamFrame.TerminalOutput -> {
                val follow = cursor as? CliResumeCursor.TerminalFollow ?: invalidFrame("Missing terminal cursor.")
                if (frame.nextOffset < follow.offset) invalidFrame("Terminal offset moved backwards.")
                sawNonOperationFrame = true
                if (!output(frame.text, false)) return null
                cursor = follow.copy(offset = frame.nextOffset)
                checkpoint(cursor)
            }
            is CliStreamFrame.Stdout -> {
                if (cursor is CliResumeCursor.OAuthAttempt) {
                    invalidFrame("CLI OAuth operation stream does not allow stdout frames.")
                }
                sawNonOperationFrame = true
                if (!output(frame.text, false)) return null
            }
            is CliStreamFrame.Stderr -> if (!output(frame.text, true)) return null
        }
    }
}

private suspend fun ByteReadChannel.readCliFrame(): CliStreamFrame {
    var event = ""
    val data = StringBuilder()
    var hasData = false
    var frameBytes = 0L
    val maxFrameBytes = CliWireProtocol.MaxSseFrameBytes.toLong()
    while (true) {
        val remaining = maxFrameBytes - frameBytes
        require(remaining > 0L) { "CLI stream frame too large" }
        val line = try {
            readLineStrict(remaining)
        } catch (failure: IllegalStateException) {
            if (failure is CancellationException || closedCause == null) throw failure
            throw IOException("CLI stream connection closed.", failure)
        } ?: throw IOException("CLI stream ended without a terminal receipt")
        // Count the full encoded SSE frame in UTF-8 bytes, including field prefixes and newlines.
        val lineBytes = line.encodeToByteArray().size.toLong() + 1L
        require(frameBytes + lineBytes <= maxFrameBytes) { "CLI stream frame too large" }
        if (line.isEmpty()) {
            if (hasData) return CliWireProtocol.decodeSseEvent(event, data.toString())
            event = ""
            frameBytes = 0L
        } else {
            frameBytes += lineBytes
            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (field) {
                "event" -> event = value
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
            }
        }
    }
}
