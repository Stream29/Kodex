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
                if (status in 200..299 && response.contentType()?.withoutParameters() == ContentType.Text.EventStream) {
                    readCliStream(response.bodyAsChannel(), output, writeFile)
                } else {
                    val redirected = status in 300..399
                    val exitHeader = response.headers[CliWireProtocol.ExitCodeHeader]
                    val code = exitHeader?.toIntOrNull()
                    if (redirected || code == null) {
                        val rejected = redirected || status == 401 || status == 403 || status == 404
                        val headerIssue = if (exitHeader == null) "missing" else "invalid"
                        val requestId = response.headers["X-Request-Id"]?.let { "; requestId=$it" }.orEmpty()
                        val summary = if (redirected) {
                            "Backend redirected POST $CliEndpointPath (HTTP $status$requestId); not followed."
                        } else {
                            "POST $CliEndpointPath returned HTTP $status ($headerIssue ${CliWireProtocol.ExitCodeHeader}$requestId)."
                        }
                        val safeSummary = summary.redactCliDiagnostic(listOf(config.token))
                        val diagnostic = try {
                            safeSummary.withCliResponseDetail(response.readCliDiagnosticBody(), config.token)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            val message = "$safeSummary Could not read non-command response body."
                            if (rejected) throw CliResponseRejected(message, failure, config.token)
                            throw IllegalStateException(message, failure)
                        }
                        if (rejected) throw CliResponseRejected(diagnostic)
                        error(diagnostic)
                    }
                    val rawBody = response.bodyAsText()
                    val body = if (code == 0 && rawBody.isNotEmpty() && isMcpToolInvocation(segmentRequest.args)) {
                        materializeMcpResult(segmentRequest.args[0], rawBody)
                    } else {
                        rawBody
                    }
                    if (body.isNotEmpty()) output(body, code != 0)
                    CliStreamFrame.Exit(code)
                }
            }
            val deadline = receiptDeadline
            if (deadline == null) receive() else {
                withTimeoutOrNull(-deadline.elapsedNow()) { receive() }
                    ?: error("CLI resume did not return a receipt before its deadline")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (rejected: CliResponseRejected) {
            if (segmentRequest === request) throw rejected
            throw CliOutcomeUnknown(rejected, config.token)
        } catch (failure: Exception) {
            throw CliOutcomeUnknown(failure, config.token)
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

private class CliResponseRejected(message: String, cause: Exception? = null, credential: String? = null) :
    CliCredentialFailure(message, cause, credential)

internal class CliOutcomeUnknown(cause: Exception, credential: String? = null) :
    CliCredentialFailure("CLI response interrupted; the command outcome is unknown. The command was not replayed.", cause, credential)

// JSON encodes text line breaks. Still accept SSE comments, CRLF, and multi-line data fields.
// A partial final event must not be accepted as a receipt.
private suspend fun readCliStream(
    channel: ByteReadChannel,
    output: (text: String, error: Boolean) -> Unit,
    writeFile: suspend (CliStreamFrame.FileOutput) -> Path,
): CliStreamFrame {
    var event = ""
    val data = StringBuilder()
    var hasData = false
    while (true) {
        val line = channel.readLineStrict(CliWireProtocol.MaxRequestBytes.toLong())
            ?: error("CLI stream ended without an exit frame")
        if (line.isEmpty()) {
            if (hasData) {
                when (val frame = CliWireProtocol.decodeSseEvent(event, data.toString())) {
                    is CliStreamFrame.Exit, is CliStreamFrame.Reconnect -> return frame
                    is CliStreamFrame.Stdout -> output(frame.text, false)
                    is CliStreamFrame.Stderr -> output(frame.text, true)
                    is CliStreamFrame.FileOutput -> output("${writeFile(frame)}\n", false)
                }
            }
            event = ""
            data.clear()
            hasData = false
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
