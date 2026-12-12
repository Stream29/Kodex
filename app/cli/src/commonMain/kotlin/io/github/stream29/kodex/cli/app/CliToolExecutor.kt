package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.CliRequest
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readLineStrict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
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

internal suspend fun withCliHttpClient(block: suspend (HttpClient) -> Int): Int {
    val client = newCliHttpClient()
    try {
        return block(client)
    } finally {
        withContext(NonCancellable) {
            client.close()
            client.coroutineContext[Job]?.join()
        }
    }
}

internal suspend fun forwardCli(
    arguments: List<String>,
    env: (String) -> String?,
    tty: Boolean,
    readStdin: () -> String?,
    output: (text: String, error: Boolean) -> Unit,
    resolveBackend: suspend (CliBackendTarget?) -> CloudBackendConfig = { resolveCloudBackendConfig(it, env) },
    files: CliFileBridge = CliFileBridge(
        outputDirectory = {
            val home = env("KODEX_HOME")?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it }
            Path(home?.let(::Path) ?: KodexHome, "media", "generated", "global")
        },
        mcpMediaRoot = {
            val home = env("KODEX_HOME")?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it }
            Path(home?.let(::Path) ?: KodexHome, "media", "mcp")
        },
    ),
    withHttp: suspend (suspend (HttpClient) -> Int) -> Int = ::withCliHttpClient,
): Int {
    val invocation = splitCliInvocation(arguments)
    val config = resolveBackend(invocation.backend)
    val request = CliRequest(
        args = invocation.args,
        tty = tty,
        stdin = if (tty) null else readStdin(),
        inputFiles = files.readInputs(invocation.imagePaths),
    )
    return withHttp { http ->
        postCli(
            http = http,
            config = config,
            request = request,
            context = CliContextHeaders(env),
            output = output,
            writeFile = files::writeOutput,
            materializeMcpResult = files::materializeMcpResult,
        )
    }
}

internal class CliContextHeaders(env: (String) -> String?) {
    val agentId: String? = env(CliWireProtocol.AgentIdHeader)
    val invocationId: String? = env(CliWireProtocol.InvocationIdHeader)
}

private const val CliEndpointPath = BusinessHttpPrefix + CliWireProtocol.Path

internal suspend fun postCli(
    http: HttpClient,
    config: CloudBackendConfig,
    request: CliRequest,
    context: CliContextHeaders,
    output: (text: String, error: Boolean) -> Unit,
    writeFile: suspend (CliStreamFrame.FileOutput) -> Path,
    clock: TimeSource = TimeSource.Monotonic,
    materializeMcpResult: suspend (serverName: String, body: String) -> String = { _, body -> body },
): Int {
    var segmentRequest = request
    var receiptDeadline: TimeMark? = null
    while (true) {
        val payload = CliWireProtocol.encodeRequest(segmentRequest)
        var responseSummary: String? = null
        var streaming = false
        val segment = try {
            suspend fun receive(): CliStreamFrame = http.preparePost(config.backendUrl + CliEndpointPath) {
                expectSuccess = false
                contentType(ContentType.parse(CliWireProtocol.RequestContentType))
                accept(ContentType.Text.EventStream)
                accept(ContentType.Text.Plain)
                accept(ContentType.Application.Json)
                header(HttpHeaders.Authorization, "Bearer ${config.token}")
                context.agentId?.let { header(CliWireProtocol.AgentIdHeader, it) }
                context.invocationId?.let { header(CliWireProtocol.InvocationIdHeader, it) }
                setBody(payload)
            }.execute { response ->
                val status = response.status.value
                val requestId = response.headers["X-Request-Id"]?.let { " (requestId=$it)" }.orEmpty()
                val summary = "POST $CliEndpointPath returned HTTP $status$requestId."
                    .redactCliDiagnostic(listOf(config.token))
                responseSummary = summary
                streaming = status in 200..299 && response.contentType()?.withoutParameters() == ContentType.Text.EventStream
                if (streaming) return@execute readCliStream(response, summary, config.token, output, writeFile)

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
                    val context = if (problem == null) summary else "$summary $problem"
                    val failure = try {
                        val detail = context.withCliResponseDetail(response.readCliDiagnosticBody(), config.token)
                        CliCredentialFailure(detail, null, config.token)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        CliCredentialFailure("$context Could not read response body.", failure, config.token)
                    }
                    if (problem != null) throw failure
                    // The backend can report a nonzero CLI exit with an HTTP error status.
                    val diagnostic = failure.cliDiagnostic()
                    output(if (diagnostic.endsWith('\n')) diagnostic else "$diagnostic\n", true)
                    return@execute CliStreamFrame.Exit(checkNotNull(code))
                }

                val rawBody = response.bodyAsText()
                val body = if (code == 0 && rawBody.isNotEmpty() && isMcpToolInvocation(segmentRequest.args)) {
                    materializeMcpResult(segmentRequest.args[0], rawBody)
                } else {
                    rawBody
                }
                if (body.isNotEmpty()) output(body, code != 0)
                CliStreamFrame.Exit(checkNotNull(code))
            }
            val deadline = receiptDeadline
            if (deadline == null) receive() else {
                withTimeoutOrNull(-deadline.elapsedNow()) { receive() } ?: run {
                    val failure = IllegalStateException("CLI resume did not return a receipt before its deadline.")
                    val summary = responseSummary
                    // A resume deadline belongs to the already-started stream, even before the next segment's headers.
                    if (streaming || summary == null) throw CliOutcomeUnknown(failure, config.token, summary)
                    throw CliCredentialFailure(summary, failure, config.token)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (diagnosed: CliCredentialFailure) {
            throw diagnosed
        } catch (failure: Exception) {
            val summary = responseSummary
            val message = when {
                summary != null -> "$summary Could not complete the CLI response."
                segmentRequest === request ->
                    "POST $CliEndpointPath to ${config.backendUrl} failed before receiving HTTP response headers."
                else -> "CLI resume POST $CliEndpointPath to ${config.backendUrl} failed before receiving HTTP response headers."
            }
            throw CliCredentialFailure(message, failure, config.token)
        }
        when (segment) {
            is CliStreamFrame.Exit -> return segment.code
            is CliStreamFrame.Reconnect -> {
                segmentRequest = CliRequest(args = segment.resumeArgs, tty = request.tty)
                // The args identify the server-side wait/deadline. Do not invent a timeout
                // option or reset the local budget on subsequent segments.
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

private val BuiltInCliNamespaces: Set<String> = setOf(
    "acp",
    "agent",
    "ask",
    "auth",
    "daemon",
    "environment",
    "event",
    "image",
    "mcp",
    "provider",
    "schedule",
    "search",
    "session",
    "terminal",
    "tool",
    "tui",
    "web",
)

private fun isMcpToolInvocation(args: List<String>): Boolean =
    args.size >= 2 &&
        !args[0].startsWith("-") &&
        args[0] !in BuiltInCliNamespaces

private val ResumeReceiptGrace: Duration = 5.seconds

internal class CliOutcomeUnknown(cause: Exception, credential: String? = null, responseSummary: String? = null) :
    CliCredentialFailure(
        "CLI response interrupted; the command outcome is unknown. The command was not replayed." +
            responseSummary?.let { " $it" }.orEmpty(),
        cause,
        credential,
    )

private inline fun <T> receiveCliStreamPart(summary: String, credential: String, read: () -> T): T = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    throw CliOutcomeUnknown(failure, credential, summary)
}

// JSON encodes text line breaks. Still accept SSE comments, CRLF, and multi-line data fields.
// A partial final event must not be accepted as a receipt.
private suspend fun readCliStream(
    response: HttpResponse,
    summary: String,
    credential: String,
    output: (text: String, error: Boolean) -> Unit,
    writeFile: suspend (CliStreamFrame.FileOutput) -> Path,
): CliStreamFrame {
    val channel = receiveCliStreamPart(summary, credential) { response.bodyAsChannel() }
    while (true) {
        when (val frame = receiveCliStreamPart(summary, credential) { channel.readCliFrame() }) {
            is CliStreamFrame.Exit, is CliStreamFrame.Reconnect -> return frame
            is CliStreamFrame.Stdout -> output(frame.text, false)
            is CliStreamFrame.Stderr -> output(frame.text, true)
            is CliStreamFrame.FileOutput -> output("${writeFile(frame)}\n", false)
        }
    }
}

private suspend fun ByteReadChannel.readCliFrame(): CliStreamFrame {
    var event = ""
    val data = StringBuilder()
    var hasData = false
    while (true) {
        val line = readLineStrict(CliWireProtocol.MaxRequestBytes.toLong())
            ?: error("CLI stream ended without an exit frame")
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
