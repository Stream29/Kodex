package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.asMcpServerSettingsState
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.McpServerExpectation
import io.github.stream29.kodex.rpc.models.McpServerTarget
import io.github.stream29.kodex.rpc.models.SaveMcpServerRequest
import io.github.stream29.kodex.cli.auth.KodexAuthLoginAttempt
import io.github.stream29.kodex.mcp.contract.*
import io.github.stream29.kodex.rpc.models.OAuthChallenge
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Editors round-trip only summaries and Keep markers. Secrets are resolved by the server. */
internal class RpcMcpSettingsDependencies(
    private val global: RpcGlobalSettings,
    private val startAttempt: suspend (OAuthTarget, CoroutineScope, ResourceScope) -> KodexAuthLoginAttempt,
    private val rpc: GlobalBusiness,
    private val write: suspend (suspend () -> Unit) -> Unit,
) : McpSettingsDependencies {
    override val servers: StateFlow<List<McpServerSettingsState>> =
        global.mcp.projectState { values -> values.map { it.asMcpServerSettingsState() } }
    override val loginOwner: Any get() = global

    private fun requireCurrent(server: McpServerSettingsState) {
        global.ensureActive()
        check(server.serverId != null && servers.value.any {
            it.owner == server.owner && it.serverId == server.serverId && it.serverName == server.serverName && !it.readOnly
        }) { "The MCP server changed. Reopen its settings." }
    }

    private fun captureTarget(server: McpServerSettingsState): McpServerTarget {
        requireCurrent(server)
        return McpServerTarget(server.serverName, checkNotNull(server.serverId))
    }

    override fun captureEditor(server: McpServerSettingsState?, scope: ResourceScope): McpEditHandle {
        val expected = server?.let {
            requireCurrent(it)
            val generation = checkNotNull(it.editGeneration) {
                "The MCP server version is unavailable. Reopen its settings."
            }
            McpServerExpectation(McpServerTarget(it.serverName, checkNotNull(it.serverId)), generation)
        }
        val initial = server?.editorDraft()
        return object : McpEditHandle {
            override val originalName: String? = server?.serverName
            override val initialDraft: McpServerDraft? = initial
            private var released = false
            override suspend fun save(draft: McpServerDraft) {
                check(!released) { "The MCP editor is no longer active." }
                write {
                    global.ensureActive()
                    server?.let(::requireCurrent)
                    rpc.saveMcpServer(SaveMcpServerRequest(draft, expected, scope))
                }
                released = true
            }
            override fun release() { released = true }
        }
    }

    override fun captureServer(server: McpServerSettingsState, scope: ResourceScope): McpServerHandle {
        val target = captureTarget(server)
        return object : McpServerHandle {
            private var released = false
            override suspend fun delete() {
                check(!released) { "The MCP target is no longer active." }
                write {
                    requireCurrent(server)
                    rpc.deleteMcpServer(target, scope)
                }
                released = true
            }
            override suspend fun setEnabled(enabled: Boolean) {
                check(!released) { "The MCP target is no longer active." }
                write {
                    requireCurrent(server)
                    rpc.setMcpServerEnabled(target, enabled, scope)
                }
                released = true
            }
            override fun release() { released = true }
        }
    }

    override suspend fun startLogin(
        server: McpServerSettingsState, interactionScope: CoroutineScope, scope: ResourceScope,
    ): McpSettingsLogin? {
        requireCurrent(server)
        if (server.oauth == null || server.transport != McpTransportKind.StreamableHttp) return null
        val attempt = startAttempt(OAuthTarget.Mcp(server.serverName), interactionScope, scope)
        val browserRedirect = attempt.challenge as? OAuthChallenge.BrowserRedirect
            ?: run { attempt.release(); error("Expected an MCP browser authorization challenge.") }
        return object : McpSettingsLogin {
            override val serverName: String = server.serverName
            override val authorizationUrl: String = browserRedirect.url
            override suspend fun awaitCompletion() { attempt.awaitCompletion() }
            override fun release() { attempt.release() }
            override fun cancel() { attempt.cancel() }
        }
    }
    override suspend fun defaultOAuthRedirectUri(): String = rpc.getMcpOAuthRedirectUri().redirectUri
    override suspend fun reconnect(server: McpServerSettingsState, scope: ResourceScope) {
        rpc.reconnectMcpServer(captureTarget(server), scope)
    }
    override suspend fun logout(server: McpServerSettingsState, scope: ResourceScope) {
        requireCurrent(server)
        rpc.logoutMcpServer(server.serverName, scope)
    }
    override fun reportFailure(failure: Throwable) { global.reportOperationFailure("MCP settings operation failed", failure) }
    override fun captureWriteFailure(operation: String): (Throwable, McpWriteFailureTarget) -> Unit =
        global.captureMcpWriteFailure(operation)
}

private fun McpServerSettingsState.editorDraft(): McpServerDraft = when (transport) {
    McpTransportKind.StreamableHttp -> McpServerDraft.StreamableHttp(
        serverName, enabled, McpStreamableHttpDraft(checkNotNull(streamableHttpUrl), headerNames.associateWith { McpSecretDraft.Keep }, oauth?.let {
            McpOAuthDraft(it.clientId, if (it.hasClientSecret) McpSecretDraft.Keep else null,
                it.redirectUri, it.authorizationEndpoint, it.tokenEndpoint, it.resource, it.scopes)
        }),
        description,
    )
    McpTransportKind.Stdio -> McpServerDraft.Stdio(
        serverName, enabled,
        McpStdioDraft(checkNotNull(stdioCommand), checkNotNull(stdioEnvironmentId)),
        description,
    )
}
