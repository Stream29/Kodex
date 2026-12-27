package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.PostgresMcpServerStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.mcp.backend.McpLogin
import io.github.stream29.kodex.mcp.cloud.McpServerRef
import io.github.stream29.kodex.mcp.contract.McpServerDraft
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.McpServerExpectation
import io.github.stream29.kodex.rpc.models.McpServerTarget
import io.github.stream29.kodex.rpc.models.OAuthTarget
import kotlinx.coroutines.flow.first

internal fun PostgresMcpServerStore.requireServer(
    caller: UserContext, owner: ResourceOwner, name: String,
): McpServerRef = reference(caller, name)?.takeIf { it.owner == owner }
    ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)

internal fun PostgresMcpServerStore.requireServer(
    caller: UserContext, owner: ResourceOwner, target: McpServerTarget,
): McpServerRef = requireServer(caller, owner, target.serverName).takeIf { it.serverId == target.serverId }
    ?: rejectBusiness(BusinessErrorCode.MCP_SERVER_NOT_FOUND)

internal fun McpServerExpectation.toServerRef(owner: ResourceOwner): McpServerRef =
    McpServerRef(serverId = target.serverId, owner = owner, name = target.serverName, generation = generation)

internal fun CloudBusinessRoutes.registerMcpDomains(
    admission: CloudAdmission,
    store: PostgresMcpServerStore,
    mcp: McpBackendManager,
    login: McpLogin,
    oauth: ProviderOAuth,
) {
    stream(G.getMcpServersFlow) { _, _ -> admission.read { store.servers(identity.user, mcp, includeEditGeneration = true) } }
    unary(G.listMcpServers) { _, _ -> admission.read { store.servers(identity.user, mcp, includeEditGeneration = true).first() } }
    unary(G.saveMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        admission.run {
            val expected = b.expected?.toServerRef(owner)
            try {
                val invalid = if (b.draft is McpServerDraft.Stdio) BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY
                    else BusinessErrorCode.INVALID_REQUEST
                settingsOutcome(invalid) {
                    store.save(user, owner, b.draft, expected)
                }
            } catch (failure: BusinessRejected) {
                if (failure.code != BusinessErrorCode.INVALID_SETTINGS) throw failure
                rejectBusiness(BusinessErrorCode.RESOURCE_NAME_CONFLICT)
            }
        }
    }
    unary(G.deleteMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        admission.run { settingsOutcome { store.delete(user, store.requireServer(user, owner, b.target)) } }
    }
    unary(G.setMcpServerEnabled) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        admission.run {
            settingsOutcome { store.setEnabled(user, store.requireServer(user, owner, b.target), b.enabled) }
        }
    }
    unary(G.loginMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        store.requireServer(user, owner, b.serverName)
        oauthOutcome { oauth.startAttempt(user, owner, OAuthTarget.Mcp(b.serverName)) }
    }
    unary(G.reconnectMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        globalOutcome { admission.run { store.reconnect(user, store.requireServer(user, owner, b.target), mcp) } }
    }
    unary(G.logoutMcpServer) { _, b ->
        val user = identity.user
        val owner = user.requireWriteOwner(b.scope)
        globalOutcome { admission.run { store.logout(user, owner, b.serverName, login) } }
    }
}
