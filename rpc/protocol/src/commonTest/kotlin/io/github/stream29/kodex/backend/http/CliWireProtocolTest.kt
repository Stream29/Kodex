package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CliWireProtocolTest {
    @Test
    fun commandRoundTripsUtf8AndOptionalProcessDirectory() {
        assertRequest(
            """{"type":"command","args":["search","--file","中文🙂"],"cwd":"/work dir"}""",
            CliInvocation.Command(listOf("search", "--file", "中文🙂"), cwd = "/work dir"),
        )
        assertRequest("""{"type":"command","args":[]}""", CliInvocation.Command(emptyList()))
    }

    @Test
    fun resumesRoundTripWithOnlyTypedCursorData() {
        val cases = listOf(
            CliResumeCursor.TerminalFollow("ref", 25uL) to """{"type":"terminal_follow","terminal_id":"ref","offset":25}""",
            CliResumeCursor.OAuthAttempt("ref", CliOAuthResumeTarget.ProviderLogin("provider")) to
                """{"type":"oauth_attempt","attempt_ref":"ref","target":{"type":"provider_login","relogin_provider_id":"provider"}}""",
            CliResumeCursor.OAuthAttempt("ref", CliOAuthResumeTarget.McpLogin("docs")) to
                """{"type":"oauth_attempt","attempt_ref":"ref","target":{"type":"mcp_login","server_name":"docs"}}""",
            CliResumeCursor.OAuthAttempt("ref", CliOAuthResumeTarget.McpAdd("docs")) to
                """{"type":"oauth_attempt","attempt_ref":"ref","target":{"type":"mcp_add","server_name":"docs"}}""",
        )
        for ((cursor, wire) in cases) {
            assertRequest("""{"type":"resume","cursor":$wire}""", CliInvocation.Resume(cursor))
            assertSse("cursor", """{"cursor":$wire}""", CliStreamFrame.Cursor(cursor))
        }
        assertFailsWith<SerializationException> { CliWireProtocol.decodeSseEvent("terminal_output", """{"text":"","next_offset":-1}""") }
    }

    @Test
    fun rejectsLegacyMediaPayloadsAndNonControlFields() {
        val bodies = listOf(
            """{"type":"command","args":[],"tty":false}""",
            """{"type":"command","args":[],"stdin":""}""",
            """{"type":"command","args":[],"input_files":[]}""",
            """{"type":"command","args":[],"token":"token"}""",
            """{"type":"command","args":[],"agent_id":1}""",
            """{"type":"discover_dynamic_commands"}""",
            """{"type":"resume","resume_args":["agent","spawn"]}""",
            """{"type":"resume","cursor":{"type":"event_await","request":{}}}""",
        )
        for (body in bodies) {
            assertFailsWith<SerializationException> { CliWireProtocol.decodeRequest(body.encodeToByteArray()) }
        }
        assertFailsWith<SerializationException> { CliWireProtocol.decodeSseEvent("file_output", "{}") }
        assertFailsWith<SerializationException> { CliWireProtocol.decodeSseEvent("exit", "{}") }
    }

    @Test
    fun sseTextEscapesControlLinesAndReceiptsAreAtomic() {
        assertSse("stdout", """{"text":"中文\n🙂\nevent: exit"}""", CliStreamFrame.Stdout("中文\n🙂\nevent: exit"))
        assertSse("stderr", """{"text":"partial"}""", CliStreamFrame.Stderr("partial"))
        assertSse("terminal_output", """{"text":"界\n","next_offset":18446744073709551615}""",
            CliStreamFrame.TerminalOutput("界\n", ULong.MAX_VALUE))
        assertSse("terminal_result", """{"stdout":"{}\n","stderr":"warning\n","exit_code":27,"result_kind":"raw"}""",
            CliStreamFrame.TerminalResult("{}\n", "warning\n", 27, CliResultKind.Raw))
        assertSse("terminal_result", """{"stdout":"{\"ok\":true,\"result\":{}}\n","stderr":"","exit_code":0,"result_kind":"operation"}""",
            CliStreamFrame.TerminalResult("{\"ok\":true,\"result\":{}}\n", "", 0, CliResultKind.Operation))
        assertFailsWith<SerializationException> {
            CliWireProtocol.decodeSseEvent("terminal_result", """{"stdout":"","stderr":"","exit_code":0}""")
        }
        assertFailsWith<SerializationException> {
            CliWireProtocol.decodeSseEvent("terminal_result", """{"stdout":"","stderr":"","exit_code":0,"result_kind":"other"}""")
        }
        assertSse("exit", """{"code":2}""", CliStreamFrame.Exit(2))
    }

    @Test
    fun largeEscapedInlineArgumentFits() {
        val command = CliInvocation.Command(listOf("search", "--json", "\u0001".repeat(1024 * 1024)))
        assertEquals(command, CliWireProtocol.decodeRequest(CliWireProtocol.encodeRequest(command)))
    }

    @Test
    fun oversizedRequestBodyFailsOnIngress() {
        assertFailsWith<IllegalArgumentException> { CliWireProtocol.decodeRequest(ByteArray(CliWireProtocol.MaxRequestBytes + 1)) }
    }

    @Test
    fun wireLimitAppliesToEncodedArgumentsNotCharacterCount() {
        // Three UTF-8 bytes per character. The argument fits in characters but not on the wire.
        val argument = "界".repeat(CliWireProtocol.MaxRequestBytes / 3 + 1)
        assertFailsWith<IllegalArgumentException> {
            CliWireProtocol.encodeRequest(CliInvocation.Command(listOf(argument)))
        }
    }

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

    private fun assertRequest(wire: String, request: CliInvocation) {
        assertEquals(request, CliWireProtocol.decodeRequest(wire.encodeToByteArray()))
        assertEquals(Json.parseToJsonElement(wire), Json.parseToJsonElement(CliWireProtocol.encodeRequest(request).decodeToString()))
    }

    private fun assertSse(event: String, data: String, frame: CliStreamFrame) {
        assertEquals(frame, CliWireProtocol.decodeSseEvent(event, data))
        assertJsonFrame(event, data, CliWireProtocol.encodeSseFrame(frame))
    }
}
