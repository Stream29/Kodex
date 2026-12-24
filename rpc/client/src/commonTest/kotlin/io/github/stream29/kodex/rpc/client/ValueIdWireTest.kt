package io.github.stream29.kodex.rpc.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessWireException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Serializable
private data class ValueIdPayload(
    val agentId: AgentId,
    val parentAgentId: AgentId?,
    val askId: AskId,
)

val valueIdWireTest by testSuite {
    test("BusinessJson round-trips numeric AgentIds and decimal string AskIds") {
        val payloadSerializer = ValueIdPayload.serializer()
        for ((payload, json) in listOf(
            ValueIdPayload(AgentId(0), null, AskId(1)) to """{"agentId":0,"parentAgentId":null,"askId":"1"}""",
            ValueIdPayload(AgentId(12), AgentId(0), AskId(3)) to """{"agentId":12,"parentAgentId":0,"askId":"3"}""",
        )) {
            assertEquals(
                Json.parseToJsonElement(json),
                Json.parseToJsonElement(BusinessJson.encode(payloadSerializer, payload)),
            )
            assertEquals(payload, BusinessJson.decode(payloadSerializer, json))
        }

        assertEquals("0", BusinessJson.encode(AgentId.serializer(), AgentId(0)))
        assertEquals(AgentId(0), BusinessJson.decode(AgentId.serializer(), "0"))

        val agentIds = listOf(AgentId(0), AgentId(9))
        val listSerializer = ListSerializer(AgentId.serializer())
        assertEquals(
            Json.parseToJsonElement("[0,9]"),
            Json.parseToJsonElement(BusinessJson.encode(listSerializer, agentIds)),
        )
        assertEquals(agentIds, BusinessJson.decode(listSerializer, "[0,9]"))
    }

    test("AskId requires a non-negative 64-bit decimal string") {
        val serializer = AskId.serializer()
        for (value in listOf(0L, 3L, 2_147_483_648L, Long.MAX_VALUE)) {
            val json = "\"$value\""
            assertEquals(json, BusinessJson.encode(serializer, AskId(value)))
            assertEquals(AskId(value), BusinessJson.decode(serializer, json))
        }
        for (invalid in listOf("3", "\"-1\"", "\"9223372036854775808\"")) {
            assertFailsWith<BusinessWireException> { BusinessJson.decode(serializer, invalid) }
        }
    }
}
