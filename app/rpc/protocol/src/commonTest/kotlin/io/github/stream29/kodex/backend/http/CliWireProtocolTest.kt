package io.github.stream29.kodex.backend.http

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CliWireProtocolTest {
    @Test
    fun requestRoundTripsArgvTtyStdinAndOrderedImageBytes() {
        val request = CliRequest(
            args = listOf("image", "-i", "ref.png", "-i", "ref.png", "-p", "画图"),
            tty = true,
            stdin = "中文\n🙂",
            inputFiles = listOf(CliInputFile("AP8="), CliInputFile("AQ==")),
        )
        val wire = """{"args":["image","-i","ref.png","-i","ref.png","-p","画图"],"tty":true,"stdin":"中文\n🙂","input_files":[{"data_base64":"AP8="},{"data_base64":"AQ=="}]}"""

        assertEquals(request, CliWireProtocol.decodeRequest(wire.encodeToByteArray()))
        assertEquals(wire, CliWireProtocol.encodeRequest(request).decodeToString())
        assertContentEquals(byteArrayOf(0, -1), Base64.decode(request.inputFiles[0].dataBase64))
        assertContentEquals(byteArrayOf(1), Base64.decode(request.inputFiles[1].dataBase64))
    }

    @Test
    fun emptyArgvIsHelpAndOptionalFieldsMayBeOmitted() {
        val wire = """{"args":[],"tty":false}"""
        val request = CliRequest(args = emptyList(), tty = false)
        assertEquals(request, CliWireProtocol.decodeRequest(wire.encodeToByteArray()))
        assertEquals(wire, CliWireProtocol.encodeRequest(request).decodeToString())
    }

    @Test
    fun bodyDoesNotAcceptContextEnvOrCredentialFields() {
        for (field in listOf("agentId", "invocationId", "env", "auth.yml", "token")) {
            assertFailsWith<SerializationException>(field) {
                CliWireProtocol.decodeRequest("""{"args":[],"tty":false,"$field":"unexpected"}""".encodeToByteArray())
            }
        }
    }

    @Test
    fun stdoutFramePreservesUtf8AndEscapesSseControlLines() {
        val frame = CliStreamFrame.Stdout("中🙂\nevent: exit\r\n")
        assertSseRoundTrip("stdout", """{"text":"中🙂\nevent: exit\r\n"}""", frame)
    }

    @Test
    fun stderrFramePreservesPartialLines() {
        val frame = CliStreamFrame.Stderr("Open https://example.test/device: ")
        assertSseRoundTrip("stderr", """{"text":"Open https://example.test/device: "}""", frame)
    }

    @Test
    fun fileOutputFramePreservesSuggestedNameMediaTypeAndBytes() {
        val frame = CliStreamFrame.FileOutput("result.png", "image/png", "AP8=")
        val data = """{"suggested_file_name":"result.png","media_type":"image/png","data_base64":"AP8="}"""
        assertSseRoundTrip("file_output", data, frame)
        val decoded = CliWireProtocol.decodeSseEvent("file_output", data) as CliStreamFrame.FileOutput
        assertContentEquals(byteArrayOf(0, -1), Base64.decode(decoded.dataBase64))
    }

    @Test
    fun reconnectFramePreservesServerArgvAndOptionalRemainingBudget() {
        assertSseRoundTrip(
            "reconnect",
            """{"resume_args":["event","await","--resume-group","group-7"],"remaining_ms":1250}""",
            CliStreamFrame.Reconnect(listOf("event", "await", "--resume-group", "group-7"), 1250),
        )
        assertSseRoundTrip(
            "reconnect",
            """{"resume_args":["terminal","read","--follow","--offset","4096","term-ref"],"remaining_ms":null}""",
            CliStreamFrame.Reconnect(listOf("terminal", "read", "--follow", "--offset", "4096", "term-ref"), null),
        )
        assertSseRoundTrip(
            "reconnect",
            """{"resume_args":["ask","wait","--agent","42","--ask","ask-7"],"remaining_ms":0}""",
            CliStreamFrame.Reconnect(listOf("ask", "wait", "--agent", "42", "--ask", "ask-7"), 0),
        )
    }

    @Test
    fun reconnectRejectsEmptyArgvAndNegativeBudgets() {
        assertFailsWith<IllegalArgumentException> {
            CliWireProtocol.decodeSseEvent("reconnect", """{"resume_args":[],"remaining_ms":null}""")
        }
        assertFailsWith<IllegalArgumentException> {
            CliWireProtocol.decodeSseEvent("reconnect", """{"resume_args":["event","await"],"remaining_ms":-1}""")
        }
    }

    @Test
    fun exitFramePreservesSuccessAndNonzeroStatus() {
        assertSseRoundTrip("exit", """{"code":0}""", CliStreamFrame.Exit(0))
        assertSseRoundTrip("exit", """{"code":23}""", CliStreamFrame.Exit(23))
    }

    @Test
    fun sseRejectsUnknownEventsAndMissingExitCode() {
        assertFailsWith<SerializationException> { CliWireProtocol.decodeSseEvent("finished", """{"code":0}""") }
        assertFailsWith<SerializationException> { CliWireProtocol.decodeSseEvent("exit", "{}") }
    }

    @Test
    fun stdinLimitCountsUtf8BytesAndAppliesToEncodeAndDecode() {
        val exact = "🙂".repeat(CliWireProtocol.MaxStdinBytes / 4)
        val request = CliRequest(args = listOf("agent", "sql", "--stdin"), tty = false, stdin = exact)
        assertEquals(request, CliWireProtocol.decodeRequest(CliWireProtocol.encodeRequest(request)))

        val oversized = request.copy(stdin = "$exact!")
        assertFailsWith<IllegalArgumentException> { CliWireProtocol.encodeRequest(oversized) }
        val inbound = Json.encodeToString(CliRequest.serializer(), oversized).encodeToByteArray()
        assertFailsWith<IllegalArgumentException> { CliWireProtocol.decodeRequest(inbound) }
    }

    @Test
    fun inputFileCountLimitIsInclusive() {
        val files = List(CliWireProtocol.MaxInputFiles) { CliInputFile("AQ==") }
        val request = CliRequest(args = listOf("image"), tty = false, inputFiles = files)
        CliWireProtocol.validateRequest(request)
        assertFailsWith<IllegalArgumentException> {
            CliWireProtocol.validateRequest(request.copy(inputFiles = files + CliInputFile("AQ==")))
        }
    }

    @Test
    fun inputFileSizeLimitIsAggregateAndInclusive() {
        val half = CliInputFile("A".repeat(CliWireProtocol.MaxInputFilesBase64Bytes / 2))
        val request = CliRequest(args = listOf("image"), tty = false, inputFiles = listOf(half, half))
        CliWireProtocol.validateRequest(request)
        assertFailsWith<IllegalArgumentException> {
            CliWireProtocol.validateRequest(request.copy(inputFiles = request.inputFiles + CliInputFile("AQ==")))
        }
    }

    @Test
    fun fileOutputSizeLimitIsInclusive() {
        val exact = "A".repeat(CliWireProtocol.MaxFileOutputBase64Bytes)
        assertEquals(exact, CliStreamFrame.FileOutput("out.png", "image/png", exact).dataBase64)
        assertFailsWith<IllegalArgumentException> {
            CliStreamFrame.FileOutput("out.png", "image/png", exact + "AAAA")
        }
    }

    @Test
    fun filesRejectMalformedOrNoncanonicalBase64() {
        for (invalid in listOf("AQ", "AR==", "AP9=", "__8=", "A A=", "A===")) {
            val request = CliRequest(args = listOf("image"), tty = false, inputFiles = listOf(CliInputFile(invalid)))
            assertFailsWith<IllegalArgumentException>(invalid) { CliWireProtocol.validateRequest(request) }
            assertFailsWith<IllegalArgumentException>(invalid) {
                CliWireProtocol.decodeSseEvent(
                    "file_output",
                    """{"suggested_file_name":"out.png","media_type":"image/png","data_base64":"$invalid"}""",
                )
            }
        }
    }

    @Test
    fun requestBodyLimitAppliesBeforeDecodingAndOnEncode() {
        val prefix = """{"args":["""".encodeToByteArray()
        val suffix = """"],"tty":false}""".encodeToByteArray()
        val exact = ByteArray(CliWireProtocol.MaxRequestBytes) { 'a'.code.toByte() }
        prefix.copyInto(exact)
        suffix.copyInto(exact, destinationOffset = exact.size - suffix.size)
        val request = CliWireProtocol.decodeRequest(exact)
        assertEquals(exact.size - prefix.size - suffix.size, request.args.single().length)

        assertFailsWith<IllegalArgumentException> { CliWireProtocol.decodeRequest(exact.copyOf(exact.size + 1)) }
        val oversized = request.copy(args = listOf(request.args.single() + "a"))
        assertFailsWith<IllegalArgumentException> { CliWireProtocol.encodeRequest(oversized) }
    }

    @Test
    fun transportAndAuthPolicyConstantsMatchPostCli() {
        assertEquals("POST", CliWireProtocol.Method)
        assertEquals("/cli", CliWireProtocol.Path)
        assertEquals("application/json", CliWireProtocol.RequestContentType)
        assertEquals("text/plain; charset=utf-8", CliWireProtocol.TextContentType)
        assertEquals("text/event-stream; charset=utf-8", CliWireProtocol.SseContentType)
        assertEquals("X-Kodex-Cli-Exit-Code", CliWireProtocol.ExitCodeHeader)
        assertEquals("KODEX_AGENT_ID", CliWireProtocol.AgentIdHeader)
        assertEquals("KODEX_INVOCATION_ID", CliWireProtocol.InvocationIdHeader)
        assertEquals(
            setOf(CliAuthPrincipal.OperatorBearer, CliAuthPrincipal.AgentCli),
            CliAuthPrincipal.entries.filter { it.policy.rejectionStatus == null }.toSet(),
        )
        assertEquals(CliAuthPolicy.UseControlledHeaders, CliAuthPrincipal.OperatorBearer.policy)
        assertEquals(CliAuthPolicy.OverrideWithVerifiedIdentityHost, CliAuthPrincipal.AgentCli.policy)
        assertEquals(403, CliAuthPrincipal.OperatorCookie.policy.rejectionStatus)
        assertEquals(403, CliAuthPrincipal.EnvironmentAgent.policy.rejectionStatus)
    }

    private fun assertSseRoundTrip(event: String, data: String, frame: CliStreamFrame) {
        assertEquals("event: $event\ndata: $data\n\n", CliWireProtocol.encodeSseFrame(frame))
        assertEquals(frame, CliWireProtocol.decodeSseEvent(event, data))
        val serializer = CliStreamFrame.serializer()
        val json = Json.encodeToString(serializer, frame)
        assertEquals("""{"type":"$event",${data.drop(1)}""", json)
        assertEquals(frame, Json.decodeFromString(serializer, json))
    }
}
