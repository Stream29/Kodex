package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.cli.contract.CliBackendOptions
import io.github.stream29.kodex.cli.contract.DynamicMcpCommand
import io.github.stream29.kodex.cli.contract.StdinSpec
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.timeout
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
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readLineStrict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal fun newCliHttpClient(): HttpClient = createPlatformHttpClient {
    // Redirects could cross the scope of the selected credential or replay the command.
    followRedirects = false
    install(HttpTimeout) { connectTimeoutMillis = 10_000 }
}

private suspend fun <T> withCliHttpClient(client: HttpClient, block: suspend (HttpClient) -> T): T {
    try {
        return block(client)
    } finally {
        withContext(NonCancellable) {
            client.close()
            client.coroutineContext[Job]?.join()
        }
    }
}

internal class CliRemote(
    private val protocolVersion: String,
    private val env: (String) -> String?,
    private val resolveBackend: suspend (CliBackendTarget?) -> CloudBackendConfig = { resolveCloudBackendConfig(it, env) },
    private val newHttpClient: () -> HttpClient = ::newCliHttpClient,
    private val isTerminal: (hasStdin: Boolean) -> Boolean = ::cliInvocationIsTerminal,
    private val withInterrupt: suspend (suspend () -> Int) -> Int = { it() },
) {
    suspend fun execute(
        args: List<String>,
        backend: CliBackendOptions?,
        stdinSpec: StdinSpec?,
        readStdin: suspend (StdinSpec) -> String,
        output: (text: String, error: Boolean) -> Unit,
    ): Int {
        val config = resolveBackend(backend.asHttpTarget())
        val tty = isTerminal(stdinSpec != null)
        val request = CliInvocation.Command(
            args = args,
            tty = tty,
            stdin = stdinSpec?.let { readStdin(it) },
        )
        return try {
            withInterrupt {
                withCliHttpClient(newHttpClient()) { http ->
                    postCli(http, config, request, CliContextHeaders(env), protocolVersion, output)
                }
            }
        } catch (upgrade: CliUpgradeRequired) {
            currentCoroutineContext()[CliLauncherRecovery]?.retry(config.backendUrl, request.stdin, tty) ?: throw upgrade
        }
    }

    suspend fun discover(backend: CliBackendOptions?): List<DynamicMcpCommand>? =
        probe(backend) { _, response ->
            if (response.status != HttpStatusCode.OK || response.headers[CliWireProtocol.ExitCodeHeader] != "0") {
                return@probe null
            }
            val limit = CliWireProtocol.MaxRequestBytes
            val bytes = response.bodyAsChannel().readBuffer(limit + 1L).readByteArray()
            if (bytes.size > limit) return@probe null
            CliWireProtocol.decodeDynamicCommands(bytes.decodeToString(throwOnInvalidSequence = true)).map {
                DynamicMcpCommand(it.name, it.summary)
            }
        }

    suspend fun retryIfOutdated(backend: CliBackendOptions?): Int? {
        val outdated = probe(backend) { config, response ->
            config.backendUrl.takeIf { response.status == HttpStatusCode.UpgradeRequired }
        } ?: return null
        return currentCoroutineContext()[CliLauncherRecovery]?.retry(outdated)
    }

    private suspend fun <T> probe(
        backend: CliBackendOptions?,
        result: suspend (CloudBackendConfig, HttpResponse) -> T?,
    ): T? = try {
        withTimeoutOrNull(DiscoveryTimeoutMillis) {
            val config = resolveBackend(backend.asHttpTarget())
            withCliHttpClient(newHttpClient()) { http ->
                http.preparePost(config.backendUrl + CliEndpointPath) {
                    cliRequest(config, CliContextHeaders(env), protocolVersion, DiscoverDynamicCommandsPayload)
                    timeout {
                        connectTimeoutMillis = DiscoveryTimeoutMillis
                        requestTimeoutMillis = DiscoveryTimeoutMillis
                        socketTimeoutMillis = DiscoveryTimeoutMillis
                    }
                }.execute { result(config, it) }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Discovery is optional. Unavailable config/transport must not hide offline help/usage.
        null
    }
}

internal class CliContextHeaders(env: (String) -> String?) {
    val agentId: String? = env(CliWireProtocol.AgentIdHeader)
    val invocationId: String? = env(CliWireProtocol.InvocationIdHeader)
}

private const val CliEndpointPath = BusinessHttpPrefix + CliWireProtocol.Path
private const val DiscoveryTimeoutMillis = 1_750L
private val DiscoverDynamicCommandsPayload = CliWireProtocol.encodeRequest(CliInvocation.DiscoverDynamicCommands)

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
    output: (text: String, error: Boolean) -> Unit,
    clock: TimeSource = TimeSource.Monotonic,
): Int {
    var cursor: CliResumeCursor? = null
    var retryUntil: TimeMark? = null
    var backoff = InitialResumeDelay
    fun publish(text: String, error: Boolean) {
        if (text.isNotEmpty()) withCliCredentialDiagnostics("Could not write CLI output.", config.token) {
            output(text, error)
        }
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
                    // Drain and an active PG attachment both return 503 with a CLI exit header.
                    // Other gateway failures are transient only without a business receipt.
                    val gatewayFailure = (status == 502 || status == 504) && response.headers[CliWireProtocol.ExitCodeHeader] == null
                    if (resume != null && (status == 503 || gatewayFailure)) {
                        throw IOException("Backend unavailable during CLI resume.")
                    }
                    if (status !in 200..299 || response.contentType()?.withoutParameters() != ContentType.Text.EventStream) {
                        return@execute response.readCliResult(summary, config.token)
                    }
                    readingStream = true
                    response.readCliStream(resume?.cursor, ::publish) { checkpoint ->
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
            if (cursor == null || !failure.isCliDisconnect(beforeHeaders = summary == null)) {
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
        publish(result.stdout, false)
        publish(result.stderr, true)
        return result.exitCode
    }
}

private val InitialResumeDelay = 100.milliseconds
private val ResumeWindow = 12.seconds

// Ktor WinHTTP reports connection failures as IllegalStateException, unlike Curl and Darwin.
@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
private fun Exception.isCliDisconnect(beforeHeaders: Boolean): Boolean = when (this) {
    is MalformedInputException -> false
    is IOException -> true
    is IllegalStateException -> beforeHeaders && Platform.osFamily == OsFamily.WINDOWS
    else -> false
}

// Bound connection establishment and the first checkpoint, not the resumed business wait.
private suspend fun receiveUntilAttached(
    deadline: TimeMark?,
    receive: suspend (onAttached: () -> Unit) -> CliStreamFrame.TerminalResult,
): CliStreamFrame.TerminalResult {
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

private suspend fun HttpResponse.readCliResult(summary: String, token: String): CliStreamFrame.TerminalResult {
    val exitHeader = headers[CliWireProtocol.ExitCodeHeader]
    val code = exitHeader?.toIntOrNull()
    val httpFailure = status.value !in 200..299
    val problem = when {
        status.value in 300..399 -> "Backend redirected the request; redirect not followed."
        exitHeader == null -> "Missing ${CliWireProtocol.ExitCodeHeader}."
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
        return CliStreamFrame.TerminalResult("", if (diagnostic.endsWith('\n')) diagnostic else "$diagnostic\n", checkNotNull(code))
    }
    val body = bodyAsText()
    checkNotNull(code)
    return if (code == 0) CliStreamFrame.TerminalResult(body, "", 0)
    else CliStreamFrame.TerminalResult("", body, code)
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
    output: (text: String, error: Boolean) -> Unit,
    checkpoint: (CliResumeCursor) -> Unit,
): CliStreamFrame.TerminalResult {
    val channel = bodyAsChannel()
    var cursor = resume
    while (true) {
        when (val frame = channel.readCliFrame()) {
            is CliStreamFrame.TerminalResult -> return frame
            is CliStreamFrame.Exit -> return CliStreamFrame.TerminalResult("", "", frame.code)
            is CliStreamFrame.Cursor -> {
                require(cursor == null || cursor == frame.cursor) { "Unexpected CLI resume cursor." }
                if (cursor == null && frame.stderr.isNotEmpty()) output(frame.stderr, true)
                cursor = frame.cursor
                checkpoint(frame.cursor)
            }
            is CliStreamFrame.TerminalOutput -> {
                val follow = requireNotNull(cursor as? CliResumeCursor.TerminalFollow) { "Missing terminal cursor." }
                require(frame.nextOffset >= follow.offset) { "Terminal offset moved backwards." }
                output(frame.text, false)
                cursor = follow.copy(offset = frame.nextOffset)
                checkpoint(cursor)
            }
            is CliStreamFrame.Stdout -> output(frame.text, false)
            is CliStreamFrame.Stderr -> output(frame.text, true)
        }
    }
}

private suspend fun ByteReadChannel.readCliFrame(): CliStreamFrame {
    var event = ""
    val data = StringBuilder()
    var hasData = false
    while (true) {
        val line = try {
            readLineStrict(CliWireProtocol.MaxRequestBytes.toLong())
        } catch (failure: IllegalStateException) {
            if (failure is CancellationException || closedCause == null) throw failure
            throw IOException("CLI stream connection closed.", failure)
        } ?: throw IOException("CLI stream ended without a terminal receipt")
        if (line.isEmpty()) {
            if (hasData) return CliWireProtocol.decodeSseEvent(event, data.toString())
            event = ""
        } else {
            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (field) {
                "event" -> event = value
                "data" -> {
                    require(data.length.toLong() + value.length + 1 <= CliWireProtocol.MaxRequestBytes) {
                        "CLI stream frame too large"
                    }
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
            }
        }
    }
}
