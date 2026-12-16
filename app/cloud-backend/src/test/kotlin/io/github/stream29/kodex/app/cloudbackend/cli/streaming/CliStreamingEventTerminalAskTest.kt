@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.app.cloudbackend.TestBusinessProtocolVersion
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.cloudbackend.AgentCliCredentialRegistry
import io.github.stream29.kodex.app.cloudbackend.CloudBackendServerConfig
import io.github.stream29.kodex.app.cloudbackend.CloudBusinessAuthentication
import io.github.stream29.kodex.app.cloudbackend.DeviceTokenRecord
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.FakeCliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.createCliCoreEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.app.cloudbackend.cli.core.operatorContext
import io.github.stream29.kodex.app.cloudbackend.installCloudSessionCredentials
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.app.cloudbackend.resolveOptionalSessionPrincipal
import io.github.stream29.kodex.app.cloudbackend.terminalTestFrame
import io.github.stream29.kodex.app.cloudbackend.validateTransportConfig
import io.github.stream29.kodex.app.cloudbackend.withIsolatedRedisNamespaces
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

val cliStreamingEventTerminalAskTest by testSuite(compartment = { TestCompartment.RealTime }) {

    test("terminal read --follow renders T08 head/tail omittedBytes gaps, aligns UTF-8 around gaps, and handles errors and non-follow coexistence") {
        val ref = FakeCliCoreBackend.SampleTerminalRef
        val rune = "界".encodeToByteArray()

        // Direct unit test of renderUtf8SafeTerminalSlice with unaligned UTF-8 at head end, tail start, and tail end
        val headBytes = "AB".encodeToByteArray() + byteArrayOf(rune[0]) // trailing 1 byte of 3-byte rune
        val tailBytes = byteArrayOf(rune[2]) + "CD".encodeToByteArray() + byteArrayOf(rune[0], rune[1]) // leading continuation + trailing incomplete
        val slice = StdoutSlice(
            head = headBytes,
            tail = tailBytes,
            omittedByteCount = 100uL,
            offset = 0uL,
            nextOffset = (headBytes.size + 100 + tailBytes.size).toULong(),
            totalByteCount = (headBytes.size + 100 + tailBytes.size).toULong(),
        )
        val renderedRunning = renderUtf8SafeTerminalSlice(slice, terminalRunning = true)
        assertEquals(0uL, renderedRunning.offset)
        assertEquals(102uL, renderedRunning.omittedByteCount) // 100 + 1 (head tail-trim) + 1 (tail lead-skip)
        assertEquals("AB\n... 102 bytes omitted ...\nCD", renderedRunning.text)
        assertFalse('\uFFFD' in renderedRunning.text)
        // Byte conservation: nextOffset holds back the 2 incomplete trailing bytes while running
        assertEquals(slice.nextOffset - 2uL, renderedRunning.nextOffset)

        // Once terminal has exited, incomplete final bytes do not stall draining
        val renderedExited = renderUtf8SafeTerminalSlice(slice, terminalRunning = false)
        assertEquals(slice.nextOffset, renderedExited.nextOffset)

        val retained = StdoutSlice("0123456789".encodeToByteArray(), "abcdefghij".encodeToByteArray(), 40uL, 0uL, 60uL, 60uL)

        val engine = createCliCoreEngine(FakeCliCoreBackend()) {
            registerCliTerminalFollowCommand(stubTerminalFollow(5.seconds, 60uL) { _, _ ->
                EnvironmentTerminalOutputFrame(ref, TerminalLifecycle.Exited(0), retained)
            })
        }

        val followRes = assertIs<CliResult.Stream>(
            engine.execute(operatorContext(listOf("terminal", "read", "--follow", ref.value))),
        )
        val followFrames = withTimeout(5.seconds) { followRes.frames.toList() }
        val emitted = followFrames.filterIsInstance<CliStreamFrame.Stdout>()
            .map { Json.decodeFromString(CliTerminalFollowLine.serializer(), it.text) }
        val text = emitted.joinToString("") { it.text }
        assertContains(text, "0123456789")
        assertContains(text, "40 bytes omitted")
        assertContains(text, "abcdefghij")
        assertEquals(60uL, emitted.last().nextOffset)
        assertEquals(CliStreamFrame.Exit(0), followFrames.last())

        // Non-follow `terminal read` still returns CliResult.Text (T17a untouched)
        val nonFollow = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "read", ref.value, "--offset", "0", "--limit", "16"))),
        )
        assertEquals(0, nonFollow.exitCode)

        // Reject --limit with --follow (exit 2), out-of-range offset (OFFSET_OUT_OF_RANGE), unknown ref (SHELL_NOT_REGISTERED)
        val limitConflict = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "read", "--follow", "--limit", "10", ref.value))),
        )
        assertEquals(2, limitConflict.exitCode)

        val outOfRange = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "read", "--follow", "--offset", "9999", ref.value))),
        )
        assertEquals(1, outOfRange.exitCode)
        assertContains(outOfRange.body, "OFFSET_OUT_OF_RANGE")

        val unknownRef = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("terminal", "read", "--follow", "AAAAAAAAAAAAAAAAAAAAAQ"))),
        )
        assertEquals(1, unknownRef.exitCode)
        assertContains(unknownRef.body, "SHELL_NOT_REGISTERED")
    }
}

val cliTerminalFollowHttpTest by testSuite(compartment = { TestCompartment.RealTime }) {
    fun verifyResume(registry: AgentCliCredentialRegistry) {
        val coreFake = FakeCliCoreBackend()
        val clock = Clock.System
        val terminalRef = FakeCliCoreBackend.SampleTerminalRef
        val engine = createCliCoreEngine(coreFake) {
            registerCliTerminalFollowCommand(stubTerminalFollow(100.milliseconds, 14uL) { ref, offset ->
                if (offset == 0uL) terminalTestFrame(ref, TerminalLifecycle.Running, "line-1\n")
                else terminalTestFrame(ref, TerminalLifecycle.Exited(0), "line-2\n", offset)
            })
        }

        val config = CloudBackendServerConfig(insecureHttp = true, publicBaseUrl = "http://localhost")
        val operator = DeviceTokenRecord("op-1", "Operator", createdAt = clock.now())
        val auth = CloudBusinessAuthentication(
            protocolVersion = TestBusinessProtocolVersion,
            config = config,
            proxies = validateTransportConfig(config),
            agentCli = registry,
            resolvePrincipal = { call ->
                call.resolveOptionalSessionPrincipal(
                    registry,
                    verifyDevice = { token -> if (token == "operator") operator else null },
                    verifyBrowser = { null },
                )
            },
            isBrowserActive = { false },
            isTokenActive = { it == operator.tokenId },
            isLiveHost = { false },
        )

        testApplication {
            application {
                installCloudSessionCredentials(config)
                routing {
                    installCloudCliRoute(auth, engine, TestBusinessProtocolVersion)
                }
            }

            suspend fun postSseInvocation(invocation: CliInvocation): List<CliStreamFrame> {
                val resp = client.post(CliWireProtocol.Path) {
                    header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                    header(HttpHeaders.Authorization, "Bearer operator")
                    contentType(ContentType.Application.Json)
                    setBody(CliWireProtocol.encodeRequest(invocation))
                }
                assertEquals(HttpStatusCode.OK, resp.status)
                assertEquals("no-store", resp.headers[HttpHeaders.CacheControl])
                assertTrue(resp.contentType()?.withoutParameters()?.match(ContentType.Text.EventStream) == true)
                return parseSseFrames(resp.bodyAsText())
            }

            suspend fun postSse(args: List<String>, stdin: String? = null) =
                postSseInvocation(CliInvocation.Command(args, tty = false, stdin = stdin))

            val termFrames1 = postSse(listOf("terminal", "read", "--follow", terminalRef.value))
            val termReconnect = assertIs<CliStreamFrame.Reconnect>(termFrames1.last())
            assertEquals(CliResumeCursor.TerminalFollow(FakeCliCoreBackend.SampleTerminalRef.value, 7uL), termReconnect.cursor)
            val termFrames2 = postSseInvocation(CliInvocation.Resume(termReconnect.cursor))
            assertEquals(CliStreamFrame.Exit(0), termFrames2.last())
            val secondChunk = Json.decodeFromString(
                CliTerminalFollowLine.serializer(),
                assertIs<CliStreamFrame.Stdout>(termFrames2.first()).text,
            )
            assertEquals("line-2\n", secondChunk.text)
            assertEquals(14uL, secondChunk.nextOffset)
        }
    }

    test("POST /cli SSE terminal follow resumes at its byte cursor") {
        withIsolatedRedisNamespaces(prefix = "cli-follow") { redis, ns ->
            verifyResume(AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, ns.leaseId))
        }
    }
}

private fun stubTerminalFollow(
    limit: Duration,
    totalBytes: ULong,
    frame: (EnvironmentTerminalRef, ULong) -> EnvironmentTerminalOutputFrame,
): CliTerminalFollowBackend = object : CliTerminalFollowBackend {
    override val segmentLimit: Duration = limit
    override suspend fun validateFollow(ref: EnvironmentTerminalRef, offset: ULong) {
        if (ref != FakeCliCoreBackend.SampleTerminalRef) rejectBusiness(BusinessErrorCode.SHELL_NOT_REGISTERED)
        if (offset > totalBytes) rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
    }

    override fun follow(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalOutputFrame> = flow {
        val next = frame(ref, offset)
        emit(next)
        if (next.lifecycle == TerminalLifecycle.Running) kotlinx.coroutines.awaitCancellation()
    }
}

private fun parseSseFrames(body: String): List<CliStreamFrame> {
    val frames = mutableListOf<CliStreamFrame>()
    for (block in body.split("\n\n")) {
        if (block.isBlank()) continue
        var event = ""
        val data = StringBuilder()
        var hasData = false
        for (line in block.lines()) {
            val field = line.substringBefore(':')
            val value = line.substringAfter(':', "").removePrefix(" ")
            when (field) {
                "event" -> event = value
                "data" -> {
                    if (hasData) data.append('\n')
                    data.append(value)
                    hasData = true
                }
            }
        }
        if (hasData) {
            frames += CliWireProtocol.decodeSseEvent(event, data.toString())
        }
    }
    return frames
}
