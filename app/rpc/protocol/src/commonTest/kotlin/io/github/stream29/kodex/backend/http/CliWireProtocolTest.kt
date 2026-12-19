package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerializationException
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
            CliResumeCursor.EventAwait(9_007_199_254_740_993L, Long.MAX_VALUE) to
                """{"type":"event_await","await_id":9007199254740993,"attach_version":9223372036854775807}""",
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
        val cursor = CliResumeCursor.EventAwait(1, 0)
        assertSse("cursor", """{"cursor":{"type":"event_await","await_id":1,"attach_version":0}}""",
            CliStreamFrame.Cursor(cursor))
        assertFailsWith<IllegalArgumentException> { CliResumeCursor.EventAwait(0, 0) }
        assertFailsWith<IllegalArgumentException> { CliResumeCursor.EventAwait(1, -1) }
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
    fun largeEscapedInlineArgumentFitsAndSseHasIndependentCapacity() {
        val command = CliInvocation.Command(listOf("search", "--json", "\u0001".repeat(1024 * 1024)))
        assertEquals(command, CliWireProtocol.decodeRequest(CliWireProtocol.encodeRequest(command)))
        kotlin.test.assertTrue(CliWireProtocol.MaxSseFrameBytes >= 4 * 1024 * 1024)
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
    fun routeAndPrincipalPolicyAreUnchanged() {
        assertEquals("POST", CliWireProtocol.Method)
        assertEquals("/cli", CliWireProtocol.Path)
        assertEquals("X-Kodex-Cli-Exit-Code", CliWireProtocol.ExitCodeHeader)
        assertEquals("KODEX_AGENT_ID", CliWireProtocol.AgentIdHeader)
        assertEquals("KODEX_INVOCATION_ID", CliWireProtocol.InvocationIdHeader)
        assertEquals(CliAuthPolicy.UseControlledHeaders, CliAuthPrincipal.OperatorBearer.policy)
        assertEquals(CliAuthPolicy.OverrideWithVerifiedIdentityHost, CliAuthPrincipal.AgentCli.policy)
        assertEquals(403, CliAuthPrincipal.OperatorCookie.policy.rejectionStatus)
        assertEquals(403, CliAuthPrincipal.EnvironmentAgent.policy.rejectionStatus)
    }

    private fun assertRequest(wire: String, request: CliInvocation) {
        assertEquals(request, CliWireProtocol.decodeRequest(wire.encodeToByteArray()))
        assertEquals(wire, CliWireProtocol.encodeRequest(request).decodeToString())
    }

    private fun assertSse(event: String, data: String, frame: CliStreamFrame) {
        assertEquals(frame, CliWireProtocol.decodeSseEvent(event, data))
        assertEquals("event: $event\ndata: $data\n\n", CliWireProtocol.encodeSseFrame(frame))
    }
}
