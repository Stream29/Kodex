package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogEvent
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogPort
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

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

    override fun changes(): Flow<SubagentsCatalogEvent> = resilientRpcFlow("Subagents", {
        flow {
            try {
                // G87 is the catalog's signal, not an Agent history revision. Deduplicate only
                // within an attempt so reconnect still refreshes an equal catalog snapshot.
                nonce().distinctUntilChanged().collect { emit(SubagentsCatalogEvent.Refresh) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                emit(SubagentsCatalogEvent.Disconnected)
                throw failure
            }
            emit(SubagentsCatalogEvent.Disconnected)
        }
    }, notifications)
}
