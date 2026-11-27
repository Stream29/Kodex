package io.github.stream29.kodex.rpc.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.rpc.annotations.Rpc
import kotlinx.rpc.registerService
import kotlinx.rpc.withService
import kotlinx.serialization.Serializable
import kotlin.test.assertEquals

@Serializable
private data class ValueIdRpcReply(
    val agentId: AgentId,
    val parentAgentId: AgentId?,
    val askId: AskId,
)

@Rpc
private interface ValueIdSmokeRpc {
    suspend fun echo(agentId: AgentId, parentAgentId: AgentId?, askId: AskId): ValueIdRpcReply
    fun stream(agentId: AgentId): Flow<AgentId>
}

val valueIdRpcSmokeTest by testSuite {
    test("kotlinx-rpc round-trips AgentId and AskId parameters, nullables, DTOs, and Flows") {
        withInMemoryRpc(
            registerServices = {
                registerService<ValueIdSmokeRpc> {
                    object : ValueIdSmokeRpc {
                        override suspend fun echo(agentId: AgentId, parentAgentId: AgentId?, askId: AskId): ValueIdRpcReply =
                            ValueIdRpcReply(agentId, parentAgentId, askId)

                        override fun stream(agentId: AgentId): Flow<AgentId> =
                            flowOf(AgentId(0), agentId)
                    }
                }
            },
        ) { client ->
            val rpc = client.withService<ValueIdSmokeRpc>()
            assertEquals(
                ValueIdRpcReply(AgentId(0), null, AskId(1)),
                rpc.echo(AgentId(0), null, AskId(1)),
            )
            assertEquals(
                ValueIdRpcReply(AgentId(12), AgentId(0), AskId(3)),
                rpc.echo(AgentId(12), AgentId(0), AskId(3)),
            )
            assertEquals(
                listOf(AgentId(0), AgentId(9)),
                rpc.stream(AgentId(9)).toList(),
            )
        }
    }
}
