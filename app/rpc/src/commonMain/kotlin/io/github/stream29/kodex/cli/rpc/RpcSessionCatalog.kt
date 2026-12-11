package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.shareIn

internal class RpcCatalogReads(
    scope: CoroutineScope,
    private val global: GlobalBusiness,
    override val environments: StateFlow<List<EnvironmentDescriptor>>,
    notifications: RpcReconnectNotifications = RpcReconnectNotifications(),
    acpClients: StateFlow<List<AcpClientConfig>>? = null,
) : SessionGroupReads {
    override val acpClientNames = acpClients?.projectState { clients ->
        clients.filter { it.name.isNotBlank() }.associate { it.id to it.name }
    }

    // Stream values are signals, not version comparisons. Reconnection can repeat the last value.
    private val changes = resilientRpcFlow("Session catalog", global::unifiedSessionCatalogNonce, notifications)
        .shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    override fun unifiedSessionCatalogNonce() = changes
    override suspend fun listSessionGroups() = global.listSessionGroupHeads()
    override suspend fun listSessionsInGroup(query: UnifiedSessionGroupQuery) = global.listUnifiedSessionsInGroup(query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = global.listTaskSessions(query)
}
