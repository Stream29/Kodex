package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogEvent
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.SubagentsQuery
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class RpcSubagentsSidebarTest {
    @Test
    fun equalNonceAfterReconnectStillRefreshesAndSubscriptionIsCold() = runTest {
        var subscriptions = 0
        var requested: Pair<AgentId, SubagentsQuery>? = null
        val environments = MutableStateFlow(emptyList<EnvironmentDescriptor>())
        val notifications = RpcReconnectNotifications(onFailure = { _, _ -> })
        val shared = resilientRpcFlow("Session catalog", {
            flow {
                if (++subscriptions == 1) {
                    emit(4L)
                    emit(5L)
                    throw BusinessCallException(BusinessCallFailure.Transient, "G87")
                }
                emit(5L)
                awaitCancellation()
            }
        }, notifications).shareCatalogRevisions(backgroundScope)
        val catalog = RpcSubagentsSidebar(
            list = { id, query -> requested = id to query; SubagentsSnapshot(emptyList(), null, hiddenIdleCount = 2) },
            revisions = shared,
            notifications = notifications,
            environments = environments,
        )
        val events = catalog.changes()
        assertEquals(0, subscriptions)
        assertEquals(
            (1L..3L).map { SubagentsCatalogEvent.Refresh(it) },
            events.take(3).toList(),
        )
        assertEquals(SubagentsCatalogEvent.Refresh(3L), catalog.changes().first())
        assertEquals(2, subscriptions)
        assertEquals(null, requested)
        assertSame(environments, catalog.observeEnvironments())
        val query = SubagentsQuery(includeCompleted = false, idleLimit = 45)
        val snapshot = catalog.listSubagents(AgentId(7), query)
        assertEquals(AgentId(7) to query, requested)
        assertEquals(2, snapshot.hiddenIdleCount)
    }
}
