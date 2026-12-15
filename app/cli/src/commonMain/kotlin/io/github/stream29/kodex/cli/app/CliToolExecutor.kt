package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.cli.contract.CliBackendOptions
import io.github.stream29.kodex.cli.contract.CliCommandId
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
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.readLineStrict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlin.time.Duration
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
    var segmentRequest: CliInvocation = request
    var receiptDeadline: TimeMark? = null
    var retries = 0
    // The shared parser emits canonical paths and --key=value, so values cannot impersonate --wait.
    val waitCommand = when (request.args.take(2)) {
        CliCommandId.EventAwait.path, CliCommandId.AskWait.path -> true
        CliCommandId.AskCreate.path -> "--wait" in request.args
        else -> false
    }
    while (true) {
        val eventResume = (segmentRequest as? CliInvocation.Resume)?.cursor is CliResumeCursor.EventAwait
        val buffered = if (waitCommand || eventResume) StringBuilder() else null
        val payload = CliWireProtocol.encodeRequest(segmentRequest)
        var responseSummary: String? = null
        var readingStream = false
        val segment = try {
            suspend fun receive(): CliStreamFrame = http.preparePost(config.backendUrl + CliEndpointPath) {
                cliRequest(config, context, protocolVersion, payload)
            }.execute { response ->
                val status = response.status.value
                val requestId = response.headers["X-Request-Id"]?.let { " (requestId=$it)" }.orEmpty()
                val summary = "POST $CliEndpointPath returned HTTP $status$requestId."
                    .redactCliDiagnostic(listOf(config.token))
                responseSummary = summary
                if (response.status == HttpStatusCode.UpgradeRequired) {
                    val upgrade = CliUpgradeRequired(summary, protocolVersion, config.token)
                    // Only the initial version rejection proves the original operation did not start.
                    if (segmentRequest is CliInvocation.Command) throw upgrade
                    throw CliOutcomeUnknown(upgrade, config.token, summary)
                }
                if (status in 200..299 && response.contentType()?.withoutParameters() == ContentType.Text.EventStream) {
                    readingStream = true
                    val receipt = readCliStream(response) { text, error ->
                        if (!error && buffered != null) buffered.append(text) else output(text, error)
                    }
                    readingStream = false
                    return@execute receipt
                }

                val exitHeader = response.headers[CliWireProtocol.ExitCodeHeader]
                val code = exitHeader?.toIntOrNull()
                val httpFailure = status !in 200..299
                val problem = when {
                    status in 300..399 -> "Backend redirected the request; redirect not followed."
                    exitHeader == null -> "Missing ${CliWireProtocol.ExitCodeHeader}."
                    code == null -> "Invalid ${CliWireProtocol.ExitCodeHeader}."
                    httpFailure && code == 0 -> "An HTTP failure cannot carry a successful command exit."
                    else -> null
                }
                if (httpFailure || problem != null) {
                    val failureSummary = if (problem == null) summary else "$summary $problem"
                    val failure = try {
                        val detail = failureSummary.withCliResponseDetail(response.readCliDiagnosticBody(), config.token)
                        CliCredentialFailure(detail, null, config.token)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        CliCredentialFailure("$failureSummary Could not read response body.", failure, config.token)
                    }
                    if (problem != null) throw failure
                    // The backend can report a nonzero CLI exit with an HTTP error status.
                    val diagnostic = failure.cliDiagnostic()
                    output(if (diagnostic.endsWith('\n')) diagnostic else "$diagnostic\n", true)
                    return@execute CliStreamFrame.Exit(checkNotNull(code))
                }

                val body = response.bodyAsText()
                if (body.isNotEmpty()) {
                    if (buffered != null && code == 0) buffered.append(body) else output(body, code != 0)
                }
                CliStreamFrame.Exit(checkNotNull(code))
            }
            val deadline = receiptDeadline
            if (deadline == null) receive() else {
                withTimeoutOrNull(-deadline.elapsedNow()) { receive() } ?: run {
                    val failure = IllegalStateException("CLI resume did not return a receipt before its deadline.")
                    val summary = responseSummary
                    // A resume deadline belongs to the already-started stream, even before the next segment's headers.
                    if (eventResume || readingStream || summary == null) throw CliOutcomeUnknown(failure, config.token, summary)
                    throw CliCredentialFailure(summary, failure, config.token)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (diagnosed: CliCredentialFailure) {
            throw diagnosed
        } catch (failure: Exception) {
            val summary = responseSummary
            if (summary == null || readingStream) {
                // Only a server-issued wait cursor is safe to resend. Never replay argv or malformed frames.
                if (eventResume && retries < 3 && (summary == null || failure is IOException)) {
                    val backoff = (100L shl retries).milliseconds
                    val deadline = receiptDeadline
                    if (deadline == null || -deadline.elapsedNow() > backoff) {
                        delay(backoff)
                        retries++
                        continue
                    }
                }
                throw CliOutcomeUnknown(failure, config.token, summary)
            }
            throw CliCredentialFailure("$summary Could not complete the CLI response.", failure, config.token)
        }
        when (segment) {
            is CliStreamFrame.Exit -> {
                if (segment.code == 0 && buffered != null && buffered.isNotEmpty()) output(buffered.toString(), false)
                return segment.code
            }
            is CliStreamFrame.Reconnect -> {
                segmentRequest = CliInvocation.Resume(segment.cursor)
                retries = 0
                // Honor the existing wait budget without resetting it on subsequent segments.
                segment.remainingMs?.let { remaining ->
                    val nextDeadline = clock.markNow() + remaining.milliseconds
                    val nextReceiptDeadline = nextDeadline + ResumeReceiptGrace
                    val previous = receiptDeadline
                    if (previous == null || nextReceiptDeadline.elapsedNow() > previous.elapsedNow()) {
                        receiptDeadline = nextReceiptDeadline
                    }
                }
            }
            else -> error("Non-terminal CLI stream frame")
        }
    }
}

private val ResumeReceiptGrace: Duration = 5.seconds

internal class CliOutcomeUnknown(cause: Exception, credential: String? = null, responseSummary: String? = null) :
    CliCredentialFailure(
        "CLI response interrupted; the command outcome is unknown. The command was not replayed." +
            responseSummary?.let { " $it" }.orEmpty(),
        cause,
        credential,
    )

// JSON encodes text line breaks. Still accept SSE comments, CRLF, and multi-line data fields.
// A partial final event must not be accepted as a receipt.
private suspend fun readCliStream(
    response: HttpResponse,
    output: (text: String, error: Boolean) -> Unit,
): CliStreamFrame {
    val channel = response.bodyAsChannel()
    while (true) {
        when (val frame = channel.readCliFrame()) {
            is CliStreamFrame.Exit, is CliStreamFrame.Reconnect -> return frame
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
        val line = readLineStrict(CliWireProtocol.MaxRequestBytes.toLong())
            ?: throw IOException("CLI stream ended without an exit or reconnect frame")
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
