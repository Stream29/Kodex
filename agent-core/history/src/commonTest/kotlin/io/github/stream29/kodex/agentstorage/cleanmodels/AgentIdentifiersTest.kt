package io.github.stream29.kodex.agentstorage.cleanmodels

import de.infix.testBalloon.framework.core.testSuite
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

@Serializable
private data class IdentifierEnvelope(
    val agentId: AgentId,
    val parentAgentId: AgentId? = null,
    val askId: AskId,
    val optionalAskId: AskId? = null,
)

val agentIdentifiersTest by testSuite {
    test("AgentId and AskId allow zero, reject negative values, and order naturally") {
        assertEquals(0, AgentId(0).value)
        assertEquals("0", AgentId(0).toString())
        assertEquals(0L, AskId(0).value)
        assertEquals(Long.MAX_VALUE, AskId(Long.MAX_VALUE).value)
        assertEquals("0", AskId(0).toString())
        assertFailsWith<IllegalArgumentException> { AgentId(-1) }
        assertFailsWith<IllegalArgumentException> { AskId(-1) }
        assertEquals(listOf(AgentId(0), AgentId(2), AgentId(10)), listOf(AgentId(10), AgentId(0), AgentId(2)).sorted())
        assertEquals(
            listOf(AskId(0), AskId(1), AskId(2_147_483_648L), AskId(Long.MAX_VALUE)),
            listOf(AskId(Long.MAX_VALUE), AskId(0), AskId(2_147_483_648L), AskId(1)).sorted(),
        )
    }

    test("Storage JSON uses bare integers for AgentId and AskId including zero and nullables") {
        assertEquals("0", Json.encodeToString(AgentId.serializer(), AgentId(0)))
        assertEquals(AgentId(0), Json.decodeFromString(AgentId.serializer(), "0"))
        assertEquals("7", Json.encodeToString(AskId.serializer(), AskId(7)))
        assertEquals(AskId(7), Json.decodeFromString(AskId.serializer(), "7"))
        assertEquals("9223372036854775807", Json.encodeToString(AskId.serializer(), AskId(Long.MAX_VALUE)))
        assertEquals(AskId(Long.MAX_VALUE), Json.decodeFromString(AskId.serializer(), "9223372036854775807"))
        assertFailsWith<IllegalArgumentException> { Json.decodeFromString(AgentId.serializer(), "-1") }
        assertFailsWith<IllegalArgumentException> { Json.decodeFromString(AskId.serializer(), "-2") }

        val envelope = IdentifierEnvelope(agentId = AgentId(0), parentAgentId = null, askId = AskId(1), optionalAskId = null)
        val encoded = Json.encodeToString(IdentifierEnvelope.serializer(), envelope)
        assertEquals("""{"agentId":0,"askId":1}""", encoded)
        val decoded = Json.decodeFromString(IdentifierEnvelope.serializer(), encoded)
        assertEquals(envelope, decoded)
        assertNull(decoded.parentAgentId)
        assertNull(decoded.optionalAskId)
    }
}
