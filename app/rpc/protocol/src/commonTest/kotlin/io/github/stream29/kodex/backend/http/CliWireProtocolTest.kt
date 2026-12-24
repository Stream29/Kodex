package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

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
        assertSse("terminal_result", """{"stdout":"{}\n","stderr":"warning\n","exit_code":27}""",
            CliStreamFrame.TerminalResult("{}\n", "warning\n", 27))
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

    private fun assertRequest(wire: String, request: CliInvocation) {
        assertEquals(request, CliWireProtocol.decodeRequest(wire.encodeToByteArray()))
        assertEquals(Json.parseToJsonElement(wire), Json.parseToJsonElement(CliWireProtocol.encodeRequest(request).decodeToString()))
    }

    private fun assertSse(event: String, data: String, frame: CliStreamFrame) {
        assertEquals(frame, CliWireProtocol.decodeSseEvent(event, data))
        assertJsonFrame(event, data, CliWireProtocol.encodeSseFrame(frame))
    }
}
