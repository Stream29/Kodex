@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentAccessReviewer
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.cli.server.contract.CliCommand
import io.github.stream29.kodex.cli.server.contract.CliContract
import io.github.stream29.kodex.cli.server.contract.DynamicMcpCommand
import io.github.stream29.kodex.cli.server.contract.DynamicMcpTool
import io.github.stream29.kodex.cli.server.contract.formatCliArg
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.mcp.contract.McpCatalogSchemaSerializer
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.mcp.contract.McpTool
import io.github.stream29.kodex.mcp.contract.isMountableMcpServerName
import io.github.stream29.kodex.openai.CallToolResult
import io.ktor.http.HttpStatusCode
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

private suspend fun CliResourceBackend.currentMcpServers(): List<McpManagedServerState> {
    val servers = observeMcpServers()
    currentCoroutineContext().ensureActive()
    return servers.first()
}

internal suspend fun CliResourceBackend.discoverCliMcpCommands(): List<DynamicMcpCommand> = currentMcpServers().asSequence()
    .filter { isMountableMcpServerName(it.serverName) }
    .map { DynamicMcpCommand(it.serverName, it.toolListSummary()) }
    .toList()

internal class CliDynamicMcpCommands(
    private val backend: CliResourceBackend,
    private val media: CliMediaGateway,
    private val reviewer: AgentAccessReviewer,
) {
    internal val imageAccess = CliAccess(AgentAction.Media, CliTarget.OptionalOrHost)

    suspend fun discover(): List<DynamicMcpCommand> = backend.discoverCliMcpCommands()

    suspend fun help(command: CliCommand.DynamicMcp): CliResult {
        return when (val resolved = resolveHealthyServer(command.server)) {
            is ResolvedMcpServer.Unavailable -> CliResult.Text("${resolved.diagnostic}\n", exitCode = 1)
            is ResolvedMcpServer.Ready -> renderMcpHelp(command, resolved.client.listTools())
        }
    }

    private fun renderMcpHelp(command: CliCommand.DynamicMcp, tools: List<McpTool>): CliResult.Text {
        val toolName = command.tool
        val text = if (toolName == null) {
            CliContract.renderDynamicMcpServerHelp(
                command.server,
                tools.first().serverInstructions.ifBlank { "MCP tools on ${formatCliArg(command.server)}." },
                tools.map { DynamicMcpTool(it.toolName, it.description) },
            )
        } else {
            val tool = tools.firstOrNull { it.toolName == toolName }
                ?: cliUsage("Unknown tool '$toolName' on MCP server ${formatCliArg(command.server)}.")
            CliContract.renderDynamicMcpToolHelp(
                command.server,
                DynamicMcpTool(tool.toolName, tool.description, CliJson.encodeToString(McpCatalogSchemaSerializer, tool.inputSchema)),
            )
        }
        return CliResult.Text(text.withFinalNewline())
    }

    suspend fun execute(context: CliContext, command: CliCommand.DynamicMcp, args: CliArguments): CliResult {
        if (args.option("--json") != null && args.hasFile) cliUsage("--json and --file are mutually exclusive.")
        val resolved = resolveHealthyServer(command.server)
        if (resolved is ResolvedMcpServer.Unavailable) return CliResult.Text("${resolved.diagnostic}\n", exitCode = 1)
        val client = (resolved as ResolvedMcpServer.Ready).client
        val toolName = command.tool ?: return renderMcpHelp(command, client.listTools())

        val result = backend.callMcpTool(client, toolName) {
            when (val raw = args.jsonInput()) {
                null -> JsonObject(emptyMap())
                is JsonObject -> raw
                else -> cliUsage("Tool arguments must be a JSON object.")
            }
        } ?: cliUsage("Unknown tool '$toolName' on MCP server ${formatCliArg(command.server)}.")
        val rewritten = transferImages(context, command.server, args.option("--env"), result)
        return cliJson(CallToolResult.serializer(), rewritten)
    }

    private suspend fun transferImages(
        context: CliContext,
        server: String,
        env: String?,
        result: CallToolResult,
    ): CallToolResult {
        if (result.content.none { (it as? JsonObject)?.string("type") == "image" }) return result
        val agent = context.agentId?.let(::AgentId)
        if (!imageAccess.review(context, reviewer, agent)) throw AgentNotFound()
        val target = media.target(env, agent)
        val safeServer = server.map { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_') ch else '_' }.joinToString("")
        return result.copy(content = result.content.map { item ->
            val image = (item as? JsonObject)?.takeIf { it.string("type") == "image" } ?: return@map item
            val mimeType = image.string("mimeType") ?: image.string("mime_type") ?: "application/octet-stream"
            val bytes = image.string("data")?.let { decodeCliMediaBase64(it.substringAfter(";base64,", it)) }
                ?: throw CliMediaFailure("MCP server returned an invalid or oversized inline image.", HttpStatusCode.BadGateway)
            val extension = when (mimeType.lowercase()) {
                "image/png" -> "png"
                "image/jpeg", "image/jpg" -> "jpg"
                "image/gif" -> "gif"
                "image/webp" -> "webp"
                "image/bmp" -> "bmp"
                "image/svg+xml" -> "svg"
                "image/avif" -> "avif"
                else -> "bin"
            }
            val path = media.save(target, "media/mcp/$safeServer/${Uuid.random()}.$extension", bytes)
            buildJsonObject {
                put("type", "image_file")
                put("mimeType", mimeType)
                put("path", path)
            }
        })
    }

    private sealed interface ResolvedMcpServer {
        data class Ready(val client: McpClient) : ResolvedMcpServer
        data class Unavailable(val diagnostic: String) : ResolvedMcpServer
    }

    private suspend fun resolveHealthyServer(serverName: String): ResolvedMcpServer {
        val timeout = backend.mcpConnectTimeout
        var servers = backend.currentMcpServers()
        var state = servers.firstOrNull { it.serverName == serverName }
        var waitStartedAt: TimeMark? = null
        var refreshed = false

        while (true) {
            if (state.isStarting()) {
                val remaining = waitStartedAt?.let { timeout - it.elapsedNow() } ?: run {
                    waitStartedAt = TimeSource.Monotonic.markNow()
                    timeout
                }
                if (remaining > Duration.ZERO) {
                    withTimeoutOrNull(remaining) {
                        backend.observeMcpServers().firstOrNull { snapshot ->
                            servers = snapshot
                            state = snapshot.firstOrNull { it.serverName == serverName }
                            !state.isStarting()
                        }
                    }
                }
            }
            if (!refreshed && state.isAuthenticationBlocked()) {
                refreshed = true
                servers = backend.getMcpServers()
                state = servers.firstOrNull { it.serverName == serverName }
                continue
            }
            break
        }
        if (state?.let { it.enabled && it.connection == McpClientState.Healthy } == true) {
            val client = backend.mcpClient(serverName)
            if (client != null && client.listTools().isNotEmpty()) return ResolvedMcpServer.Ready(client)
        }
        return ResolvedMcpServer.Unavailable(
            formatUnavailableMcpServerDiagnostic(serverName, state, servers, timeout),
        )
    }
}

private fun McpManagedServerState?.isAuthenticationBlocked(): Boolean =
    this != null && enabled && connection == McpClientState.AuthenticationBlocked

private fun JsonObject.string(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
