package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.cloudbackend.AgentCliHostKey
import io.github.stream29.kodex.app.cloudbackend.BusinessRejected
import io.github.stream29.kodex.app.cloudbackend.CallerIdentity
import io.github.stream29.kodex.app.cloudbackend.CloudBusinessAuthentication
import io.github.stream29.kodex.app.cloudbackend.RpcProtocolVersionPlugin
import io.github.stream29.kodex.app.cloudbackend.forDiagnosticLog
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.app.cloudbackend.withClientDisconnectCancellation
import io.github.stream29.kodex.backend.http.BusinessErrorCode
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
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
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

    fun requireAgentTarget(agentId: Int) {
        if (host != null && host.agentId.value != agentId) rejectBusiness(BusinessErrorCode.FORBIDDEN)
    }

    suspend fun <T> withVerifiedCaller(block: suspend () -> T): T = when (identity) {
        is CallerIdentity.OperatorBearer -> block()
        is CallerIdentity.AgentCli -> withAuthenticatedAgentCaller(identity.host.agentId, identity.host.invocationId, block)
    }
}

/** Shared target resolution for commands that act only on the current execution host. */
internal fun CliContext.selfOrOperatorTarget(args: CliArguments): AgentId {
    val id = args.option("--agent")?.let { raw ->
        raw.toIntOrNull()?.takeIf { it >= 0 } ?: cliUsage("Invalid --agent ID.")
    } ?: agentId ?: cliUsage("Specify --agent or use an Agent execution context.")
    requireAgentTarget(id)
    return AgentId(id)
}

/** Target resolution for commands that accept an explicit `--agent` or default to the verified caller context. */
internal fun CliContext.agentOrDefaultTarget(args: CliArguments): AgentId {
    val id = args.option("--agent")?.let { raw ->
        raw.toIntOrNull()?.takeIf { it >= 0 } ?: cliUsage("Invalid --agent ID.")
    } ?: agentId ?: cliUsage("Specify --agent or use an Agent execution context.")
    return AgentId(id)
}

/** Optional target resolution for commands like `search` that do not require an Agent. */
internal fun CliContext.optionalAgentTarget(args: CliArguments): AgentId? =
    args.option("--agent")?.let { raw ->
        val id = raw.toIntOrNull()?.takeIf { it >= 0 } ?: cliUsage("Invalid --agent ID.")
        AgentId(id)
    } ?: agentId?.let(::AgentId)

/** Target resolution for commands requiring an explicit `--agent` flag. */
internal fun CliArguments.requiredAgentId(): AgentId {
    val raw = option("--agent") ?: cliUsage("Missing required --agent ID.")
    val id = raw.toIntOrNull()?.takeIf { it >= 0 } ?: cliUsage("Invalid --agent ID.")
    return AgentId(id)
}

internal fun Route.installCloudCliRoute(
    authentication: CloudBusinessAuthentication,
    engine: CliEngine,
    protocolVersion: String,
) {
    post(CliWireProtocol.Path) {
        if (call.isHandled) return@post
        var stream: CliResult.Stream? = null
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
                when (val response = call.withClientDisconnectCancellation {
                    engine.execute(context).also { stream = it as? CliResult.Stream }
                }) {
                    is CliResult.Text -> response
                    is CliResult.Stream -> if (identity is CallerIdentity.AgentCli) {
                        // Authentication adds a coroutine context element; forward frames without
                        // emitting into a flow collected in the HTTP writer's context.
                        response.copy(frames = channelFlow {
                            context.withVerifiedCaller { response.frames.collect { frame -> send(frame) } }
                        }.buffer(Channel.RENDEZVOUS))
                    } else response
                }
            }
        } catch (failure: BusinessRejected) {
            cliBusinessFailure(failure)
        } catch (failure: CancellationException) {
            withContext(NonCancellable) { stream?.onDisconnect?.invoke(false) }
            throw failure
        } catch (failure: Exception) {
            // Do not echo request bodies, authentication material or upstream exception strings.
            cliRouteLogger.error(failure.forDiagnosticLog()) {
                "Unhandled /api/cli failure (requestId=${call.callId ?: "none"})."
            }
            cliBusinessFailure(BusinessErrorCode.INTERNAL)
        }
        when (result) {
            is CliResult.Text -> {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.response.header(CliWireProtocol.ExitCodeHeader, result.exitCode.toString())
                call.respondText(result.body, ContentType.parse(CliWireProtocol.TextContentType), result.status)
            }
            is CliResult.Stream -> {
                var reconnectFlushed = false
                var exitFlushed = false
                try {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.withClientDisconnectCancellation {
                        call.respondTextWriter(ContentType.parse(CliWireProtocol.SseContentType)) {
                            result.frames.collect { frame ->
                                write(if (frame == null) ": keepalive\n\n" else CliWireProtocol.encodeSseFrame(frame))
                                flush()
                                if (frame is CliStreamFrame.Reconnect) reconnectFlushed = true
                                if (frame is CliStreamFrame.Exit) exitFlushed = true
                            }
                        }
                    }
                } finally {
                    if (!exitFlushed) {
                        withContext(NonCancellable) { result.onDisconnect?.invoke(reconnectFlushed) }
                    } else {
                        withContext(NonCancellable) { result.onSettled?.invoke() }
                    }
                }
            }
        }
    }.apply {
        install(RpcProtocolVersionPlugin) {
            this.protocolVersion = protocolVersion
            requireHeader = true
        }
        install(HttpRequestLifecycle) { cancelCallOnClose = true }
    }
}
