package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.LiveProjectionBindingLookup
import io.github.stream29.kodex.agentsession.postgres.readLiveProjectionBindings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxBatchSize
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.TenantId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Production PostgreSQL adapter implementing [LiveTurnPgBindingReader] for [LiveChangeReader] (§3.3).
 *
 * Delegates each bounded (`<= 128`) batch read directly to [PostgresDatabase.readLiveProjectionBindings]
 * in one primary `READ COMMITTED` query without reading or injecting `DurableAgentState`, preserving
 * U10 physical visibility and permission fences (`OwnerDeleting` and `InaccessibleOrUnknown` map to
 * [LivePgTurnLookup.OwnerDeletingOrUnavailable], never [LivePgTurnLookup.PhysicallyAbsent]).
 */
internal class PostgresLiveTurnBindings(
    private val database: PostgresDatabase,
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
    private val tenantId: TenantId? = null,
    private val action: AgentAction = AgentAction.Observe,
) : LiveTurnPgBindingReader {
    override suspend fun readTurnBindings(agentIds: Set<AgentId>): Map<AgentId, LivePgTurnLookup> {
        require(agentIds.size <= LiveDiscoveryMaxBatchSize) {
            "LiveTurnPgBindingReader batch size ${agentIds.size} exceeds max $LiveDiscoveryMaxBatchSize."
        }
        currentCoroutineContext().ensureActive()
        if (agentIds.isEmpty()) return emptyMap()
        val lookups = database.readLiveProjectionBindings(
            agentIds = agentIds,
            tenantId = tenantId,
            action = action,
            dispatcher = dispatcher,
        )
        return buildMap(lookups.size) {
            for ((agentId, lookup) in lookups) {
                put(
                    agentId,
                    when (lookup) {
                        is LiveProjectionBindingLookup.Visible -> LivePgTurnLookup.Present(
                            LivePgTurnFact(
                                identity = lookup.binding.identity,
                                committedTurn = lookup.binding.committedTurn,
                            ),
                        )
                        LiveProjectionBindingLookup.PhysicallyAbsent -> LivePgTurnLookup.PhysicallyAbsent
                        LiveProjectionBindingLookup.OwnerDeleting,
                        LiveProjectionBindingLookup.InaccessibleOrUnknown,
                        -> LivePgTurnLookup.OwnerDeletingOrUnavailable
                    },
                )
            }
        }
    }
}
