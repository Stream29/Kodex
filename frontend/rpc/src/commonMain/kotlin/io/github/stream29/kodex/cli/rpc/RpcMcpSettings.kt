package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.asMcpServerSettingsState
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.mcp.contract.resolveMcpServerName
import io.github.stream29.kodex.mcp.contract.toConfiguration
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

internal class RpcMcpSettings(
    private val global: RpcGlobalSettings,
    private val rpc: GlobalBusiness,
    scope: CoroutineScope,
) : AutoCloseable {
    private val owner = Job(scope.coroutineContext[Job])
    val servers: StateFlow<List<McpServerSettingsState>> =
        global.mcp.projectState { values -> values.map { it.asMcpServerSettingsState() } }

    fun capture(): Map<String, McpServerConfiguration> {
        owner.ensureActive()
        global.ensureActive()
        return global.settings.value.mcpServers
    }

    suspend fun save(
        captured: Map<String, McpServerConfiguration>,
        originalName: String?,
        draft: McpServerDraft,
    ): Boolean {
        owner.ensureActive()
        val name = resolveMcpServerName(draft.serverName, originalName)
        require(originalName == name || captured[name] == null) { "An MCP server already has this name." }
        val previous = originalName?.let { captured[it] }
        if (originalName != null) requireNotNull(previous)
        val configuration = draft.toConfiguration(previous, preserveOAuth = originalName == name)
        val targets = setOfNotNull(originalName, name)
        return global.settings.editField(
            targets.associateWith { captured[it] },
            { value -> targets.associateWith { value.mcpServers[it] } },
            { value -> value.copy(mcpServers = value.mcpServers.toMutableMap().apply {
                originalName?.let(::remove)
                put(name, configuration)
            }) },
            { owner.ensureActive(); global.ensureActive() },
        )
    }

    suspend fun delete(name: String, captured: McpServerConfiguration): Boolean =
        global.settings.editField(captured, { it.mcpServers[name] }, { it.copy(mcpServers = it.mcpServers - name) }) {
            owner.ensureActive(); global.ensureActive()
        }

    suspend fun setEnabled(name: String, captured: McpServerConfiguration, enabled: Boolean): Boolean {
        val changed = when (captured) {
            is McpServerConfiguration.StreamableHttp -> captured.copy(enabled = enabled)
            is McpServerConfiguration.Stdio -> captured.copy(enabled = enabled)
        }
        return global.settings.editField(captured, { it.mcpServers[name] },
            { it.copy(mcpServers = it.mcpServers + (name to changed)) },
            { owner.ensureActive(); global.ensureActive() },
        )
    }

    suspend fun defaultOAuthRedirectUri(): String { owner.ensureActive(); return rpc.getMcpOAuthRedirectUri().redirectUri }
    suspend fun reconnect(name: String) { owner.ensureActive(); rpc.reconnectMcpServer(name) }
    suspend fun logout(name: String) { owner.ensureActive(); rpc.logoutMcpServer(name) }
    override fun close() { owner.cancel() }
}
