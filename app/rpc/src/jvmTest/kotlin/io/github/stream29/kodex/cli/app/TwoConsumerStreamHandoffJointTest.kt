package io.github.stream29.kodex.cli.app

import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.agent.contract.RequestUserInputState
import io.github.stream29.kodex.app.history.contract.HistoryPresentation
import io.github.stream29.kodex.app.history.contract.HistoryStreamingItem
import io.github.stream29.kodex.app.history.contract.HistoryStreamingOutput
import io.github.stream29.kodex.app.history.contract.HistoryStreamingPart
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemState
import io.github.stream29.kodex.app.history.contract.item.MessageHistoryItemViewModel
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.cli.rpc.RpcAgentViewModel
import io.github.stream29.kodex.cli.rpc.RpcSessionBinding
import io.github.stream29.kodex.cli.rpc.createRpcAgentViewModel
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.client.http.withBearerBusinessHttpClient
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as Agent
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as Global
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as Stateless
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.inmemory.InMemoryBusinessHttpTransport
import io.github.stream29.kodex.rpc.inmemory.InMemoryBusinessHttpTransport.Response
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

// The shared history VM reads on Dispatchers.Default. Control ordering with frame/StateFlow
// barriers rather than advancing a virtual clock past those real-dispatcher reads.
val twoConsumerStreamHandoffJointTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("main-track commit replaces preview while both consumers still see the active stream") {
        val backend = HandoffBackend()
        exerciseHandoff(backend, backend.memoryClient("left"), backend.memoryClient("right"), commitFirst = true)
    }

    test("preview retires on both consumers before the main-track commit arrives") {
        val backend = HandoffBackend()
        exerciseHandoff(backend, backend.memoryClient("left"), backend.memoryClient("right"), commitFirst = false)
    }
}

val twoConsumerStreamHandoffWireTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("two CIO clients resume a physically closed HTTP/SSE response without losing typed output") {
        val backend = HandoffBackend()
        backend.withLoopback { url ->
            withBearerBusinessHttpClient(url, "left", "9.8.7", { HttpClient(CIO, it) }) { left ->
                withBearerBusinessHttpClient(url, "right", "9.8.7", { HttpClient(CIO, it) }) { right ->
                    exerciseHandoff(backend, left, right, commitFirst = true)
                }
            }
        }
    }
}

private val agentId = AgentId(42)
private val original = TurnStream(RevertClock(6), TurnClock(11), "before-revert", mainTrackIndex = 1)
private val replacement = TurnStream(RevertClock(7), TurnClock(12), "after-revert", mainTrackIndex = 1)
private val prompt = StableUserMessage(listOf(ContentItem.InputText("Keep this prompt")))
private val answer = StableAssistantMessage(listOf(ContentItem.OutputText("héllo\n世界")), phase = MessagePhase.FinalAnswer)
private val replacementAnswer = StableAssistantMessage(listOf(ContentItem.OutputText("fresh 🐾")), phase = MessagePhase.FinalAnswer)
private val ask = AskUserEntry(
    AskId(7),
    RequestUserInputArgs(listOf(RequestUserInputQuestion("choice", "Parallel input", "What should we keep?"))),
    createdAt = Instant.fromEpochMilliseconds(1000),
    deliveryMode = AskUserDeliveryMode.SynchronousCli,
)
private val reasoning = HistoryStreamingPart.Reasoning(0u, "Think 🧠")
private val tool = HistoryStreamingPart.ToolCall(1u, "call-7", "lookup", """{"city":"東京"}""")
private val message = HistoryStreamingPart.Message(2u, MessagePhase.FinalAnswer, "héllo\n世界")

private suspend fun exerciseHandoff(
    backend: HandoffBackend,
    leftClient: BusinessHttpClient,
    rightClient: BusinessHttpClient,
    commitFirst: Boolean,
) = withTimeout(20.seconds) {
    coroutineScope {
        val left = checkpoint("open left") { openConsumer("left", leftClient) }
        val right = checkpoint("open right") { openConsumer("right", rightClient) }
        val both = listOf(left, right)
        try {
            val initialLeft = backend.nextOutput("left", original, 0)
            val initialRight = backend.nextOutput("right", original, 0)
            both.forEach { it.awaitRows(6, listOf(prompt)) }
            val start = listOf(StreamingDelta.PartStarted(0u), StreamingDelta.ReasoningDelta(0u, "Think"))
            listOf(initialLeft, initialRight).forEach { it.send(0, start) }
            both.forEach { it.awaitPreview(original, listOf(HistoryStreamingPart.Reasoning(0u, "Think"))) }

            // A-track advances the raw head, not the main-track anchor at index 1.
            backend.append(AskUserSnapshot(listOf(ask)))
            both.forEach {
                val pending = assertIs<RequestUserInputState.Pending>(
                    it.agent.requestUserInput.state.first { state -> state is RequestUserInputState.Pending },
                )
                assertEquals(ask.askId, pending.askId)
                assertEquals(ask.questions, pending.arguments)
                assertEquals(original.active(), it.agent.binding.turnState.value)
                assertEquals(
                    HistoryStreamingOutput(original, listOf(HistoryStreamingPart.Reasoning(0u, "Think"))),
                    it.presentation.value.preview(),
                )
            }

            // The left loses its response, not its ViewModel or the server-owned Turn.
            initialLeft.frames.close()
            val suffix = listOf(
                StreamingDelta.ReasoningDelta(0u, " 🧠"), StreamingDelta.PartEnded(0u),
                StreamingDelta.PartStarted(1u), StreamingDelta.ToolCallDelta(1u, "call-7", "lookup", """{"city":"""),
                StreamingDelta.ToolCallDelta(1u, "call-7", "lookup", """"東京"}"""), StreamingDelta.PartEnded(1u),
                StreamingDelta.PartStarted(2u), StreamingDelta.MessageDelta(2u, MessagePhase.FinalAnswer, "héllo"),
                StreamingDelta.MessageDelta(2u, MessagePhase.FinalAnswer, "\n世界"), StreamingDelta.PartEnded(2u),
            )
            initialRight.send(2, suffix)
            val complete = listOf(reasoning, tool, message)
            right.awaitPreview(original, complete)
            val resumedLeft = backend.nextOutput("left", original, 2, liveFrom = 11)
            resumedLeft.send(1, listOf(start.last(), suffix.first(), suffix.first()) + suffix.drop(1),
                offsets = listOf(1, 2, 2) + (3..11))
            left.awaitPreview(original, complete)

            if (commitFirst) {
                backend.append(answer)
                both.forEach {
                    it.awaitRows(6, listOf(answer, prompt), withoutPreview = true)
                    assertEquals(original.active(), it.agent.binding.turnState.value)
                }
                // Same identity, next unused offset: a new part must still not revive the preview.
                listOf(resumedLeft, initialRight).forEach {
                    it.send(12, stalePart)
                    it.frames.close()
                }
                // The next request is a processing barrier: both clients read through the late part.
                backend.nextOutput("left", original, 15)
                backend.nextOutput("right", original, 15)
                both.forEach { assertNull(it.presentation.value.streaming) }
                backend.turn.value = TurnState.NotActive
            } else {
                backend.turn.value = TurnState.NotActive
                both.forEach { it.awaitRetirementBeforeCommit() }
                backend.append(answer)
            }
            both.forEach {
                it.awaitRows(6, listOf(answer, prompt), withoutPreview = true)
                it.agent.binding.turnState.first { state -> state == TurnState.NotActive }
                assertIs<RequestUserInputState.Pending>(it.agent.requestUserInput.state.value)
            }

            checkpoint("revert original turn") { left.agent.revertHistory(untilExclusive = 2, expectedGeneration = 6) }
            both.forEach {
                it.awaitRows(7, listOf(prompt), withoutPreview = true)
                it.agent.requestUserInput.state.first { state -> state == RequestUserInputState.Idle }
            }

            backend.turn.value = replacement.active()
            val newLeft = backend.nextOutput("left", replacement, 0)
            val newRight = backend.nextOutput("right", replacement, 0)
            listOf(newLeft, newRight).forEach { attempt ->
                // The same offset as the live continuation: wrong epoch and wrong turn must not consume it.
                attempt.frames.send(original.frame(0, StreamingDelta.PartStarted(0u)))
                attempt.frames.send(replacement.copy(turnClock = original.turnClock).frame(0, StreamingDelta.PartStarted(0u)))
                attempt.send(0, listOf(
                    StreamingDelta.PartStarted(0u),
                    StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "fresh"),
                ))
                attempt.frames.send(original.frame(2, StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "GHOST")))
                attempt.frames.send(replacement.copy(turnClock = original.turnClock).frame(
                    2, StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, "GHOST"),
                ))
            }
            both.forEach {
                it.awaitPreview(replacement, listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "fresh")))
            }

            left.close()
            assertEquals(replacement.active(), backend.turn.value)
            assertEquals(replacement.active(), right.agent.binding.turnState.value)
            newRight.send(2, listOf(
                StreamingDelta.MessageDelta(0u, MessagePhase.FinalAnswer, " 🐾"), StreamingDelta.PartEnded(0u),
            ))
            right.awaitPreview(replacement, listOf(HistoryStreamingPart.Message(0u, MessagePhase.FinalAnswer, "fresh 🐾")))
            backend.append(replacementAnswer)
            right.awaitRows(7, listOf(replacementAnswer, prompt), withoutPreview = true)
            assertEquals(replacement.active(), backend.turn.value)
            assertEquals(replacement.active(), right.agent.binding.turnState.value)
            both.forEach { it.assertNoGhostPublications() }
        } finally {
            left.close()
            right.close()
        }
    }
}

private val stalePart = listOf(
    StreamingDelta.PartStarted(3u), StreamingDelta.ReasoningDelta(3u, "GHOST"), StreamingDelta.PartEnded(3u),
)

private class Consumer(private val side: String, val agent: RpcAgentViewModel, private val owner: Job, scope: CoroutineScope) {
    val presentation = assertNotNull(agent.history.presentation)
    private val observed = ConcurrentLinkedQueue<HistoryPresentation>()
    private val recorded = MutableSharedFlow<HistoryPresentation>(replay = 1)

    init {
        // A separate StateFlow.first could advance the script and close this consumer before recording the frame.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            presentation.collect {
                observed += it
                recorded.emit(it)
            }
        }
    }

    suspend fun awaitPreview(stream: TurnStream, parts: List<HistoryStreamingPart>) {
        val expected = HistoryStreamingOutput(stream, parts)
        val frame = checkpoint("$side preview $expected") { recorded.first { it.preview() == expected } }
        assertEquals(listOf(prompt), frame.messages(), "Preview must not appear alongside a committed copy")
    }

    suspend fun awaitRows(epoch: Long, newestFirst: List<AgentCommit>, withoutPreview: Boolean = false) {
        val frame = checkpoint("$side rows $newestFirst at epoch $epoch") {
            recorded.first { it.window.generation == epoch && it.messages() == newestFirst }
        }
        if (withoutPreview) assertNull(frame.streaming, "Committed and preview rows must hand off atomically")
    }

    suspend fun awaitRetirementBeforeCommit() {
        val frame = checkpoint("$side stream retires before commit") { recorded.first { it.streaming == null } }
        assertEquals(listOf(prompt), frame.messages(), "No assistant row is durable yet")
    }

    fun assertNoGhostPublications() {
        assertTrue(observed.any { it.preview()?.stream == original })
        assertTrue(observed.any { it.preview()?.stream == replacement })
        for (frame in observed) {
            val rows = frame.messages()
            assertEquals(rows.distinct(), rows, "Duplicate rows in renderer publication")
            val preview = frame.preview()
            if (answer in rows || replacementAnswer in rows) assertNull(frame.streaming, "Persisted row plus preview")
            if (frame.window.generation == 7L) {
                assertFalse(answer in rows, "Reverted committed row reappeared")
                if (preview != null) assertEquals(replacement, preview.stream, "Reverted preview reappeared")
            }
            if (preview != null) assertFalse(preview.parts.any { "GHOST" in it.toString() })
        }
    }

    suspend fun close() {
        agent.close()
        owner.cancelAndJoin()
    }
}

private suspend fun CoroutineScope.openConsumer(side: String, client: BusinessHttpClient): Consumer {
    val owner = Job(coroutineContext.job)
    val scope = CoroutineScope(coroutineContext + owner)
    val stateless = httpStatelessAgentBusiness(client)
    val binding = RpcSessionBinding.createFromHttp(
        global = httpGlobalBusiness(client, httpOAuthAttemptBusiness(client)),
        runtime = httpAgentBusiness(client, httpAgentPreview(client)),
        client = client,
        turnErrors = { id, ready -> stateless.observeTurnErrors(id).onStart { ready() } },
        scope = scope,
        agentId = agentId,
        invalidate = { failure -> scope.launch { throw AssertionError("Consumer invalidated", failure) } },
    )
    return Consumer(side, createRpcAgentViewModel(binding, scope, { throw AssertionError("Frontend failure", it) }), owner, scope)
}

private suspend fun <T : Any> checkpoint(label: String, block: suspend () -> T): T =
    assertNotNull(withTimeoutOrNull(5.seconds) { block() }, "Missing checkpoint: $label")

private fun HistoryPresentation.preview() = (streaming as? HistoryStreamingItem.Output)?.typed

private fun HistoryPresentation.messages(): List<AgentCommit> = (0 until window.size).map { index ->
    val row = assertIs<MessageHistoryItemViewModel>(window.peek(index))
    assertIs<MessageHistoryItemState.Ready>(row.state.value).event
}

private fun TurnStream.active() =
    TurnState.Active(TurnLeaseId("lease-$flowId"), turnClock, TurnPhase.RequestLlm(this))

private fun TurnStream.cursor(offset: Int) = StreamingCursor(revertClock, turnClock, flowId, offset.toULong())

private fun TurnStream.frame(offset: Int, delta: StreamingDelta) = StreamingContentFrame.Delta(cursor(offset), delta)

private class OutputAttempt(val cursor: StreamingCursor) {
    val frames = Channel<StreamingContentFrame>(Channel.UNLIMITED)

    suspend fun send(start: Int, deltas: List<StreamingDelta>, offsets: List<Int> = deltas.indices.map { start + it }) {
        assertEquals(deltas.size, offsets.size)
        offsets.zip(deltas).forEach { (offset, delta) -> frames.send(StreamingContentFrame.Delta(cursor.copy(offset = offset.toULong()), delta)) }
    }
}

/** Scripted Agent source, shared by both transports. Only the test drives durable and Turn state. */
private class HandoffBackend {
    val turn = MutableStateFlow<TurnState>(original.active())
    private val cwd = AgentCwd("local", "/fixture")
    private val settings = KodexAgentSettings(
        name = "handoff",
        cwd = cwd,
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("fixture", OpenAiModelId("fixture"))),
    )
    private data class Timeline(val epoch: RevertClock, val commits: List<IndexedAgentCommit>) {
        val head = TimelineHead(epoch, commits.last().index)
    }

    private val timeline = MutableStateFlow(Timeline(original.revertClock,
        listOf(IndexedAgentCommit(0, settings), IndexedAgentCommit(1, prompt)),
    ))
    private val attempts = mapOf("left" to Channel<OutputAttempt>(Channel.UNLIMITED), "right" to Channel(Channel.UNLIMITED))
    private val controls = MutableStateFlow(ControlsSnapshot(0, emptyList()))
    private val serverFailure = AtomicReference<Throwable?>()

    fun append(event: AgentCommit) {
        val before = timeline.value
        timeline.value = before.copy(commits = before.commits + IndexedAgentCommit(before.head.headIndex + 1, event))
    }

    suspend fun nextOutput(side: String, stream: TurnStream, offset: Int, liveFrom: Int = offset): OutputAttempt =
        checkpoint("$side output subscription at ${stream.cursor(offset)}") { attempts.getValue(side).receive() }.also {
            assertEquals(stream.cursor(offset), it.cursor, "$side must resume at the next unapplied delta")
            it.frames.send(StreamingContentFrame.Snapshot(it.cursor, liveFrom.toULong()))
        }

    fun memoryClient(side: String): BusinessHttpClient = businessHttpClient("9.8.7", InMemoryBusinessHttpTransport { request ->
        respond(side, request.target, request.method.name, request.requestId, request.body.orEmpty())
    })

    private fun respond(side: String, target: String, method: String, requestId: String, body: String): Response {
        fun <T> json(route: BusinessHttpRoute<*, *, T>, value: T) =
            Response(200, BusinessJsonContentType, requestId, flowOf(route.encodeValue(value).encodeToByteArray()))
        fun <T> sse(route: BusinessHttpRoute<*, *, T>, values: Flow<T>) =
            Response(200, BusinessSseContentType, requestId, flow {
                emit(BusinessSseKeepalive.encodeToByteArray())
                values.collect {
                    emit(BusinessSse.frame(checkNotNull(route.response.event), route.responseSerializer, it).encodeToByteArray())
                }
            })
        fun commits(from: Int, through: Int, types: Set<AgentCommitType>) =
            timeline.value.commits.filter { it.index in from..through && it.commit.commitType in types }
        fun <B, R> BusinessHttpRoute<*, B, R>.decode() = BusinessJson.decode(checkNotNull(requestSerializer), body)
        fun BusinessHttpRoute<*, *, *>.path() = pathTemplate.replace("{agentId}", agentId.value.toString())
        val path = target.substringBefore('?')
        return when (path) {
            Stateless.headChanges.path() -> sse(Stateless.headChanges, flow { timeline.collect { emit(it.head) } })
            Stateless.turnState.path() -> sse(Stateless.turnState, turn)
            Stateless.controlsSnapshot.path() -> sse(Stateless.controlsSnapshot, controls)
            Stateless.turnErrors.path() -> sse(Stateless.turnErrors, flow { awaitCancellation() })
            Stateless.streamingContent.path() -> {
                assertEquals("POST", method)
                val attempt = OutputAttempt(Stateless.streamingContent.decode())
                assertTrue(attempts.getValue(side).trySend(attempt).isSuccess)
                sse(Stateless.streamingContent, flow { for (frame in attempt.frames) emit(frame) })
            }
            Stateless.stateAt.path() -> json(Stateless.stateAt, AgentStateSnapshot.AssistantFinal)
            Stateless.head.path() -> json(Stateless.head, timeline.value.head)
            Agent.getWorkspace.path() -> json(Agent.getWorkspace, cwd)
            Agent.getSessionName.path() -> json(Agent.getSessionName, BusinessRequests.SessionName(null))
            Agent.countCommitsIn.path() -> {
                val req = Agent.countCommitsIn.decode()
                json(Agent.countCommitsIn, commits(req.fromInclusive, req.toInclusive, req.types).size)
            }
            Agent.getFirstCommitsIn.path(), Agent.getLastCommitsIn.path() -> {
                val first = path == Agent.getFirstCommitsIn.path()
                val route = if (first) Agent.getFirstCommitsIn else Agent.getLastCommitsIn
                val req = route.decode()
                json(route, commits(req.fromInclusive, req.toInclusive, req.types).let {
                    if (first) it.take(req.limit) else it.takeLast(req.limit)
                })
            }
            Agent.summarizeWorkIntervals.path() -> json(Agent.summarizeWorkIntervals, emptyList())
            Global.listEnvironmentTerminalsFlow.path() -> sse(Global.listEnvironmentTerminalsFlow, flow {
                emit(emptyList())
                awaitCancellation()
            })
            Stateless.revertTo.pathTemplate.replace("{agentId}", agentId.value.toString()) -> {
                val req = BusinessJson.decode(Stateless.revertTo.requestSerializer, body)
                val before = timeline.value
                assertEquals(original.revertClock, req.targetEpoch)
                assertEquals(before.epoch, req.targetEpoch)
                assertEquals(2, req.untilExclusive)
                assertEquals(TurnState.NotActive, turn.value)
                timeline.value = Timeline(replacement.revertClock, before.commits.takeWhile { it.index < req.untilExclusive })
                controls.value = ControlsSnapshot(2, emptyList())
                Response(202, BusinessJsonContentType, requestId, flowOf(
                    BusinessJson.encode(Stateless.revertTo.responseSerializer, TurnControlAccepted(req.commandId)).encodeToByteArray(),
                ))
            }
            Stateless.stop.path() -> {
                val failure = AssertionError("$side tried to cancel the backend Turn")
                serverFailure.compareAndSet(null, failure)
                turn.value = TurnState.NotActive
                throw failure
            }
            else -> error("Unexpected $side request: $method $target")
        }
    }

    suspend fun withLoopback(block: suspend (String) -> Unit) {
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val handlers = Job()
        server.executor = executor
        server.createContext("/") { exchange ->
            try {
                val headers = exchange.requestHeaders
                val side = headers.getFirst("Authorization").removePrefix("Bearer ")
                val requestId = headers.getFirst("X-Request-Id")
                val response = respond(side, exchange.requestURI.toString(), exchange.requestMethod, requestId,
                    exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() },
                )
                exchange.responseHeaders.set("Content-Type", response.contentType)
                exchange.responseHeaders.set("X-Request-Id", response.requestId)
                // Closing a scripted SSE attempt also closes its underlying connection.
                exchange.responseHeaders.set("Connection", "close")
                exchange.sendResponseHeaders(response.status, 0)
                runBlocking(handlers) {
                    response.body.collect { bytes ->
                        exchange.responseBody.write(bytes)
                        exchange.responseBody.flush()
                    }
                }
            } catch (_: IOException) {
                // The real client may close a borrowed subscription independently.
            } catch (_: CancellationException) {
                // Fixture teardown cancels outstanding subscriptions.
            } catch (failure: Throwable) {
                serverFailure.compareAndSet(null, failure)
            } finally {
                exchange.close()
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            handlers.cancel()
            server.stop(0)
            executor.shutdownNow()
            serverFailure.get()?.let { throw AssertionError("Loopback fixture failed", it) }
        }
    }
}
