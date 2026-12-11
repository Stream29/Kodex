package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.application.contract.SubagentsCatalogEvent
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class RpcSubagentsSidebarTest {
    @Test
    fun equalNonceAfterReconnectStillRefreshesAndSubscriptionIsCold() = runTest {
        var subscriptions = 0
        var requested: AgentId? = null
        val catalog = RpcSubagentsSidebar(
            list = { id -> requested = id; SubagentsSnapshot(emptyList(), null) },
            nonce = {
                flow {
                    if (++subscriptions == 1) {
                        emit(4L)
                        emit(4L)
                        emit(5L)
                        error("disconnected")
                    }
                    emit(5L)
                    awaitCancellation()
                }
            },
            notifications = RpcReconnectNotifications(onFailure = { _, _ -> }),
        )
        val events = catalog.changes()
        assertEquals(0, subscriptions)
        assertEquals(
            listOf(SubagentsCatalogEvent.Refresh, SubagentsCatalogEvent.Refresh, SubagentsCatalogEvent.Disconnected,
                SubagentsCatalogEvent.Refresh),
            events.take(4).toList(),
        )
        assertEquals(2, subscriptions)
        assertEquals(null, requested)
        catalog.read(AgentId(7))
        assertEquals(AgentId(7), requested)
    }
}
