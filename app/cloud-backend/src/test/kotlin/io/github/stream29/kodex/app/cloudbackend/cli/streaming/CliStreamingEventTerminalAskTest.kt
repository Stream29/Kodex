@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.app.cloudbackend.AgentCliCredentialRegistry
import io.github.stream29.kodex.app.cloudbackend.AwaitEventObservation
import io.github.stream29.kodex.app.cloudbackend.AwaitEventsCoordinator
import io.github.stream29.kodex.app.cloudbackend.CloudBackendServerConfig
import io.github.stream29.kodex.app.cloudbackend.CloudBusinessAuthentication
import io.github.stream29.kodex.app.cloudbackend.DeviceTokenRecord
import io.github.stream29.kodex.app.cloudbackend.ReadTerminalResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.FakeCliCoreBackend
import io.github.stream29.kodex.app.cloudbackend.cli.core.agentContext
import io.github.stream29.kodex.app.cloudbackend.cli.core.createCliCoreEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.app.cloudbackend.cli.core.operatorContext
import io.github.stream29.kodex.app.cloudbackend.installCloudSessionCredentials
import io.github.stream29.kodex.app.cloudbackend.rejectBusiness
import io.github.stream29.kodex.app.cloudbackend.resolveOptionalSessionPrincipal
import io.github.stream29.kodex.app.cloudbackend.validateTransportConfig
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.CliRequest
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.rpc.models.AwaitAgentPhase
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalFollowChunk
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

val cliStreamingEventTerminalAskTest by testSuite(compartment = { TestCompartment.RealTime }) {

    // =========================================================================
    // 1. event await
    // =========================================================================

    test("event await reconnects with the same targets and only the remaining timeout, then reads current state") {
        val clock = MutableTestClock(Instant.parse("2026-12-11T12:00:00Z"))
        val terminalRef = FakeCliCoreBackend.SampleTerminalRef
        val terminal = CliAwaitEventInput.TerminalExited(terminalRef)
        val sources = TestEventLevels(terminal)
        fun newEngine() = createCliCoreEngine(FakeCliCoreBackend()) {
            registerCliEventAwaitCommand(
                AwaitEventsCoordinator(sources::observe, clock, segmentLimit = 60.milliseconds),
                CompletableDeferred<Unit>(),
                clock,
            )
        }

        val reqJson = """{"events":[{"type":"terminal_exited","terminal_id":"${terminalRef.value}"},{"type":"timeout","duration_ms":5000}]}"""
        val seg1 = assertIs<CliResult.Stream>(
            newEngine().execute(operatorContext(listOf("event", "await", "--json", reqJson))),
        )
        clock.advance(2.seconds)
        val seg1Frames = withTimeout(5.seconds) { seg1.frames.toList() }
        val reconnect1 = assertIs<CliStreamFrame.Reconnect>(seg1Frames.single())
        assertEquals(3_000L, reconnect1.remainingMs)
        assertEquals(listOf(terminal, CliAwaitEventInput.Timeout(3_000)), reconnectRequest(reconnect1).events)

        val seg2 = assertIs<CliResult.Stream>(
            newEngine().execute(operatorContext(reconnect1.resumeArgs)),
        )
        clock.advance(1.seconds)
        val seg2Frames = withTimeout(5.seconds) { seg2.frames.toList() }
        val reconnect2 = assertIs<CliStreamFrame.Reconnect>(seg2Frames.single())
        assertEquals(2_000L, reconnect2.remainingMs)
        assertEquals(listOf(terminal, CliAwaitEventInput.Timeout(2_000)), reconnectRequest(reconnect2).events)

        // A terminal that exits between connections is visible to every fresh request.
        val exited = AwaitTriggeredEvent.TerminalExited(terminalRef, EnvironmentTerminalStatus.Exited, 7)
        sources.set(terminal, exited)
        repeat(2) {
            val resumed = assertIs<CliResult.Stream>(newEngine().execute(operatorContext(reconnect2.resumeArgs)))
            val frames = withTimeout(5.seconds) { resumed.frames.toList() }
            assertEquals(AwaitEventsResult(listOf(exited), timedOut = false, timestamp = clock.now()), eventResult(frames))
            clock.advance(1.seconds)
        }
    }

    test("event await validates targets and JSON, reconnects an indefinite stdin wait on drain, and exits 0 on timeout") {
        val clock = MutableTestClock(Instant.parse("2026-12-11T12:00:00Z"))
        val drain = CompletableDeferred<Unit>()
        val agent = CliAwaitEventInput.AgentStopped(7, expectedCacheNonce = 12)
        val sources = TestEventLevels(agent)
        val coordinator = AwaitEventsCoordinator(sources::observe, clock, segmentLimit = 5.seconds)
        fun newEngine(draining: CompletableDeferred<Unit>) = createCliCoreEngine(FakeCliCoreBackend()) {
            registerCliEventAwaitCommand(coordinator, draining, clock)
        }
        val engine = newEngine(drain)

        val help = assertIs<CliResult.Text>(engine.execute(operatorContext(listOf("event", "await", "--help"))))
        assertEquals(0, help.exitCode)
        assertFalse("--resume-group" in help.body)
        assertContains(help.body, "terminal_exited")

        for (bad in listOf(
            listOf("event", "await"),
            listOf("event", "await", "--json", """{"events":[]}"""),
            listOf("event", "await", "--json", """{"events":[{"type":"timeout","duration_ms":"42"}]}"""),
            listOf("event", "await", "--json", """{"events":[{"type":"terminal_exited","session_id":1}]}"""),
            listOf("event", "await", "--resume-group", "retired"),
            listOf("event", "await", "--stdin", "--json", """{"events":[{"type":"timeout","duration_ms":10}]}"""),
        )) {
            val res = assertIs<CliResult.Text>(engine.execute(operatorContext(bad)))
            assertEquals(2, res.exitCode, "Expected exit 2 for $bad, got $res")
        }

        val unknown = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf(
                "event", "await", "--json", """{"events":[{"type":"agent_stopped","agent_id":999}]}""",
            ))),
        )
        assertEquals(1, unknown.exitCode)
        assertContains(unknown.body, "AGENT_NOT_FOUND")

        val host = FakeCliCoreBackend.SampleHost
        val stdinReq = """{"events":[{"type":"agent_stopped","agent_id":7,"expected_cache_nonce":12}]}"""
        val stream = assertIs<CliResult.Stream>(
            engine.execute(agentContext(host, listOf("event", "await", "--stdin"), stdin = stdinReq)),
        )
        val frames = withTimeout(5.seconds) {
            val collected = async { stream.frames.toList() }
            sources.awaitSubscription(agent)
            drain.complete(Unit)
            collected.await()
        }
        val reconnect = assertIs<CliStreamFrame.Reconnect>(frames.single())
        assertNull(reconnect.remainingMs)
        assertEquals(listOf(agent), reconnectRequest(reconnect).events)
        assertEquals(stdinReq, reconnect.resumeArgs.last())

        val timeout = assertIs<CliResult.Stream>(
            newEngine(CompletableDeferred()).execute(
                agentContext(host, listOf("event", "await", "--stdin"), stdin = """{"events":[{"type":"timeout","duration_ms":30}]}"""),
            ),
        )
        val timeoutFrames = withTimeout(5.seconds) { timeout.frames.toList() }
        assertEquals(AwaitEventsResult(emptyList(), timedOut = true, timestamp = clock.now()), eventResult(timeoutFrames))
    }

    // =========================================================================
    // 2. terminal read --follow
    // =========================================================================

    test("terminal read --follow streams logical byte offsets, reconnects with exact nextOffset, and preserves UTF-8 across splits") {
        val ref = FakeCliCoreBackend.SampleTerminalRef
        val fakeTerm = FakeBoundedTerminalBuffer(ref = ref, capacityBytes = 1024, headTailBudget = 256)
        val followBackend = fakeTerm.asBackend(segmentLimit = 70.milliseconds)
        val engine = createCliCoreEngine(FakeCliCoreBackend()) {
            registerCliTerminalFollowCommand(followBackend)
        }

        // Push "hi-" + first 2 bytes of 3-byte UTF-8 rune '界' (0xE7 0x95 0x8C)
        val rune = "界".encodeToByteArray()
        assertEquals(3, rune.size)
        fakeTerm.append("hi-".encodeToByteArray() + rune.copyOfRange(0, 2))

        // Segment 1: emits "hi-" (bytes 0..3), holds back 2 incomplete UTF-8 bytes so nextOffset == 3,
        // then hits segmentLimit and emits Reconnect(["terminal", "read", "--follow", "--offset", "3", ref], null)
        val seg1 = assertIs<CliResult.Stream>(
            engine.execute(operatorContext(listOf("terminal", "read", "-f", ref.value))),
        )
        val seg1Frames = withTimeout(5.seconds) { seg1.frames.toList() }
        assertEquals(2, seg1Frames.size)
        val chunk1 = Json.decodeFromString(
            EnvironmentTerminalFollowChunk.serializer(),
            assertIs<CliStreamFrame.Stdout>(seg1Frames[0]).text,
        )
        assertEquals("hi-", chunk1.text)
        assertFalse('\uFFFD' in chunk1.text)
        assertEquals(0uL, chunk1.offset)
        assertEquals(3uL, chunk1.nextOffset)
        assertEquals(5uL, chunk1.totalByteCount)

        val reconnect = assertIs<CliStreamFrame.Reconnect>(seg1Frames[1])
        assertEquals(listOf("terminal", "read", "--follow", "--offset", "3", ref.value), reconnect.resumeArgs)
        assertNull(reconnect.remainingMs)

        // Complete the split 3-byte rune '界' + 4-byte emoji '🙂' + newline, then exit with code 42
        // Use a generous segmentLimit on segment 2 so live delivery is deterministic under parallel test load.
        val seg2Engine = createCliCoreEngine(FakeCliCoreBackend()) {
            registerCliTerminalFollowCommand(fakeTerm.asBackend(segmentLimit = 5.seconds))
        }
        val emoji = "🙂".encodeToByteArray()
        assertEquals(4, emoji.size)
        val seg2 = assertIs<CliResult.Stream>(
            seg2Engine.execute(operatorContext(reconnect.resumeArgs)),
        )
        val seg2Frames = coroutineScope {
            val subscribed = fakeTerm.expectNextSubscriber()
            val collected = async { seg2.frames.toList() }
            subscribed.await()
            fakeTerm.append(byteArrayOf(rune[2]) + emoji + "\n".encodeToByteArray())
            fakeTerm.exit(42)
            withTimeout(5.seconds) { collected.await() }
        }
        val chunks2 = seg2Frames.filterIsInstance<CliStreamFrame.Stdout>()
            .map { Json.decodeFromString(EnvironmentTerminalFollowChunk.serializer(), it.text) }
        assertTrue(chunks2.isNotEmpty())
        val combinedText = chunk1.text + chunks2.joinToString("") { it.text }
        assertEquals("hi-界🙂\n", combinedText)
        assertFalse('\uFFFD' in combinedText)
        assertEquals(EnvironmentTerminalStatus.Exited, chunks2.last().status)
        assertEquals(42, chunks2.last().exitCode)
        assertEquals(11uL, chunks2.last().nextOffset)
        assertEquals(CliStreamFrame.Exit(0), seg2Frames.last())
    }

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

        // End-to-end T08 head/tail overflow through fake bounded buffer (capacity 32, head/tail 10 each)
        val overflowTerm = FakeBoundedTerminalBuffer(ref = ref, capacityBytes = 32, headTailBudget = 10)
        val payload = ("0123456789" + "M".repeat(40) + "abcdefghij").encodeToByteArray()
        overflowTerm.append(payload)
        overflowTerm.exit(0)

        val engine = createCliCoreEngine(FakeCliCoreBackend()) {
            registerCliTerminalFollowCommand(overflowTerm.asBackend(segmentLimit = 5.seconds))
        }

        val followRes = assertIs<CliResult.Stream>(
            engine.execute(operatorContext(listOf("terminal", "read", "--follow", ref.value))),
        )
        val followFrames = withTimeout(5.seconds) { followRes.frames.toList() }
        val emitted = followFrames.filterIsInstance<CliStreamFrame.Stdout>()
            .map { Json.decodeFromString(EnvironmentTerminalFollowChunk.serializer(), it.text) }
        val text = emitted.joinToString("") { it.text }
        assertContains(text, "0123456789")
        assertContains(text, "40 bytes omitted")
        assertContains(text, "abcdefghij")
        assertEquals(payload.size.toULong(), emitted.last().nextOffset)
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

    // =========================================================================
    // 3. ask create --wait & ask wait
    // =========================================================================

    test("ask create --wait creates one SynchronousCli ask and reconnects without duplicating") {
        val coreFake = FakeCliCoreBackend()
        val asks = InMemoryTestAskStore()
        val engine = createCliCoreEngine(coreFake) {
            registerCliAskWaitCommands(asks.backend(coreFake), asks::await, CompletableDeferred(), 60.milliseconds)
        }

        val questionJson = """{"questions":[{"id":"q1","header":"Deploy","question":"Ship to prod?"}]}"""

        // Segment 1 creates the ask before waiting for its durable answer.
        val seg1 = assertIs<CliResult.Stream>(
            engine.execute(operatorContext(listOf("ask", "create", "--agent", "7", "--wait", "--stdin"), stdin = questionJson)),
        )
        assertEquals(1, asks.createCalls.get(), "A-track ask must be created atomically before SSE waits")
        assertEquals(AskUserDeliveryMode.SynchronousCli, asks.find(AgentId(7), AskId(1))?.deliveryMode)

        val seg1Frames = withTimeout(5.seconds) { seg1.frames.toList() }
        val reconnect1 = assertIs<CliStreamFrame.Reconnect>(seg1Frames.single())
        assertEquals(listOf("ask", "wait", "--agent", "7", "--ask", "1"), reconnect1.resumeArgs)
        assertNull(reconnect1.remainingMs)

        // Segment 2: client sends resume_args -> hits `ask wait`, hits segment limit again -> NEVER creates a second ask
        val seg2 = assertIs<CliResult.Stream>(
            engine.execute(operatorContext(reconnect1.resumeArgs)),
        )
        val seg2Frames = withTimeout(5.seconds) { seg2.frames.toList() }
        val reconnect2 = assertIs<CliStreamFrame.Reconnect>(seg2Frames.single())
        assertEquals(listOf("ask", "wait", "--agent", "7", "--ask", "1"), reconnect2.resumeArgs)
        assertEquals(1, asks.createCalls.get(), "Reconnect MUST NEVER create a duplicate ask")

        // Segment 3: operator answers while `ask wait` is actively waiting.
        val seg3Engine = createCliCoreEngine(coreFake) {
            registerCliAskWaitCommands(asks.backend(coreFake), asks::await, CompletableDeferred(), 5.seconds)
        }
        val expectedAnswer = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("yes"))))
        val seg3 = assertIs<CliResult.Stream>(
            seg3Engine.execute(operatorContext(reconnect2.resumeArgs)),
        )
        val seg3Frames = coroutineScope {
            val collected = async { seg3.frames.toList() }
            asks.waiting.receive()
            asks.answer(AgentId(7), AskId(1), expectedAnswer)
            withTimeout(5.seconds) { collected.await() }
        }
        assertEquals(1, asks.createCalls.get(), "Total created asks across all segments must stay strictly 1")
        assertEquals(2, seg3Frames.size)
        val decoded = Json.decodeFromString(
            RequestUserInputResponse.serializer(),
            assertIs<CliStreamFrame.Stdout>(seg3Frames[0]).text,
        )
        assertEquals(expectedAnswer, decoded)
        assertEquals(CliStreamFrame.Exit(0), seg3Frames[1])

        // Re-running `ask wait` after answer is already durable returns immediately without creating or blocking
        val alreadyAnswered = assertIs<CliResult.Stream>(
            engine.execute(operatorContext(listOf("ask", "wait", "--agent", "7", "--ask", "1"))),
        )
        val alreadyFrames = withTimeout(5.seconds) { alreadyAnswered.frames.toList() }
        assertEquals(seg3Frames, alreadyFrames)
        assertEquals(1, asks.createCalls.get())
    }

    test("ask create --wait enforces AgentCli target isolation, coexists with non-wait ask create, and handles graceful drain") {
        val coreFake = FakeCliCoreBackend()
        val asks = InMemoryTestAskStore()
        val drain = CompletableDeferred<Unit>()
        val engine = createCliCoreEngine(coreFake) {
            registerCliAskWaitCommands(asks.backend(coreFake), asks::await, drain, 5.seconds)
        }

        val questionJson = """{"questions":[{"id":"q1","header":"Confirm","question":"Proceed?"}]}"""

        // Non-wait `ask create` still routes to T17a short command (SteerTurn, CliResult.Text)
        val nonWait = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("ask", "create", "--agent", "7", "--json", questionJson))),
        )
        assertEquals(0, nonWait.exitCode)
        assertEquals(0, asks.createCalls.get())

        // AgentCli targeting foreign agent 999 -> 403 FORBIDDEN, zero asks created
        val foreign = assertIs<CliResult.Text>(
            engine.execute(
                agentContext(
                    FakeCliCoreBackend.SampleHost,
                    listOf("ask", "create", "--agent", "999", "--wait", "--json", questionJson),
                ),
            ),
        )
        assertEquals(1, foreign.exitCode)
        assertEquals(HttpStatusCode.Forbidden, foreign.status)
        assertEquals(0, asks.createCalls.get())

        // ask wait for missing ask -> ASK_NOT_FOUND before SSE
        val missing = assertIs<CliResult.Text>(
            engine.execute(operatorContext(listOf("ask", "wait", "--agent", "7", "--ask", "999"))),
        )
        assertEquals(1, missing.exitCode)
        assertContains(missing.body, "ASK_NOT_FOUND")

        // AgentCli creates on self (agent 7), graceful drain triggers Reconnect(["ask","wait","--agent","7","--ask","1"])
        val selfWait = assertIs<CliResult.Stream>(
            engine.execute(
                agentContext(
                    FakeCliCoreBackend.SampleHost,
                    listOf("ask", "create", "--wait", "--json", questionJson),
                ),
            ),
        )
        val drainFrames = coroutineScope {
            val collected = async { selfWait.frames.toList() }
            delay(15)
            drain.complete(Unit)
            withTimeout(5.seconds) { collected.await() }
        }
        val reconnect = assertIs<CliStreamFrame.Reconnect>(drainFrames.single())
        assertEquals(listOf("ask", "wait", "--agent", "7", "--ask", "1"), reconnect.resumeArgs)
        assertEquals(1, asks.createCalls.get())
    }

    test("AskUser waiter cancels on disconnect and on an abandoned reconnect") {
        coroutineScope {
            val coreFake = FakeCliCoreBackend()
            val asks = InMemoryTestAskStore()
            val cancellations = Channel<AskUserCancellationReason>(Channel.UNLIMITED)
            val engine = createCliCoreEngine(coreFake) {
                registerCliAskWaitCommands(
                    asks.backend(coreFake), asks::await, CompletableDeferred(),
                    cleanupScope = this@coroutineScope,
                    cancelAskUser = { _, _, reason -> cancellations.send(reason) },
                    reconnectGrace = 30.milliseconds,
                )
            }
            suspend fun createWait(): CliResult.Stream = assertIs<CliResult.Stream>(engine.execute(operatorContext(
                listOf("ask", "create", "--agent", "7", "--wait", "--json",
                    """{"questions":[{"id":"q1","header":"Confirm","question":"Proceed?"}]}"""),
            )))
            val disconnected = createWait()
            checkNotNull(disconnected.onDisconnect)(false)
            assertEquals(AskUserCancellationReason.WaiterDisconnected, cancellations.receive())
            val abandoned = createWait()
            checkNotNull(abandoned.onDisconnect)(true)
            assertEquals(AskUserCancellationReason.WaiterDisconnected, withTimeout(2.seconds) { cancellations.receive() })
        }
    }

    test("AskUser clean reconnect transfers ownership before the previous grace expires") {
        coroutineScope {
            val coreFake = FakeCliCoreBackend()
            val asks = InMemoryTestAskStore()
            val cancellations = Channel<AskUserCancellationReason>(Channel.UNLIMITED)
            val engine = createCliCoreEngine(coreFake) {
                registerCliAskWaitCommands(
                    asks.backend(coreFake), asks::await, CompletableDeferred(),
                    cleanupScope = this@coroutineScope,
                    cancelAskUser = { _, _, reason -> cancellations.send(reason) },
                    reconnectGrace = 30.milliseconds,
                )
            }
            val first = assertIs<CliResult.Stream>(engine.execute(operatorContext(
                listOf("ask", "create", "--agent", "7", "--wait", "--json",
                    """{"questions":[{"id":"q1","header":"Confirm","question":"Proceed?"}]}"""),
            )))
            checkNotNull(first.onDisconnect)(true)
            val resumed = assertIs<CliResult.Stream>(engine.execute(operatorContext(
                listOf("ask", "wait", "--agent", "7", "--ask", "1"),
            )))
            delay(60.milliseconds)
            assertTrue(cancellations.tryReceive().isFailure)
            checkNotNull(resumed.onSettled)()
            checkNotNull(first.onDisconnect)(false)
            assertTrue(cancellations.tryReceive().isFailure)
        }
    }

    // =========================================================================
    // 4. End-to-end POST /cli SSE wire integration across all 3 streaming commands
    // =========================================================================

    test("POST /cli HTTP SSE route streams valid event/data frames and executes full reconnect loop for event await, terminal follow, and ask create --wait") {
        val coreFake = FakeCliCoreBackend()
        val clock = MutableTestClock(Instant.parse("2026-12-11T12:00:00Z"))
        val levels = TestEventLevels(CliAwaitEventInput.AgentStopped(7))
        val termBuffer = FakeBoundedTerminalBuffer(FakeCliCoreBackend.SampleTerminalRef, capacityBytes = 512, headTailBudget = 128)
        val askStore = InMemoryTestAskStore()
        val engine = createCliCoreEngine(coreFake) {
            registerCliEventAwaitCommand(
                AwaitEventsCoordinator(levels::observe, clock, segmentLimit = 40.milliseconds, keepalive = 20.milliseconds),
                CompletableDeferred(), clock,
            )
            registerCliTerminalFollowCommand(termBuffer.asBackend(segmentLimit = 40.milliseconds))
            registerCliAskWaitCommands(askStore.backend(coreFake), askStore::await, CompletableDeferred(), 40.milliseconds)
        }

        val config = CloudBackendServerConfig(insecureHttp = true, publicBaseUrl = "http://localhost")
        val operator = DeviceTokenRecord("op-1", "Operator", createdAt = clock.now())
        val registry = AgentCliCredentialRegistry(clock = clock)
        val auth = CloudBusinessAuthentication(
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
                    installCloudCliRoute(auth, engine)
                }
            }

            suspend fun postSse(args: List<String>, stdin: String? = null): List<CliStreamFrame> {
                val resp = client.post(CliWireProtocol.Path) {
                    header(HttpHeaders.Authorization, "Bearer operator")
                    contentType(ContentType.Application.Json)
                    setBody(CliWireProtocol.encodeRequest(CliRequest(args = args, tty = false, stdin = stdin)))
                }
                assertEquals(HttpStatusCode.OK, resp.status)
                assertEquals("no-store", resp.headers[HttpHeaders.CacheControl])
                assertTrue(resp.contentType()?.withoutParameters()?.match(ContentType.Text.EventStream) == true)
                return parseSseFrames(resp.bodyAsText())
            }

            // 1) ask create --wait over HTTP SSE -> reconnect -> answer -> ask wait over HTTP SSE -> zero duplicate asks
            val askFrames1 = postSse(
                listOf("ask", "create", "--agent", "7", "--wait", "--stdin"),
                stdin = """{"questions":[{"id":"q1","header":"H","question":"Q?"}]}""",
            )
            val askReconnect = assertIs<CliStreamFrame.Reconnect>(askFrames1.single())
            assertEquals(listOf("ask", "wait", "--agent", "7", "--ask", "1"), askReconnect.resumeArgs)
            val answer = RequestUserInputResponse(mapOf("q1" to RequestUserInputAnswer(listOf("ok"))))
            askStore.answer(AgentId(7), AskId(1), answer)
            val askFrames2 = postSse(askReconnect.resumeArgs)
            assertEquals(2, askFrames2.size)
            assertEquals(answer, Json.decodeFromString(RequestUserInputResponse.serializer(), assertIs<CliStreamFrame.Stdout>(askFrames2[0]).text))
            assertEquals(CliStreamFrame.Exit(0), askFrames2[1])
            assertEquals(1, askStore.createCalls.get())

            // 2) terminal read --follow over HTTP SSE -> reconnect -> exit
            termBuffer.append("line-1\n".encodeToByteArray())
            val termFrames1 = postSse(listOf("terminal", "read", "--follow", FakeCliCoreBackend.SampleTerminalRef.value))
            val termReconnect = assertIs<CliStreamFrame.Reconnect>(termFrames1.last())
            assertEquals(listOf("terminal", "read", "--follow", "--offset", "7", FakeCliCoreBackend.SampleTerminalRef.value), termReconnect.resumeArgs)
            termBuffer.append("line-2\n".encodeToByteArray())
            termBuffer.exit(0)
            val termFrames2 = postSse(termReconnect.resumeArgs)
            assertEquals(CliStreamFrame.Exit(0), termFrames2.last())
            val secondChunk = Json.decodeFromString(
                EnvironmentTerminalFollowChunk.serializer(),
                assertIs<CliStreamFrame.Stdout>(termFrames2.first()).text,
            )
            assertEquals("line-2\n", secondChunk.text)
            assertEquals(14uL, secondChunk.nextOffset)

            // 3) event await over HTTP SSE -> reconnect -> winner
            val evFrames1 = postSse(
                listOf("event", "await", "--json", """{"events":[{"type":"agent_stopped","agent_id":7},{"type":"timeout","duration_ms":5000}]}"""),
            )
            val evReconnect = assertIs<CliStreamFrame.Reconnect>(evFrames1.single())
            val event = AwaitTriggeredEvent.AgentStopped(7, AwaitAgentPhase.AssistantMessage, 1)
            val winner = AwaitEventsResult(triggered = listOf(event), timedOut = false, timestamp = clock.now())
            levels.set(CliAwaitEventInput.AgentStopped(7), event)
            val evFrames2 = postSse(evReconnect.resumeArgs)
            assertEquals(2, evFrames2.size)
            assertEquals(winner, Json.decodeFromString(AwaitEventsResult.serializer(), assertIs<CliStreamFrame.Stdout>(evFrames2[0]).text))
            assertEquals(CliStreamFrame.Exit(0), evFrames2[1])
        }
    }
}

// =========================================================================
// Test Doubles & Helpers
// =========================================================================

private class MutableTestClock(private var current: Instant) : Clock {
    override fun now(): Instant = current
    fun advance(delta: Duration) {
        current += delta
    }
}

private class TestEventLevels(vararg inputs: CliAwaitEventInput) {
    private val levels = inputs.associateWith { MutableStateFlow<AwaitTriggeredEvent?>(null) }
    fun set(input: CliAwaitEventInput, event: AwaitTriggeredEvent) { levels.getValue(input).value = event }
    suspend fun awaitSubscription(input: CliAwaitEventInput) {
        levels.getValue(input).subscriptionCount.first { it > 0 }
    }
    fun observe(input: CliAwaitEventInput): AwaitEventObservation {
        val level = levels[input] ?: rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
        return AwaitEventObservation(level.value, level.filterNotNull())
    }
}

private fun reconnectRequest(frame: CliStreamFrame.Reconnect): AwaitEventsRequest {
    assertEquals(listOf("event", "await", "--json"), frame.resumeArgs.take(3))
    return Json.decodeFromString(AwaitEventsRequest.serializer(), frame.resumeArgs.last())
}

private fun eventResult(frames: List<CliStreamFrame?>): AwaitEventsResult {
    assertEquals(CliStreamFrame.Exit(0), frames.last())
    return Json.decodeFromString(AwaitEventsResult.serializer(), frames.filterIsInstance<CliStreamFrame.Stdout>().single().text)
}

private class FakeBoundedTerminalBuffer(
    private val ref: EnvironmentTerminalRef,
    private val capacityBytes: Int,
    private val headTailBudget: Int,
) {
    private val mutex = Mutex()
    private val wakeupChannels = mutableSetOf<Channel<Unit>>()
    private var nextSubscriber: CompletableDeferred<Unit>? = null
    private var head = ByteArray(0)
    private var tail = ByteArray(0)
    private var headEnd = 0uL
    private var tailStart = 0uL
    private var totalBytes = 0uL
    private var status = EnvironmentTerminalStatus.Running
    private var exitCode: Int? = null

    suspend fun expectNextSubscriber(): CompletableDeferred<Unit> = mutex.withLock {
        CompletableDeferred<Unit>().also { nextSubscriber = it }
    }

    suspend fun append(bytes: ByteArray) {
        mutex.withLock {
            if (bytes.isEmpty() || status != EnvironmentTerminalStatus.Running) return
            val nextTotal = totalBytes + bytes.size.toULong()
            if (headEnd == totalBytes && nextTotal <= capacityBytes.toULong()) {
                head += bytes
                headEnd = nextTotal
                tailStart = nextTotal
            } else {
                val combinedHead = if (head.size < headTailBudget) {
                    val needed = minOf(headTailBudget - head.size, bytes.size)
                    head + bytes.copyOfRange(0, needed)
                } else {
                    head.copyOfRange(0, headTailBudget)
                }
                val previousContiguous = if (headEnd == totalBytes) head else tail
                val suffixAll = previousContiguous + bytes
                val takeTail = minOf(headTailBudget, suffixAll.size)
                head = combinedHead
                tail = suffixAll.copyOfRange(suffixAll.size - takeTail, suffixAll.size)
                headEnd = head.size.toULong()
                tailStart = nextTotal - tail.size.toULong()
            }
            totalBytes = nextTotal
            wakeupChannels.forEach { it.trySend(Unit) }
        }
    }

    suspend fun exit(code: Int) {
        mutex.withLock {
            status = EnvironmentTerminalStatus.Exited
            exitCode = code
            wakeupChannels.forEach { it.trySend(Unit) }
        }
    }

    private suspend fun summary(target: EnvironmentTerminalRef): EnvironmentTerminalSummary? = mutex.withLock {
        if (target != ref) return@withLock null
        EnvironmentTerminalSummary(
            ref = ref,
            environmentId = "env-raw-1",
            environmentName = "workstation",
            sessionId = 0,
            registrationNonce = "",
            command = "test",
            cwd = "/repo",
            status = status,
            exitCode = exitCode,
            totalByteCount = totalBytes,
            retainedStartOffset = if (headEnd > 0uL) 0uL else tailStart,
            createdAt = FakeCliCoreBackend.FixedNow,
            updatedAt = FakeCliCoreBackend.FixedNow,
        )
    }

    private suspend fun readSlice(target: EnvironmentTerminalRef, offset: ULong, limit: UInt): ReadTerminalResult = mutex.withLock {
        if (target != ref) return@withLock ReadTerminalResult.NotFound
        if (offset > totalBytes) return@withLock ReadTerminalResult.OffsetOutOfRange(totalBytes)
        if (limit == 0u || offset == totalBytes) {
            return@withLock ReadTerminalResult.Chunk(
                StdoutSlice(ByteArray(0), ByteArray(0), 0uL, offset, offset, totalBytes),
            )
        }
        var cursor = offset
        var remaining = limit.toInt()
        var outHead = ByteArray(0)
        var outTail = ByteArray(0)
        var omitted = 0uL

        if (cursor < headEnd) {
            val startIdx = cursor.toInt()
            val take = minOf(head.size - startIdx, remaining)
            outHead = head.copyOfRange(startIdx, startIdx + take)
            cursor += take.toULong()
            remaining -= take
        }
        if (cursor >= headEnd && remaining > 0) {
            if (cursor < tailStart) {
                omitted = tailStart - cursor
                cursor = tailStart
            }
            if (cursor < totalBytes) {
                val tailIdx = (cursor - tailStart).toInt()
                val take = minOf(tail.size - tailIdx, remaining)
                outTail = tail.copyOfRange(tailIdx, tailIdx + take)
                cursor += take.toULong()
            }
        }
        if (omitted == 0uL && outTail.isNotEmpty()) {
            outHead += outTail
            outTail = ByteArray(0)
        }
        ReadTerminalResult.Chunk(
            StdoutSlice(
                head = outHead,
                tail = outTail,
                omittedByteCount = omitted,
                offset = offset,
                nextOffset = cursor,
                totalByteCount = totalBytes,
            ),
        )
    }

    fun asBackend(
        segmentLimit: Duration,
        draining: CompletableDeferred<Unit>? = null,
    ): CliTerminalFollowBackend = object : CliTerminalFollowBackend {
        override val segmentLimit: Duration = segmentLimit
        override val draining: CompletableDeferred<Unit>? = draining

        override suspend fun validateFollow(ref: EnvironmentTerminalRef, offset: ULong) {
            when (readSlice(ref, offset, 0u)) {
                ReadTerminalResult.NotFound -> rejectBusiness(BusinessErrorCode.SHELL_NOT_REGISTERED)
                ReadTerminalResult.NotRetained -> rejectBusiness(BusinessErrorCode.OUTPUT_NOT_RETAINED)
                is ReadTerminalResult.OffsetOutOfRange -> rejectBusiness(BusinessErrorCode.OFFSET_OUT_OF_RANGE)
                is ReadTerminalResult.Chunk -> Unit
            }
        }

        override fun follow(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalFollowChunk> =
            followTerminalSlices(
                ref = ref,
                startOffset = offset,
                readSummary = { summary(ref) },
                readSlice = { off, lim -> readSlice(ref, off, lim) },
                withWakeups = { block ->
                    val ch = Channel<Unit>(Channel.CONFLATED)
                    mutex.withLock {
                        wakeupChannels += ch
                        nextSubscriber?.complete(Unit)
                        nextSubscriber = null
                    }
                    try {
                        block(ch)
                    } finally {
                        mutex.withLock { wakeupChannels -= ch }
                        ch.close()
                    }
                },
            )
    }
}

private class InMemoryTestAskStore {
    private val mutex = Mutex()
    private val entries = mutableMapOf<AgentId, MutableList<AskUserEntry>>()
    private val updates = MutableStateFlow(0)
    val waiting = Channel<Unit>(Channel.CONFLATED)
    val createCalls = AtomicInteger(0)

    fun backend(core: CliCoreBackend): CliCoreBackend = object : CliCoreBackend by core {
        override suspend fun createAskUser(agentId: AgentId, arguments: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode) =
            if (deliveryMode == AskUserDeliveryMode.SynchronousCli) create(agentId, arguments, deliveryMode)
            else core.createAskUser(agentId, arguments, deliveryMode)

        override suspend fun listAskUsers(agentId: AgentId) = mutex.withLock { entries[agentId].orEmpty().toList() }
    }

    suspend fun await(agentId: AgentId, askId: AskId): RequestUserInputResponse = updates.mapNotNull {
        waiting.trySend(Unit)
        find(agentId, askId)?.answer?.response
    }.first()

    suspend fun create(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = mutex.withLock {
        createCalls.incrementAndGet()
        val list = entries.getOrPut(agentId, ::mutableListOf)
        val created = AskUserEntry(
            askId = AskId(list.size + 1),
            questions = arguments,
            deliveryMode = deliveryMode,
            createdAt = FakeCliCoreBackend.FixedNow,
        )
        list += created
        created
    }

    suspend fun find(agentId: AgentId, askId: AskId): AskUserEntry? = mutex.withLock {
        entries[agentId]?.firstOrNull { it.askId == askId }
    }

    suspend fun answer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse) {
        mutex.withLock {
            val list = entries[agentId] ?: error("Missing agent $agentId")
            val index = list.indexOfFirst { it.askId == askId }
            check(index >= 0) { "Missing ask $askId" }
            list[index] = list[index].copy(answer = AskUserAnswer(response, FakeCliCoreBackend.FixedNow))
            updates.value++
        }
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
