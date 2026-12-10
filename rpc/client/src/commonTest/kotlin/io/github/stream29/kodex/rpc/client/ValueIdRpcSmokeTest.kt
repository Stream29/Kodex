package io.github.stream29.kodex.rpc.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.backend.http.BusinessJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.assertEquals

@Serializable
private data class ValueIdPayload(
    val agentId: AgentId,
    val parentAgentId: AgentId?,
    val askId: AskId,
)

val valueIdRpcSmokeTest by testSuite {
    test("BusinessJson round-trips integer value IDs, including zero and nullable parent IDs") {
        val payloadSerializer = ValueIdPayload.serializer()
        for ((payload, json) in listOf(
            ValueIdPayload(AgentId(0), null, AskId(1)) to """{"agentId":0,"parentAgentId":null,"askId":1}""",
            ValueIdPayload(AgentId(12), AgentId(0), AskId(3)) to """{"agentId":12,"parentAgentId":0,"askId":3}""",
        )) {
            assertEquals(json, BusinessJson.encode(payloadSerializer, payload))
            assertEquals(payload, BusinessJson.decode(payloadSerializer, json))
        }

        assertEquals("0", BusinessJson.encode(AgentId.serializer(), AgentId(0)))
        assertEquals(AgentId(0), BusinessJson.decode(AgentId.serializer(), "0"))
        assertEquals("3", BusinessJson.encode(AskId.serializer(), AskId(3)))
        assertEquals(AskId(3), BusinessJson.decode(AskId.serializer(), "3"))

        val agentIds = listOf(AgentId(0), AgentId(9))
        val listSerializer = ListSerializer(AgentId.serializer())
        assertEquals("[0,9]", BusinessJson.encode(listSerializer, agentIds))
        assertEquals(agentIds, BusinessJson.decode(listSerializer, "[0,9]"))
    }
}
