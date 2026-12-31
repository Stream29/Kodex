package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CliWireProtocolTest {
    @Test
    fun operationEnvelopeRoundTripsAndRejectsInvalidCombinations() {
        val success = CliOperationEnvelope.Success(buildJsonObject { put("items", kotlinx.serialization.json.JsonArray(emptyList())) })
        val successWire = CliOperationEnvelope.encode(success)
        assertEquals("""{"ok":true,"result":{"items":[]}}""", successWire)
        assertTrue(CliOperationEnvelope.validateHttpReceipt(200, 0, successWire).ok)
        assertTrue(CliOperationEnvelope.validateHttpReceipt(202, 0, successWire + "\n").ok)
        assertEquals(success, CliOperationEnvelope.validateOperationTerminalResult(0, successWire + "\n", ""))

        val failure = CliOperationEnvelope.Failure(
            CliOperationFailure(
                code = "already_answered",
                message = "Question already answered.",
                phase = "answer",
                outcome = CliOperationOutcome.Rejected,
                agentId = 7,
                rootAgentId = 3,
                details = listOf(CliOperationErrorDetail("mcp_oauth", buildJsonObject { put("saved", true) })),
            ),
        )
        val failureWire = CliOperationEnvelope.encode(failure)
        assertEquals(failure, CliOperationEnvelope.decode(failureWire))
        assertFalse(CliOperationEnvelope.validateHttpReceipt(409, 1, failureWire).ok)
        assertFalse(CliOperationEnvelope.validateHttpReceipt(503, 1, failureWire).ok)
        assertFalse(CliOperationEnvelope.validateOperationTerminalResult(1, failureWire, "").ok)
        assertEquals(
            """{"ok":false,"error":{"code":"x","message":"m","phase":"p","outcome":"unknown"}}""",
            CliOperationEnvelope.encode(
                CliOperationEnvelope.Failure(CliOperationFailure("x", "m", "p", CliOperationOutcome.Unknown)),
            ),
        )

        val invalidEnvelopes = listOf(
            """{"ok":true,"result":{},"error":null}""",
            """{"ok":false,"error":{"code":"x","message":"m","phase":"p","outcome":"failed"},"result":null}""",
            """{"ok":true,"result":{},"result":{}}""",
            """{"ok":false,"error":{"code":"x","message":"m","phase":"p","outcome":"failed","agent_id":null}}""",
            """{"ok":false,"error":{"code":"x","message":"m","phase":"p","outcome":"failed","agent_id":01}}""",
            """{"ok":false,"error":{"code":"x","message":"m","phase":"p","outcome":"failed","details":[]}}""",
            """{"ok":true,"result":[]}""",
            """{"ok":true,"result":{}} trailing""",
        )
        for (wire in invalidEnvelopes) {
            assertFailsWith<SerializationException>(wire) { CliOperationEnvelope.decode(wire) }
        }
        assertFailsWith<SerializationException> { CliOperationEnvelope.validateReceipt(1, successWire) }
        assertFailsWith<SerializationException> { CliOperationEnvelope.validateReceipt(0, failureWire) }
        assertFailsWith<SerializationException> { CliOperationEnvelope.validateHttpReceipt(400, 0, successWire) }
        assertFailsWith<SerializationException> { CliOperationEnvelope.validateHttpReceipt(302, 1, failureWire) }
        assertFailsWith<SerializationException> { CliOperationEnvelope.validateOperationTerminalResult(0, successWire, "warn\n") }
    }
}
