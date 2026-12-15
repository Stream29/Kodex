package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.backend.http.*
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthAttemptState
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.awaitevent.AwaitEventArguments
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalArguments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

class BusinessHttpClientTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun sseFrameUsesByteProgressButBoundsTheTotalWait() = runTest {
        fun reply(parts: List<String>, pauses: List<Long>) = object : BusinessHttpReply {
            override val status = 200
            override val contentType = "text/event-stream"
            override val requestId = "test-stream"
            var next = 0
            override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
                if (next == parts.size) awaitCancellation()
                delay(pauses[next])
                val bytes = parts[next++].encodeToByteArray()
                bytes.copyInto(destination, offset)
                return bytes.size
            }
            override fun close() = Unit
        }
        val wait = kotlin.time.Duration.parse("45s")
        val chunks = listOf("event: snapshot\n", "data: null", "\n\n")
        val reader = SseReader(reply(chunks, listOf(0, 25_000, 25_000)), testScheduler.timeSource)
        assertEquals(chunks.joinToString(""), reader.frame(1024, wait, false)?.decodeToString())
        val stalled = SseReader(reply(emptyList(), emptyList()), testScheduler.timeSource)
        val start = testScheduler.currentTime
        assertFailsWith<BusinessTransportUnavailable> { stalled.frame(1024, wait, false) }
        assertEquals(45_000L, testScheduler.currentTime - start)
        val neverFinishes = SseReader(reply(List(5) { "data" }, List(5) { 40_000L }), testScheduler.timeSource)
        val limitStart = testScheduler.currentTime
        assertFailsWith<BusinessTransportUnavailable> { neverFinishes.frame(1024, wait, false) }
        assertEquals(135_000L, testScheduler.currentTime - limitStart)
    }

    private val id = BusinessParameters.Agent(AgentId(37))
    private val directory = DirectoryQuery(".", ".", "fixture")
    private val state = TimelineHead(RevertClock(1), 37)
    private val stateRoute = StatelessAgentRoutes.headChanges
    private val command = AgentBusinessRoutes.cancelRunningTurn
    private val stateFrame = BusinessSse.frame(
        BusinessSseEvent.Snapshot, stateRoute.responseSerializer, state,
    )

    @Test fun workspaceReadUsesA35WithoutARequestBody() = runTest {
        val route = AgentBusinessRoutes.getWorkspace
        val workspace = AgentCwd("fixture", "/repo")
        val script = Script { _, request ->
            assertEquals(BusinessHttpMethod.GET, request.method)
            assertEquals("/api/agents/37/workspace", request.target)
            assertNull(request.body)
            assertNull(request.commandNonce)
            reply(request, route.encodeValue(workspace))
        }
        assertEquals(workspace, httpAgentBusiness(script.http, httpAgentPreview(script.http)).getWorkspace(id.agentId))
        assertEquals(1, script.seen.size)
    }

    @Test fun stateAtDecodesBothMailboxAwaitRecords() = runTest {
        val route = StatelessAgentRoutes.stateAt
        val startedAt = Instant.parse("2026-12-11T12:00:00Z")
        val timeoutAt = Instant.parse("2026-12-11T12:00:05Z")
        val snapshot = AgentStateSnapshot.AwaitPending(listOf(
            PendingAwait("await-1", arguments = AwaitEventArguments("Wait for a message", 5), timeoutAt = timeoutAt),
            PendingSpawnTerminalAwait(
                "spawn-1",
                arguments = SpawnTerminalArguments("echo ready", "Print readiness", 5),
                terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA"),
                startedAt = startedAt,
                timeoutAt = timeoutAt,
            ),
        ))
        val script = Script { _, request ->
            assertEquals(BusinessHttpMethod.GET, request.method)
            assertEquals("/api/agents/37/history/state?revertClock=13&commitIndex=7", request.target)
            assertNull(request.body)
            reply(request, route.encodeValue(snapshot))
        }
        val position = AgentStatePosition(id.agentId, RevertClock(13), 7)
        assertEquals(snapshot, httpStatelessAgentBusiness(script.http).getStateAt(position))
        assertEquals(1, script.seen.size)
    }

    @Test fun messagePagesAndWorkSpansKeepSeparateCacheEntriesAndSummariesStayLive() = runTest {
        val routes = AgentBusinessRoutes
        val head = MutableStateFlow(TimelineHead(RevertClock(13), 2))
        val message = IndexedAgentCommit(2, StableMessageCommit("Start work"))
        val work = IndexedAgentCommit(3, StableFallbackJsonTool("work-1", name = "example", arguments = JsonNull, result = JsonNull))
        val ranges = listOf(WorkIntervalRange(1, 3), WorkIntervalRange(4, 4))
        val clock = head.value.revertClock
        val messageTypes = AgentCommitType.MessageCommitTypes
        val spanTypes = AgentCommitType.WorkSpanTypes
        val summaries = listOf(
            WorkIntervalSummary(2, 2, lastCreatedAt = message.createdAt, messageCommitCount = 1),
            WorkIntervalSummary(),
        )
        val script = Script { index, request ->
            when (index) {
                0, 1 -> {
                    assertEquals("/api/agents/37/history/first", request.target)
                    val page = BusinessJson.decode(checkNotNull(routes.getFirstCommitsIn.requestSerializer), checkNotNull(request.body))
                    assertEquals(
                        if (index == 0) BusinessRequests.HistoryPage(clock.value, 1, 3, messageTypes, 1)
                        else BusinessRequests.HistoryPage(clock.value, 2, 2, spanTypes),
                        page,
                    )
                    reply(request, routes.getFirstCommitsIn.encodeValue(listOf(message)))
                }
                2, 3 -> {
                    assertEquals("/api/agents/37/history/summarize-work-intervals", request.target)
                    val requestBody = BusinessJson.decode(
                        checkNotNull(routes.summarizeWorkIntervals.requestSerializer), checkNotNull(request.body),
                    )
                    assertEquals(BusinessRequests.WorkIntervals(clock.value, ranges), requestBody)
                    val result = if (index == 2) summaries else listOf(
                        summaries.first().copy(lastIndex = work.index, itemCount = 1),
                        WorkIntervalSummary(),
                    )
                    reply(request, routes.summarizeWorkIntervals.encodeValue(result))
                }
                4 -> {
                    assertEquals("/api/agents/37/history/first", request.target)
                    val page = BusinessJson.decode(checkNotNull(routes.getFirstCommitsIn.requestSerializer), checkNotNull(request.body))
                    assertEquals(BusinessRequests.HistoryPage(clock.value, 1, 3, spanTypes), page)
                    reply(request, routes.getFirstCommitsIn.encodeValue(listOf(message, work)))
                }
                else -> error("Unexpected history request")
            }
        }
        val epoch = Any()
        val storage = backgroundScope.httpCachedAgentStorage(id.agentId, script.http, head) { epoch }
        assertEquals(listOf(message), storage.getFirstCommitsIn(1..3, messageTypes, limit = 1))
        assertEquals(listOf(message), storage.getFirstCommitsIn(2..2, messageTypes))
        assertEquals(listOf(message), storage.getFirstCommitsIn(2..2, spanTypes))
        assertEquals(listOf(message), storage.getFirstCommitsIn(2..2, spanTypes))
        assertEquals(summaries, storage.summarizeWorkIntervals(ranges))
        head.value = head.value.copy(headIndex = work.index)
        assertEquals(listOf(summaries.first().copy(lastIndex = work.index, itemCount = 1), WorkIntervalSummary()), storage.summarizeWorkIntervals(ranges))
        assertEquals(listOf(message, work), storage.getFirstCommitsIn(1..3, spanTypes))
        assertEquals(listOf(work), storage.getFirstCommitsIn(3..3, spanTypes))
        assertEquals(5, script.seen.size)
    }

    @Test fun statelessSubscriptionsDecodeTheirOwnPayloadsAndErrorsNeverReplay() = runTest {
        val routes = StatelessAgentRoutes
        val head = TimelineHead(RevertClock(9007199254740997L), 37)
        val controls = ControlsSnapshot(12L, emptyList())
        val error = TurnError("command-1", "resume", "turn_busy", "Another turn is active")
        val script = Script { n, request ->
            val (path, frame) = when (n) {
                0 -> routes.headChanges.relativePath to
                    BusinessSse.frame(BusinessSseEvent.Snapshot, routes.headChanges.responseSerializer, head)
                1 -> routes.turnState.relativePath to
                    BusinessSse.frame(BusinessSseEvent.Snapshot, routes.turnState.responseSerializer, TurnState.NotActive)
                2 -> routes.controlsSnapshot.relativePath to
                    BusinessSse.frame(BusinessSseEvent.Snapshot, routes.controlsSnapshot.responseSerializer, controls)
                3 -> routes.turnErrors.relativePath to
                    BusinessSse.frame(BusinessSseEvent.Snapshot, routes.turnErrors.responseSerializer, error)
                4 -> routes.turnErrors.relativePath to ""
                else -> error("Cold live error tap must not replay or automatically reconnect")
            }
            assertEquals(TestBusinessProtocolVersion, request.protocol)
            assertEquals("$BusinessHttpPrefix${path.replace("{agentId}", "37")}", request.target)
            assertNull(request.commandNonce)
            reply(request, frame, contentType = BusinessSseContentType, split = 1)
        }
        val agent = httpStatelessAgentBusiness(script.http)
        assertEquals(head, agent.observeHead(id.agentId).first())
        assertEquals(TurnState.NotActive, agent.observeTurnState(id.agentId).first())
        assertEquals(controls, agent.observeControlsSnapshot(id.agentId).first())
        assertEquals(listOf(error), agent.observeTurnErrors(id.agentId).toList())
        assertEquals(emptyList(), agent.observeTurnErrors(id.agentId).toList())
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun contentReconnectAndGapRereadResumeFromTheNextUnappliedFrameAndStopAtCleanEof() = runTest {
        val route = StatelessAgentRoutes.streamingContent
        val start = StreamingCursor(RevertClock(13), TurnClock(42), "fixture-flow", 0uL)
        fun frame(frame: StreamingContentFrame) = BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, frame)
        fun delta(at: ULong, value: StreamingDelta) = frame(StreamingContentFrame.Delta(start.copy(offset = at), value))
        val partStart = delta(0uL, StreamingDelta.PartStarted(0u))
        val first = delta(1uL, StreamingDelta.ReasoningDelta(0u, "中🙂"))
        val second = delta(2uL, StreamingDelta.ReasoningDelta(0u, "文"))
        val partEnd = delta(3uL, StreamingDelta.PartEnded(0u))
        val script = Script { n, req ->
            val offset = when (n) {
                0 -> 0uL
                1 -> 2uL
                2 -> 2uL
                else -> error("Unexpected reconnect")
            }
            val cursor = start.copy(offset = offset)
            assertEquals(TestBusinessProtocolVersion, req.protocol)
            assertEquals("/api/agents/37/streaming-content", req.target)
            assertEquals(cursor, BusinessJson.decode(StreamingCursor.serializer(), checkNotNull(req.body)))
            assertNull(req.commandNonce)
            val snapshot = frame(StreamingContentFrame.Snapshot(cursor, 4uL))
            val wire = when (n) {
                0 -> snapshot + partStart + first // disconnected between complete frames
                1 -> snapshot + first + partEnd // duplicate, then a gap
                else -> snapshot + second + partEnd
            }
            reply(req, wire, contentType = BusinessSseContentType, split = 3)
        }
        val received = httpStatelessAgentBusiness(script.http).followStreamingContent(id.agentId, start).toList()
        assertEquals(listOf(0uL, 1uL, 2uL, 3uL), received.map { it.cursor.offset })
        assertEquals("中🙂文", received.mapNotNull { (it.delta as? StreamingDelta.ReasoningDelta)?.text }.joinToString(""))
        assertEquals(3, script.seen.size)
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun turnControlRequires202AndCorrelatesTheAdmissionWithoutReplaying() = runTest {
        val route = StatelessAgentRoutes.resume
        val command = TurnControlRequests.AtEpoch("stable-command", RevertClock(13))
        val script = Script { n, req ->
            assertEquals(TestBusinessProtocolVersion, req.protocol)
            assertEquals("/api/agents/37/turn/resume", req.target)
            assertEquals(command, BusinessJson.decode(route.requestSerializer, checkNotNull(req.body)))
            assertTrue(req.nonReplayable)
            when (n) {
                0 -> reply(req, """{"commandId":"stable-command"}""", status = 202)
                1 -> reply(req, """{"commandId":"stable-command"}""", status = 200)
                2 -> reply(req, """{"commandId":"other-command"}""", status = 202)
                3 -> errorReply(req, BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, BusinessEffect.NotApplied)
                else -> error("Command retried")
            }
        }
        val agent = httpStatelessAgentBusiness(script.http)
        assertEquals(TurnControlAccepted(command.commandId), agent.resume(id.agentId, command))
        repeat(2) {
            assertEquals(BusinessCallFailure.Unconfirmed, assertFailsWith<BusinessCallException> {
                agent.resume(id.agentId, command)
            }.failure)
        }
        assertEquals(BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, assertFailsWith<BusinessCallException> {
            agent.resume(id.agentId, command)
        }.reportedError?.code)
        assertEquals(4, script.seen.size)
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun unifiedCatalogNonceReadsCurrentNonceCleanly() = runTest {
        val nonce = BusinessSse.frame(BusinessSseEvent.Snapshot, GlobalBusinessRoutes.unifiedSessionCatalogNonce.responseSerializer, 42L)
        val script = Script { index, request ->
            assertEquals(0, index)
            assertEquals("/api/session-catalog/changes", request.target)
            reply(request, nonce, contentType = BusinessSseContentType, split = 1)
        }
        assertEquals(42L, script.http.snapshots(GlobalBusinessRoutes.unifiedSessionCatalogNonce, Unit, Unit).first())
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun agentAskAnswerUsesTyped200BusinessRoute() = runTest {
        val answer = RequestUserInputResponse(mapOf("choice" to RequestUserInputAnswer(listOf("Yes"))))
        val epoch = RevertClock(3)
        val body = BusinessRequests.SubmitAnswer(epoch, answer)
        val route = StatelessAgentRoutes.submitAskUserAnswer
        val persisted = AskUserEntry(
            askId = AskId(1),
            questions = RequestUserInputArgs(listOf(RequestUserInputQuestion("choice", "Choice", "Proceed?"))),
            createdAt = Instant.fromEpochMilliseconds(1_000),
            answer = AskUserAnswer(answer, Instant.fromEpochMilliseconds(2_000), resolvedEpoch = epoch),
        )
        val script = Script { _, request ->
            assertEquals("/api/agents/7/asks/1/answer", request.target)
            assertTrue(request.nonReplayable)
            assertEquals(body, BusinessJson.decode(checkNotNull(route.requestSerializer), checkNotNull(request.body)))
            reply(request, BusinessJson.encode(route.responseSerializer, persisted), status = 200)
        }
        assertEquals(
            persisted,
            httpStatelessAgentBusiness(script.http).submitAskUserAnswer(AgentId(7), AskId(1), body),
        )
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun oversizeRequestIsNotSentAndAmbiguousCommandIsNotReplayed() = runTest {
        val badBody = Script { _, _ -> error("Must not open transport") }
        val oversized = directory.copy(path = "x".repeat(256 * 1024))
        val notSent = assertFailsWith<BusinessCallException> {
            badBody.http.unary(GlobalBusinessRoutes.validateDirectory, Unit, oversized)
        }
        assertEquals(BusinessCallFailure.NotSent, notSent.failure)
        assertContains(notSent.message.orEmpty(), "[${GlobalBusinessRoutes.validateDirectory.id}]")
        assertContains(notSent.message.orEmpty(), "Request body exceeds")
        assertIs<IllegalArgumentException>(notSent.cause)
        assertTrue(badBody.seen.isEmpty())

        val missing = Script { _, _ -> awaitCancellation() }
        val timeout = assertFailsWith<BusinessCallException> {
            missing.http.unary(command, id, Unit)
        }
        assertEquals(BusinessCallFailure.Unconfirmed, timeout.failure)
        assertContains(timeout.message.orEmpty(), "Timed out after")
        assertContains(timeout.message.orEmpty(), "waiting for ${command.id} response")
        assertContains(timeout.message.orEmpty(), missing.seen.single().requestId)
        assertTrue(missing.seen.single().nonReplayable)
    }

    @Test fun proxyDiagnosticsReadAtMost512BytesEvenWhenReadsAreFragmented() = runTest {
        val route = GlobalBusinessRoutes.validateDirectory
        val prefix = "proxy gateway error\n".padEnd(512, '#')
        for (status in listOf(200, 502, 503, 504)) {
            val proxy = Script { _, request ->
                reply(request, prefix + "outside diagnostic budget", status, "text/html", split = 13)
            }
            val failure = assertFailsWith<BusinessCallException> {
                proxy.http.unary(route, Unit, directory) { false }
            }
            val message = failure.message.orEmpty()
            assertContains(message, "[${route.id}]")
            assertContains(message, proxy.seen.single().target)
            if (status == 200) assertNull(failure.cause) else assertIs<BusinessTransportUnavailable>(failure.cause)
            assertContains(message, "HTTP $status (text/html)")
            assertContains(message, if (status == 200) "expected Content-Type" else "expected HTTP 200")
            assertContains(message, prefix)
            assertFalse("outside diagnostic budget" in message)
            assertContains(message, proxy.seen.single().requestId)
            assertTrue(proxy.replies.single().closed)
        }
    }

    @Test fun preservesEngineAndDecodeCausesAndPerAttemptRequestId() = runTest {
        val route = GlobalBusinessRoutes.validateDirectory
        val engine = IllegalStateException("Connection reset by peer")
        val transport = Script { _, _ -> throw BusinessTransportUnavailable("Connect failed", engine) }
        val failure = assertFailsWith<BusinessCallException> { transport.http.unary(route, Unit, directory) { false } }
        assertTrue(generateSequence<Throwable>(failure) { it.cause }.any { it === engine })
        assertContains(failure.message.orEmpty(), "Connect failed")
        assertContains(failure.message.orEmpty(), "IllegalStateException: Connection reset by peer")
        assertContains(failure.message.orEmpty(), transport.seen.single().requestId)

        val badJson = Script { _, request -> reply(request, "not JSON") }
        val decode = assertFailsWith<BusinessCallException> { badJson.http.unary(route, Unit, directory) }
        assertContains(decode.message.orEmpty(), "Could not decode JSON response (HTTP 200)")
        assertContains(decode.message.orEmpty(), badJson.seen.single().requestId)
        assertIs<IllegalArgumentException>(decode.cause)
    }

    @Test fun validationRejectionPreservesRaw422DetailsWithoutRetry() = runTest {
        val route = GlobalBusinessRoutes.compareAndSetFrontendSettings
        val settings = CliFrontendSettings()
        val rejected = Script { _, request ->
            val error = BusinessError(
                BusinessErrorCode.INVALID_SETTINGS, request.requestId, BusinessEffect.NotApplied,
                JsonPrimitive("backend validation detail: exchange unavailable"),
            )
            reply(request, BusinessJson.encode(BusinessError.serializer(), error), 422)
        }
        val failure = assertFailsWith<BusinessCallException> {
            rejected.http.unary(route, Unit, BusinessRequests.CompareAndSet(settings, settings))
        }
        for (part in listOf("[${route.id}]", "HTTP 422 INVALID_SETTINGS", "effect=NotApplied",
            "details=\"backend validation detail: exchange unavailable\"", rejected.seen.single().requestId,
        )) assertContains(failure.message.orEmpty(), part)
    }

    @Test fun queryRetryOnlyOnTransientFailureAndSameOwner() = runTest {
        val query = GlobalBusinessRoutes.validateDirectory
        val result = DirectoryValidationResult.Directory("/fixture")
        val script = Script { n, request ->
            assertEquals("/api/directories/validate", request.target)
            if (n == 0) errorReply(request, BusinessErrorCode.UNAVAILABLE) else reply(request, query.encodeValue(result))
        }
        assertEquals(result, script.http.unary(query, Unit, directory))
        assertEquals(script.seen[0].body, script.seen[1].body)
        assertTrue(script.seen[0].requestId != script.seen[1].requestId)
        assertTrue(script.seen.all { it.commandNonce == null })
        val changed = Script { _, req -> errorReply(req, BusinessErrorCode.UNAVAILABLE) }
        val rejection = assertFailsWith<BusinessCallException> { changed.http.unary(query, Unit, directory) { false } }
        assertEquals(BusinessErrorCode.UNAVAILABLE, assertIs<BusinessCallFailure.Reported>(rejection.failure).error.code)
        assertEquals(1, changed.seen.size)
    }

    @Test fun explicitCommandsHaveIndependentNonceAndPreAdmissionRejectionsAreUnconfirmed() = runTest {
        val script = Script { _, request -> reply(request, "", status = 204) }
        repeat(2) { script.http.unary(command, id, Unit) }
        val expected = Regex("[1-9][0-9]*\\.[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        assertTrue(script.seen.all { r ->
            r.commandNonce?.let { expected.matches(it) && it.substringAfter('.') != r.requestId && it !in r.toString() } == true
        })
        assertEquals(2, script.seen.map { it.commandNonce }.toSet().size)
        for (code in listOf(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, BusinessErrorCode.UNAVAILABLE, BusinessErrorCode.UNAUTHENTICATED)) {
            // Even an old/incorrect intermediary hint of NotApplied cannot rule out the first attempt.
            val error = Script { _, request -> errorReply(request, code, BusinessEffect.NotApplied) }
            var observed: BusinessCallException? = null
            val failure = assertFailsWith<BusinessCallException> {
                error.http.withFailureObserver { observed = it }
                    .unary(command, id, Unit)
            }
            assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
            assertEquals(code, observed?.reportedError?.code)
            assertContains(failure.message.orEmpty(), "HTTP ${code.status} $code")
            assertContains(failure.message.orEmpty(), error.seen.single().requestId)
            assertEquals(1, error.seen.size)
        }
        val snapshots = Script { _, r -> reply(r, stateFrame, contentType = BusinessSseContentType) }
        assertEquals(state, snapshots.http.snapshots(stateRoute, id, Unit).first())
        assertNull(snapshots.seen.single().commandNonce)
    }

    @Test fun errorsNeedCorrelationStatusAndBoundedStructuredBody() = runTest {
        for (respond in listOf<(BusinessHttpRequest) -> Reply>(
            { reply(it, """{"code":"AGENT_NOT_FOUND","requestId":"not-the-current-call","effect":"not_applied"}""", 404) },
            { reply(it, BusinessJson.encode(BusinessError.serializer(), BusinessError(BusinessErrorCode.AGENT_NOT_FOUND, it.requestId)), 503) },
            { reply(it, BusinessJson.encode(BusinessError.serializer(), BusinessError(BusinessErrorCode.AGENT_NOT_FOUND, it.requestId)), 404,
                contentType = "text/html") },
            { reply(it, """{"code":"AGENT_NOT_FOUND","requestId":"${it.requestId}","details":"${"a".repeat(16384)}"}""", 404) },
            { reply(it, """{"code":"AGENT_NOT_ACTIVE","requestId":"${it.requestId}","effect":"not_applied"}""", 409) },
            { errorReply(it, BusinessErrorCode.TURN_BUSY) }, // Valid shape, but not a result of this route.
        )) {
            val script = Script { _, req -> respond(req) }
            assertEquals(BusinessCallFailure.Unconfirmed, assertFailsWith<BusinessCallException> {
                script.http.unary(command, id, Unit)
            }.failure)
            assertEquals(1, script.seen.size)
            assertTrue(script.replies.single().closed)
        }
        val authoritative = Script { _, req -> errorReply(req, BusinessErrorCode.AGENT_NOT_FOUND, BusinessEffect.NotApplied) }
        val report = assertIs<BusinessCallFailure.Reported>(assertFailsWith<BusinessCallException> {
            authoritative.http.unary(command, id, Unit)
        }.failure).error
        assertEquals(BusinessErrorCode.AGENT_NOT_FOUND, report.code)
        assertEquals(BusinessEffect.NotApplied, report.effect)
    }

    @Test fun immediatelyClosingSnapshotsPauseRatherThanLoopDespiteReceivingFirstValues() = runTest {
        val script = Script { _, req -> reply(req, stateFrame, contentType = BusinessSseContentType, split = 1) }
        val values = mutableListOf<TimelineHead>()
        val failure = assertFailsWith<BusinessCallException> {
            script.http.snapshots(stateRoute, id, Unit).toList(values)
        }
        assertEquals(BusinessCallFailure.Unconfirmed, failure.failure)
        assertContains(failure.message.orEmpty(), "Unexpected EOF")
        assertContains(failure.message.orEmpty(), script.seen.last().requestId)
        assertEquals(BusinessSseMaxConsecutiveFailures, values.size)
        assertEquals(BusinessSseMaxConsecutiveFailures, script.seen.size)
        assertTrue(script.replies.all { it.closed })
    }

    @Test fun firstSnapshotTimeoutAndCredentialTerminalDoNotLoopForever() = runTest {
        val quiet = Script { _, req -> reply(req, BusinessSseKeepalive, contentType = BusinessSseContentType, stall = true) }
        assertFailsWith<BusinessCallException> { quiet.http.snapshots(stateRoute, id, Unit).first() }
        assertEquals(BusinessSseMaxConsecutiveFailures, quiet.seen.size)
        assertTrue(quiet.replies.all { it.closed })

        val revoked = Script { _, req ->
            val error = BusinessSse.frame(BusinessSseEvent.Error, BusinessError.serializer(), BusinessError(BusinessErrorCode.UNAUTHENTICATED, req.requestId))
            reply(req, stateFrame + error, contentType = BusinessSseContentType)
        }
        val values = mutableListOf<TimelineHead>()
        val failure = assertFailsWith<BusinessCallException> { revoked.http.snapshots(stateRoute, id, Unit).toList(values) }
        assertEquals(listOf(state), values)
        assertEquals(BusinessErrorCode.UNAUTHENTICATED, assertIs<BusinessCallFailure.Reported>(failure.failure).error.code)
        assertEquals(1, revoked.seen.size)
    }

    @Test fun oauthEofReloadsSameRefAndDoesNotRestartWhenTerminal() = runTest {
        val route = GlobalBusinessRoutes.observeOAuthAttempt
        val ref = AttemptRef("AAAAAAAAAAAAAAAAAAAAAA")
        val pending = BusinessSse.frame(BusinessSseEvent.Snapshot, route.responseSerializer, OAuthAttemptState.Processing)
        val script = Script { n, req ->
            assertEquals("/api/oauth/attempts/${ref.value}" + if (n == 0) "/changes" else "", req.target)
            assertEquals("GET", req.method.name)
            if (n == 0) reply(req, pending, contentType = BusinessSseContentType)
            else reply(req, GlobalBusinessRoutes.getOAuthAttempt.encodeValue(OAuthAttemptState.OutcomeUnknown))
        }
        assertEquals(listOf(OAuthAttemptState.Processing, OAuthAttemptState.OutcomeUnknown), script.http.oauthAttemptStates(ref).toList())
        assertEquals(2, script.seen.size)
    }

    private class Script(private val open: suspend (Int, BusinessHttpRequest) -> Reply) : BusinessHttpTransport {
        val seen = mutableListOf<BusinessHttpRequest>()
        val replies = mutableListOf<Reply>()
        val http = businessHttpClient(TestBusinessProtocolVersion, this)
        override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
            val attempt = seen.size
            seen.add(request)
            return open(attempt, request).also(replies::add)
        }
    }

    private class Reply(
        override val status: Int, override val contentType: String?, override val requestId: String?,
        private val bytes: ByteArray, private val split: Int, private val stall: Boolean,
    ) : BusinessHttpReply {
        private var at = 0
        var closed = false
            private set
        override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (at == bytes.size) {
                if (stall) awaitCancellation()
                return -1
            }
            val count = minOf(split, length, bytes.size - at)
            bytes.copyInto(destination, offset, at, at + count)
            at += count
            return count
        }
        override fun close() { closed = true }
    }

    private fun reply(
        req: BusinessHttpRequest, text: String, status: Int = 200, contentType: String = BusinessJsonContentType,
        split: Int = Int.MAX_VALUE, stall: Boolean = false,
    ) = Reply(status, contentType, req.requestId, text.encodeToByteArray(), split, stall)

    private fun errorReply(request: BusinessHttpRequest, code: BusinessErrorCode, effect: BusinessEffect? = null) = reply(
        request, BusinessJson.encode(BusinessError.serializer(), BusinessError(code, request.requestId, effect)), code.status,
    )
}
