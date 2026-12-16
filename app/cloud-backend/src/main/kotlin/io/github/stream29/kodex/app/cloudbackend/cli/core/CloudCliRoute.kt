package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.AgentCliHostKey
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.BusinessSlowWriter
import io.github.stream29.kodex.app.cloudbackend.CallerIdentity
import io.github.stream29.kodex.app.cloudbackend.CloudBusinessAuthentication
import io.github.stream29.kodex.app.cloudbackend.RpcProtocolVersionPlugin
import io.github.stream29.kodex.app.cloudbackend.forDiagnosticLog
import io.github.stream29.kodex.app.cloudbackend.isDisconnectedWrite
import io.github.stream29.kodex.app.cloudbackend.observeJettyWriteFailure
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.app.cloudbackend.trackBusinessDisconnect
import io.github.stream29.kodex.app.cloudbackend.withClientDisconnectCancellation
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.BusinessSseKeepaliveInterval
import io.github.stream29.kodex.backend.http.BusinessSseWriteTimeout
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.rpc.server.withAuthenticatedAgentCaller
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.charset.CharacterCodingException

private val cliRouteLogger = KotlinLogging.logger {}

internal class CliContext(
    val identity: CallerIdentity.Cli,
    val request: CliInvocation,
    agentHeader: String? = null,
    invocationHeader: String? = null,
) {
    val host: AgentCliHostKey? = when (identity) {
        is CallerIdentity.AgentCli -> identity.host
        is CallerIdentity.OperatorBearer -> null
    }
    val agentId: Int? = host?.agentId?.value ?: agentHeader?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
    val invocationId: String? = host?.invocationId ?: invocationHeader?.takeIf { it.isNotBlank() }

    suspend fun <T> withVerifiedCaller(block: suspend () -> T): T = when (identity) {
        is CallerIdentity.OperatorBearer -> block()
        is CallerIdentity.AgentCli -> withAuthenticatedAgentCaller(identity.host.agentId, identity.host.invocationId, block)
    }
}

/** An explicit target changes the resource, never the calling identity. */
internal fun CliContext.agentOrDefaultTarget(args: CliArguments): AgentId =
    optionalAgentTarget(args) ?: cliUsage("Specify --agent or use an Agent execution context.")

/** Optional target resolution for commands like `search` that do not require an Agent. */
internal fun CliContext.optionalAgentTarget(args: CliArguments): AgentId? =
    args.explicitAgentId() ?: agentId?.let(::AgentId)

/** Target resolution for commands requiring an explicit `--agent` flag. */
internal fun CliArguments.requiredAgentId(): AgentId =
    explicitAgentId() ?: cliUsage("Missing required --agent ID.")

private fun CliArguments.explicitAgentId(): AgentId? = option("--agent")?.let { raw ->
    AgentId(raw.toIntOrNull()?.takeIf { it >= 0 } ?: cliUsage("Invalid --agent ID."))
}

/** Admission covers command execution too: a ticket may already exist before the first frame. */
internal class CliDrain {
    private val stop = CompletableDeferred<Unit>()
    val draining: Deferred<Unit> get() = stop
    private val active = mutableSetOf<Job>()

    suspend fun serve(call: RoutingCall, block: suspend () -> Unit) = coroutineScope {
        val request = coroutineContext.job
        if (!synchronized(active) { !stop.isCompleted && active.add(request) }) {
            return@coroutineScope call.respondCliText(cliBusinessFailure(BusinessErrorCode.UNAVAILABLE))
        }
        try {
            block()
        } finally {
            synchronized(active) { active.remove(request) }
        }
    }

    suspend fun drain() {
        stop.complete(Unit)
        val pending = synchronized(active) { active.toList() }
        if (withTimeoutOrNull(BusinessSseWriteTimeout) { pending.joinAll() } == null) {
            cliRouteLogger.warn { "CLI drain timed out; cancelling unfinished requests." }
            pending.forEach { it.cancel() }
            pending.joinAll()
        }
    }
}

internal fun Route.installCloudCliRoute(
    authentication: CloudBusinessAuthentication,
    engine: CliEngine,
    protocolVersion: String,
    drain: CliDrain = CliDrain(),
) {
    post(CliWireProtocol.Path) {
        if (call.isHandled) return@post
        call.trackBusinessDisconnect()
        val result = try {
            val identity = authentication.authenticateCli(call)
            if (!call.request.contentType().withoutParameters().match(ContentType.Application.Json)) {
                CliResult.Text("Expected application/json.\n", 2, HttpStatusCode.UnsupportedMediaType)
            } else {
                val channel = call.receiveChannel()
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val count = channel.readAvailable(buffer, 0, buffer.size)
                    if (count < 0) break
                    if (count > CliWireProtocol.MaxRequestBytes - bytes.size()) {
                        rejectBusiness(BusinessErrorCode.REQUEST_TOO_LARGE)
                    }
                    bytes.write(buffer, 0, count)
                }
                val request = try {
                    CliWireProtocol.decodeRequest(bytes.toByteArray())
                } catch (_: IllegalArgumentException) {
                    rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
                } catch (_: CharacterCodingException) {
                    rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
                }
                val headers = call.request.headers
                val context = when (identity) {
                    is CallerIdentity.AgentCli -> {
                        if (!identity.credential.verify()) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                        CliContext(identity, request)
                    }
                    is CallerIdentity.OperatorBearer -> CliContext(
                        identity, request,
                        headers.getAll(CliWireProtocol.AgentIdHeader)?.singleOrNull(),
                        headers.getAll(CliWireProtocol.InvocationIdHeader)?.singleOrNull(),
                    )
                }
                if (request is CliInvocation.DiscoverDynamicCommands) {
                    return@post call.executeCli(context, engine, drain.draining)
                }
                return@post drain.serve(call) { call.executeCli(context, engine, drain.draining) }
            }
        } catch (failure: BusinessRejected) {
            if (call.response.isCommitted) throw failure
            cliBusinessFailure(failure)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            if (call.response.isCommitted) throw failure
            // Do not echo request bodies, authentication material or upstream exception strings.
            cliRouteLogger.error(failure.forDiagnosticLog()) {
                "Unhandled /api/cli failure (requestId=${call.callId ?: "none"})."
            }
            cliBusinessFailure(BusinessErrorCode.INTERNAL)
        }
        call.respondCliText(result)
    }.apply {
        install(RpcProtocolVersionPlugin) {
            this.protocolVersion = protocolVersion
            requireHeader = true
        }
        install(HttpRequestLifecycle) { cancelCallOnClose = true }
    }
}

private suspend fun RoutingCall.respondCliText(result: CliResult.Text) {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header(CliWireProtocol.ExitCodeHeader, result.exitCode.toString())
    respondText(result.body, ContentType.parse(CliWireProtocol.TextContentType), result.status)
}

private suspend fun RoutingCall.executeCli(context: CliContext, engine: CliEngine, draining: Deferred<Unit>) {
    var pending: CliResult.Stream? = null
    var terminal = false
    try {
        withClientDisconnectCancellation {
            when (val result = engine.execute(context)) {
                is CliResult.Text -> respondCliText(result)
                is CliResult.Stream -> {
                    pending = result
                    response.header(HttpHeaders.CacheControl, "no-store")
                    response.header("X-Accel-Buffering", "no")
                    val writer = currentCoroutineContext().job
                    observeJettyWriteFailure { failure ->
                        if (isDisconnectedWrite(failure)) writer.cancel(CancellationException("Client disconnected", failure))
                    }
                    // Jetty closes OutputStreamContent synchronously. A successful frame flush alone
                    // does not establish that the final socket write completed.
                    respondOutputStream(ContentType.parse(CliWireProtocol.SseContentType)) {
                        terminal = writeCliStream(context, result, draining)
                    }
                }
            }
        }
        if (terminal) pending = null
    } finally {
        pending?.let { stream -> withContext(NonCancellable) { stream.onDisconnect() } }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun OutputStream.writeCliStream(
    context: CliContext,
    stream: CliResult.Stream,
    draining: Deferred<Unit>,
): Boolean = coroutineScope {
    val frames = produce<CliStreamFrame> {
        context.withVerifiedCaller { stream.frames.collect { send(it) } }
    }
    suspend fun sendFrame(text: String) {
        withTimeoutOrNull(BusinessSseWriteTimeout) {
            runInterruptible(Dispatchers.IO) {
                write(text.encodeToByteArray())
                flush()
            }
        } ?: throw BusinessSlowWriter(BusinessSseWriteTimeout)
    }
    var resumable = false
    var terminal = false
    try {
        while (!terminal) {
            val more = select {
                // Finish the first cursor even if shutdown raced with opening the command.
                // Each subsequent TerminalOutput already carries the offset of its flushed text.
                if (resumable) draining.onAwait { false }
                frames.onReceiveCatching { next ->
                    next.exceptionOrNull()?.let { throw it }
                    if (next.isClosed) return@onReceiveCatching false
                    val frame = next.getOrThrow()
                    sendFrame(CliWireProtocol.encodeSseFrame(frame))
                    if (frame is CliStreamFrame.Cursor) resumable = true
                    terminal = frame is CliStreamFrame.Exit || frame is CliStreamFrame.TerminalResult
                    true
                }
                onTimeout(BusinessSseKeepaliveInterval) {
                    sendFrame(BusinessSseKeepalive)
                    true
                }
            }
            if (!more) break
        }
        terminal
    } finally {
        frames.cancel()
    }
}
