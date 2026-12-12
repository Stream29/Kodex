package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogEvent
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogPort
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal class RpcSubagentsSidebar(
    private val list: suspend (AgentId) -> SubagentsSnapshot,
    private val nonce: () -> Flow<Long>,
    private val notifications: RpcReconnectNotifications,
) : SubagentsCatalogPort {
    override suspend fun read(agentId: AgentId): SubagentsSnapshot = try {
        list(agentId)
    } catch (failure: Exception) {
        if (failure.businessErrorCode == BusinessErrorCode.UNAUTHENTICATED) notifications.onAuthExpired(failure)
        throw failure
    }

    // RpcCatalogReads owns reconnection. An equal nonce after reconnect still refreshes the sidebar.
    override fun changes(): Flow<SubagentsCatalogEvent> = nonce().map { SubagentsCatalogEvent.Refresh }
}
