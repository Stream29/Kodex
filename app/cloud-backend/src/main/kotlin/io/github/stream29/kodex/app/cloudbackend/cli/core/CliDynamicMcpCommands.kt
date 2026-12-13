@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.cli.contract.CliCommand
import io.github.stream29.kodex.cli.contract.CliContract
import io.github.stream29.kodex.cli.contract.DynamicMcpCommand
import io.github.stream29.kodex.cli.contract.DynamicMcpTool
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.openai.CallToolResult
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

internal suspend fun CliCoreBackend.discoverCliMcpCommands(): List<DynamicMcpCommand> = getMcpServers().asSequence()
    .filterNot { it.serverName in CliContract.reservedTopLevelNames }
    .sortedBy { it.serverName }
    .map { DynamicMcpCommand(it.serverName, it.toolListSummary()) }
    .toList()

internal class CliDynamicMcpCommands(
    private val backend: CliCoreBackend,
    private val media: CliMediaGateway,
) {
    suspend fun discover(): List<DynamicMcpCommand> = backend.discoverCliMcpCommands()

    suspend fun help(command: CliCommand.DynamicMcp): CliResult {
        return when (val resolved = resolveHealthyServer(command.server)) {
            is ResolvedMcpServer.Unavailable -> CliResult.Text("${resolved.diagnostic}\n", exitCode = 1)
            is ResolvedMcpServer.Ready -> renderMcpHelp(command, resolved.tools)
        }
    }

    private fun renderMcpHelp(command: CliCommand.DynamicMcp, tools: List<McpCatalogTool>): CliResult.Text {
        val toolName = command.tool
        val text = if (toolName == null) {
            CliContract.renderDynamicMcpServerHelp(
                command.server,
                tools.first().serverInstructions.ifBlank { "MCP tools on '${command.server}'." },
                tools.map { DynamicMcpTool(it.toolName, it.description) },
            )
        } else {
            val tool = tools.firstOrNull { it.toolName == toolName }
                ?: cliUsage("Unknown tool '$toolName' on MCP server '${command.server}'.")
            CliContract.renderDynamicMcpToolHelp(
                command.server,
                DynamicMcpTool(tool.toolName, tool.description, CliJson.encodeToString(ObjectPropertyDefinition.serializer(), tool.inputSchema)),
            )
        }
        return CliResult.Text(text.withFinalNewline())
    }

    suspend fun execute(context: CliContext, command: CliCommand.DynamicMcp, args: CliArguments): CliResult {
        val resolved = resolveHealthyServer(command.server)
        if (resolved is ResolvedMcpServer.Unavailable) return CliResult.Text("${resolved.diagnostic}\n", exitCode = 1)
        val tools = (resolved as ResolvedMcpServer.Ready).tools
        val toolName = command.tool ?: return renderMcpHelp(command, tools)
        if (tools.none { it.toolName == toolName }) cliUsage("Unknown tool '$toolName' on MCP server '${command.server}'.")

        val arguments = when (val raw = args.jsonInput(required = false)) {
            null -> JsonObject(emptyMap())
            is JsonObject -> raw
            else -> cliUsage("Tool arguments must be a JSON object.")
        }
        val result = backend.callMcpTool(command.server, toolName, arguments)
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
        val target = media.target(env, context.agentId?.let(::AgentId))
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
        data class Ready(val tools: List<McpCatalogTool>) : ResolvedMcpServer
        data class Unavailable(val diagnostic: String) : ResolvedMcpServer
    }

    private suspend fun resolveHealthyServer(serverName: String): ResolvedMcpServer {
        var servers = backend.getMcpServers()
        var state = servers.firstOrNull { it.serverName == serverName }
        if (state.isStarting()) {
            withTimeoutOrNull(backend.mcpConnectTimeout) {
                backend.observeMcpServers().firstOrNull { snapshot ->
                    servers = snapshot
                    state = snapshot.firstOrNull { it.serverName == serverName }
                    !state.isStarting()
                }
            }
        }
        if (state?.let { it.enabled && it.connection == McpClientState.Healthy } == true) {
            val tools = backend.listMcpTools().filter { it.serverName == serverName }
            if (tools.isNotEmpty()) return ResolvedMcpServer.Ready(tools)
        }
        return ResolvedMcpServer.Unavailable(
            formatUnavailableMcpServerDiagnostic(serverName, state, servers, backend.mcpConnectTimeout),
        )
    }
}

private fun JsonObject.string(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
